"""Measure all adapters on the same eight base workloads in a disposable CI database."""
import json
import math
import os
import random
import statistics
from pathlib import Path

import ci_experiment as ci
from benchmark_report import READ_WARMUPS, ADAPTERS
from extended import invoke, java, root


def validate(cp):
    """Require data, SQL and resource checks before timing the same runtime and server."""
    base = [java, *ci.JVM_ARGS, '-cp', cp]
    directory = root / 'base-validation'
    snapshot = root / 'base-environment.json'
    if not invoke(base + ['com.kotlinorm.benchmark.ValidateBenchmark', directory], 'base-validation'):
        raise RuntimeError('Base validation failed')
    gate = ci.read_json(directory / 'PASS.json')
    if gate['status'] != 'PASS' or gate.get('adapters') != list(ADAPTERS):
        raise ValueError('Missing successful base validation')
    if not invoke(base + ['com.kotlinorm.benchmark.InspectEnvironment', snapshot], 'base-environment'):
        raise RuntimeError('Environment inspection failed')
    if ci.read_json(snapshot) != ci.read_json(directory / 'environment.json'):
        raise ValueError('Server or JVM configuration changed after validation')


def measure(cp, kind, params):
    """Use the pilot timings and reject any cell with a different workload, unit or sample count."""
    label = ci.cell_name(dict(kind=kind, block=1, params=params))
    target = root / (label + '.json')
    read = kind == 'read'
    benchmark = 'com.kotlinorm.benchmark.' + ('ReadBenchmark.query' if read else 'InsertBenchmark.insertTransaction')
    args = [java, '-cp', cp, 'org.openjdk.jmh.Main', benchmark, '-f', '1', '-foe', 'true', '-t', '1',
            '-jvm', java, '-jvmArgs', ' '.join(ci.JVM_ARGS), '-rf', 'json', '-rff', target]
    for key, value in sorted(params.items()):
        args += ['-p', f'{key}={value}']
    if read:
        args += ['-bm', 'avgt', '-tu', 'us', '-wi', str(READ_WARMUPS), '-w', '1s', '-i', '3', '-r', '1s']
    else:
        args += ['-bm', 'ss', '-tu', 'us', '-wi', '5', '-i', '5', '-bs', '1', '-wbs', '1']
    if not invoke(args, label):
        raise RuntimeError(label)

    # Unpack exactly one JMH case and one fork, then average the measured iterations only.
    item, = ci.read_json(target)
    metric = item['primaryMetric']
    samples, = metric['rawData']
    if (item['benchmark'] != benchmark or item['threads'] != 1 or metric['scoreUnit'] != 'us/op'
            or item['params'] != {k: str(v) for k, v in params.items()}
            or len(samples) != (3 if read else 5) or not all(math.isfinite(v) and v > 0 for v in samples)):
        raise ValueError('Unexpected base measurement for ' + label)
    return statistics.mean(samples)


def main():
    """Run the deterministic pilot order and publish a complete table in canonical column order."""
    if os.environ.get('GITHUB_ACTIONS') != 'true' or os.environ.get('GITHUB_EVENT_NAME') != 'workflow_dispatch':
        raise RuntimeError('Hosted manual dispatch only')
    ci.require_single_attempt()
    database = os.environ.get('ORM_DB', 'mysql')
    if database not in ('mysql', 'postgres'):
        raise ValueError('Unknown benchmark database')
    cp = Path('build/runtime-classpath.txt').read_text().strip()
    validate(cp)

    report = ['| Workload | Rows | ' + ' | '.join(ADAPTERS) + ' |', '|---|---:|' + '---:|' * len(ADAPTERS)]
    for kind, params in ci.cases('pilot'):
        # Repeat the seeded per-workload shuffle from ci_experiment on both databases.
        order = list(ADAPTERS)
        random.Random(str(ci.SEED) + json.dumps(params, sort_keys=True)).shuffle(order)
        scores = {orm: measure(cp, kind, dict(orm=orm, **params)) for orm in order}
        values = ' | '.join(f'{scores[orm]:.3f}' for orm in ADAPTERS)
        rows = params.get('resultRows', params.get('transactionRows'))
        report.append(f"| {params.get('projection', 'insert')} | {rows} | {values} |")
    if len(report) != 10:
        raise ValueError('Expected eight workloads')
    with open(os.environ['GITHUB_STEP_SUMMARY'], 'a') as output:
        print(f'## {database} · mean µs/op\n', *report, '', sep='\n', file=output)
    print('::notice title=Base mean::' + '%0A'.join(report))


if __name__ == '__main__':
    main()
