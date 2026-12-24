"""Archive complete native matrices and compare consecutive runs without retiming the old binary."""
import argparse
from datetime import datetime
import json
import os
from pathlib import Path
import re
from statistics import fmean
from tempfile import NamedTemporaryFile

os.environ.setdefault('PROFILE_DIR', os.curdir)
os.environ.setdefault('JAVA_HOME', os.curdir)
from benchmark_report import ADAPTERS, ENGINES, WORKLOADS, require, samples


def validate_matrix(data):
    """Compare like with like. Never let partial, invalid or paired-only data replace a complete matrix."""
    require(data['unit'] == 'us/op' and data['schemaVersion'] == 1, 'Different protocol')
    require(re.fullmatch('[0-9a-f]{40}', data['candidate']), 'Missing candidate identity')
    require(datetime.fromisoformat(data['publishedAt']).utcoffset() is not None, 'Missing timezone')
    require(set(data['databases']) == set(ENGINES), 'Expected both engines')
    for db in data['databases'].values():
        require(re.fullmatch(r'\d+(?:\.\d+)+', db['server']), 'Missing database version')
        require(set(db['matrix']) == set(WORKLOADS), 'Missing workload')
        for name, cells in db['matrix'].items():
            require(set(cells) == set(ADAPTERS), 'Expected six adapters')
            count = (5 if name.startswith('insert') else 10) if WORKLOADS[name].write else 3
            for raw in cells.values():
                samples(raw, count)


def promote(data, directory):
    """Validate first, then atomically change the pointer. Keep previous snapshots for reproducibility."""
    validate_matrix(data)
    directory.mkdir(parents=True, exist_ok=True)
    pointer = directory / 'latest.json'
    previous = None
    if pointer.exists():
        previous = json.loads(pointer.read_text())
        validate_matrix(previous)
        if data == previous:
            return None
        require(datetime.fromisoformat(data['publishedAt']) > datetime.fromisoformat(previous['publishedAt']),
                'Cannot roll the baseline backwards')
    # Each history entry contains the raw iteration means, not averages of averages.
    key = datetime.fromisoformat(data['publishedAt']).strftime('%Y%m%d-%H%M%S%z') + '-' + data['candidate']
    snapshot = directory / (key + '.json')
    payload = json.dumps(data, allow_nan=False, separators=(',', ':')) + '\n'
    if snapshot.exists():
        require(json.loads(snapshot.read_text()) == data, 'Conflicting result for the same run')
    else:
        snapshot.write_text(payload)
    if previous:
        # Host configuration and dependency drift must be visible next to any change.
        changed = [k for k in ('environment', 'versions') if previous.get(k) != data.get(k)]
        diff = dict(method='consecutive-matrix', previous=previous['candidate'], candidate=data['candidate'],
                    previousTime=previous['publishedAt'], changed=changed, percent={})
        for engine, db in data['databases'].items():
            old = previous['databases'][engine]
            if old['server'] != db['server']:
                changed.append(engine)
            diff['percent'][engine] = {
                name: 100 * (fmean(row['Kronos']) / fmean(old['matrix'][name]['Kronos']) - 1)
                for name, row in db['matrix'].items()
            }
        (directory / (key + '.comparison.json')).write_text(json.dumps(diff, allow_nan=False, indent=2) + '\n')
    with NamedTemporaryFile('w', dir=directory, delete=False) as temp:
        temp.write(payload)
    os.replace(temp.name, pointer)
    return previous and previous['candidate']


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('result', type=Path)
    parser.add_argument('history', type=Path)
    args = parser.parse_args()
    print('Previous candidate:', promote(json.loads(args.result.read_text()), args.history))
