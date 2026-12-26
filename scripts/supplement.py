"""Validate and optionally time the supplemental reads in an isolated hosted database."""
import math
import os
import re
import sys
from pathlib import Path

from extended import READ_WARMUPS, ci, invoke, java, orms, root, target, p

SUITE = 'com.kotlinorm.benchmark.SupplementBenchmark'
OPS = ('lookupHit','lookupMiss','in10','in100','firstFiltered','filteredPage','countChildren','grouped')


def audit(cp):
    """Recreate the relation tables after write trials and inspect both cold and warm calls."""
    base = [java, *ci.JVM_ARGS, '-cp', cp]
    if not invoke(base + [target, 'seed'], 'supplement-seed'):
        raise RuntimeError('Supplement seed failed')
    errors = []
    for orm in orms:
        label = 'supplement-' + orm
        ok = invoke(base + [SUITE, orm], label)
        lines = (root / (label + '.log')).read_text(errors='replace')
        done = re.findall(r'^AUDIT (\w+) 1 0 0$', lines, re.M)
        if not ok or tuple(done) != OPS:
            op = OPS[len(done)] if len(done) < len(OPS) else 'teardown'
            errors.append(orm + '/' + op)
    if errors:
        raise RuntimeError('Incomplete supplemental audit ' + ', '.join(errors))
    print(f'::notice title=Supplement audit::{len(orms)} adapters x {len(OPS)} cases x 2 calls; one SQL each; no leaked connections')


def measure(cp):
    """Use the same iteration protocol as the single-reader extended suite, in separate forks."""
    output = root / 'supplement.json'
    args = [java, '-cp', cp, 'org.openjdk.jmh.Main', '^'+re.escape(SUITE+'.read')+'$',
            '-foe', 'true', '-t', '1', '-f', '1', '-jvm', java, '-jvmArgs', ' '.join(ci.JVM_ARGS),
            '-tu', 'us', '-rf', 'json', '-rff', output, '-wi', str(READ_WARMUPS), '-w', '1s', '-i', '3', '-r', '1s']
    if not invoke(args, 'supplement'):
        raise RuntimeError('Supplement measurement failed')
    cells = {}
    for item in ci.read_json(output):
        key = (item['params']['op'], item['params']['orm'])
        metric = item['primaryMetric']
        values, = metric['rawData']
        if (key in cells or item['threads'] != 1 or item['forks'] != 1 or item['mode'] != 'avgt'
                or metric['scoreUnit'] != 'us/op' or len(values) != 3
                or not all(math.isfinite(v) and v > 0 for v in [*values, metric['score']])):
            raise ValueError('Invalid supplemental measurement')
        cells[key] = metric['score']
    if set(cells) != {(op, orm) for op in OPS for orm in orms}:
        raise ValueError('Incomplete supplemental matrix')
    rows = ['1 ' + op + ' ' + ' '.join(f'{orm}={cells[op, orm]:.3f}' for orm in orms) for op in OPS]
    print('::notice title=Supplement mean::' + '%0A'.join(rows))


if __name__ == '__main__':
    if os.environ.get('GITHUB_EVENT_NAME') != 'workflow_dispatch':
        raise RuntimeError('Hosted dispatch required')
    p.transport.require_single_attempt()
    cp = Path('build/runtime-classpath.txt').read_text().strip()
    audit(cp)
    if sys.argv[1:] != ['--audit-only']:
        measure(cp)
