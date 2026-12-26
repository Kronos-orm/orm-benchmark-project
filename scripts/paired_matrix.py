"""Five paired forks per workload on the same hosted database and JVM installation."""
import math
import os
import random
import re
from dataclasses import dataclass
from pathlib import Path
from statistics import fmean, median

import ci_experiment as ci
from profile_kronos import JAVA, PRIVATE

BASELINE = '33312279bc7269a599fb862fcffd7f26933a5f4e'
PACKAGE = 'com.kotlinorm.benchmark.'
EXTENDED = PACKAGE + 'ExtendedBenchmark'
SUPPLEMENT = PACKAGE + 'SupplementBenchmark'
EXTRA = ('lookupHit', 'lookupMiss', 'in10', 'in100', 'firstFiltered', 'filteredPage', 'countChildren', 'grouped')
BLOCKS = 5
# The dual-database comparison uses the same timed warmup for every read adapter.
READ_WARMUPS = 8


@dataclass(frozen=True)
class Case:
    name: str
    method: str
    threads: int
    params: dict
    write: bool = False

    @property
    def iterations(self):
        # Writes are whole verified transactions. Reads are one-second iteration means.
        if self.write:
            return 60
        return 9 if self.method.startswith(EXTENDED) else 5


def cases():
    """Pair the complete matrix, including the eight supplemental reads."""
    for kind, params in ci.cases('pilot'):
        if kind == 'read':
            name = params['projection'] + str(params['resultRows'])
            yield Case(name, PACKAGE + 'ReadBenchmark.query', 1, params)
        else:
            name = 'insert' + str(params['transactionRows'])
            yield Case(name, PACKAGE + 'InsertBenchmark.insertTransaction', 1, params, True)
    for op in EXTRA:
        yield Case(op, SUPPLEMENT + '.read', 1, dict(op=op))
    for threads in (1, 4):
        for op in ('page', 'seek', 'join', 'load'):
            yield Case(op + str(threads), EXTENDED + '.read', threads, dict(op=op))
    for op in ('batch', 'update', 'delete'):
        yield Case(op + '1', EXTENDED + '.write', 1, dict(op=op), True)


def classpath(key, sha):
    """Check the resolved Kronos jars against the appropriate sealed candidate.

    The two builds use identical Maven coordinates. Reject a stale Gradle cache hit
    before taking any samples, even if the requested source commits are correct.
    """
    baseline = key == 'B'
    work = PRIVATE / 'previous' if baseline else Path.cwd()
    archive = PRIVATE / 'baseline' if baseline else PRIVATE
    review = ci.read_json(archive / 'approved-preflight/pilot/pilot-review.json')
    manifest = ci.verify(archive / 'runtime-bundle', review['bundleSha256'])
    if manifest['candidateGitSha'] != sha:
        raise ValueError('Unexpected paired revision ' + key)
    cp = (work / 'build/runtime-classpath.txt').read_text().strip()
    names = {Path(name).name for name in manifest['candidateJars']}
    hashes = set(manifest['candidateJars'].values())
    entries = [Path(entry) for entry in cp.split(os.pathsep)]
    jars = [p for p in entries if p.is_file() and (p.name in names or 'com.kotlinorm' in p.parts)]
    if not jars or any(ci.digest(jar) not in hashes for jar in jars):
        raise ValueError('Resolved Kronos jars differ from verified build ' + key)
    return cp


def preflight(key, cp, invoke):
    """Independently audit both adapters, including generated SQL and write boundaries."""
    base = [JAVA, *ci.JVM_ARGS, '-cp', cp]
    directory = PRIVATE / ('paired-check-' + key)
    if not invoke(base + [PACKAGE + 'ValidateBenchmark', directory], 'paired-base-' + key):
        raise RuntimeError('Base audit failed ' + key)
    if ci.read_json(directory / 'PASS.json')['status'] != 'PASS':
        raise ValueError('Missing base validation receipt ' + key)
    for action in ('seed', 'Kronos'):
        if not invoke(base + [EXTENDED, action], 'paired-' + action + '-' + key):
            raise RuntimeError('Extended audit failed ' + key)
    if not invoke(base + [EXTENDED, 'seed'], 'seed-supplement-' + key):
        raise RuntimeError('Supplement seed failed ' + key)
    if not invoke(base + [SUPPLEMENT, 'Kronos'], 'audit-supplement-' + key):
        raise RuntimeError('Supplement audit failed ' + key)
    return ci.read_json(directory / 'environment.json')


def sample(case, cp, name, invoke, adapter="Kronos"):
    """Run a single JMH fork, preserving setup, teardown and full result checks.

    Recreate the graph before each extended write so the preceding revision cannot
    leave dead tuples and index churn for its counterpart. No reset is timed.
    """
    if case.method == EXTENDED + '.write':
        if not invoke([JAVA, *ci.JVM_ARGS, '-cp', cp, EXTENDED, 'seed'], 'seed-' + name):
            raise RuntimeError('Cannot initialize paired write ' + name)
    path = PRIVATE / (name + '.json')
    params = dict(orm=adapter, **{k: str(v) for k, v in case.params.items()})
    mode, warmup = ('ss', 30) if case.write else ('avgt', READ_WARMUPS)
    args = [JAVA, '-cp', cp, 'org.openjdk.jmh.Main', '^' + re.escape(case.method) + '$',
            '-f', 1, '-foe', 'true', '-t', case.threads, '-jvm', JAVA, '-jvmArgs', ' '.join(ci.JVM_ARGS),
            '-rf', 'json', '-rff', path, '-tu', 'us', '-bm', mode, '-wi', warmup, '-i', case.iterations,
            '-bs', 1, '-wbs', 1]
    if not case.write:
        args += ['-w', '1s', '-r', '1s']
    for field, value in sorted(params.items()):
        args += ['-p', f'{field}={value}']
    if not invoke(args, name):
        raise RuntimeError('Failed pair ' + name)
    cell, = ci.read_json(path)
    expected = dict(benchmark=case.method, params=params, threads=case.threads, forks=1, mode=mode,
                    warmupIterations=warmup, measurementIterations=case.iterations,
                    warmupBatchSize=1, measurementBatchSize=1)
    metric = cell['primaryMetric']
    values, = metric['rawData']
    if any(cell.get(k) != v for k, v in expected.items()) or metric['scoreUnit'] != 'us/op':
        raise ValueError('Unexpected JMH configuration ' + name)
    if len(values) != case.iterations or not all(math.isfinite(v) and v > 0 for v in values):
        raise ValueError('Incomplete measurements ' + name)
    return values


def summary(case, pairs):
    """Describe within-pair changes, retaining all stalls and all five fork means.

    P95 uses the nearest rank over measurements. Read observations are iteration
    means, not request percentiles. Single-shot writes are individual transactions.
    """
    changes = [100 * (fmean(p['C']) / fmean(p['B']) - 1) for p in pairs]
    line = [case.name]
    for key in 'BC':
        forks = [pair[key] for pair in pairs]
        values = sorted(v for fork in forks for v in fork)
        tail = values[math.ceil(.95 * len(values)) - 1]
        line.append(f'{key}={fmean(values):.2f}/{tail:.2f}')
        line.append('[' + ','.join(f'{fmean(fork):.2f}' for fork in forks) + ']')
    line.append(f'med={median(changes):+.2f}')
    line.append('d=[' + ','.join(f'{v:+.2f}' for v in changes) + ']')
    return ' '.join(line)


def notice(title, lines):
    """Emit only synthetic labels and statistics, never raw commands or paths."""
    text = '\n'.join(lines)
    escaped = text.replace('%', '%25').replace('\n', '%0A')
    if len(escaped) >= 3800:
        raise ValueError('Paired summary exceeds annotation budget')
    print('::notice title=' + title + '::' + escaped)
    with open(os.environ['GITHUB_STEP_SUMMARY'], 'a') as stream:
        stream.write(f'## {title}\n\n```text\n{text}\n```\n\n')


def compare(workloads, paths, invoke):
    """Run each pair adjacently, swapping its order across blocks.

    Shuffle the case order deterministically to distribute long-running operations
    across the run. Every read sees the same fixed range even after a write trial.
    """
    observations = {case.name: [] for case in workloads}
    for block in range(BLOCKS):
        schedule = list(enumerate(workloads))
        random.Random(ci.SEED + block).shuffle(schedule)
        for index, case in schedule:
            order = 'BC' if (index + block) % 2 == 0 else 'CB'
            pair = {}
            for key in order:
                name = f'paired-{block}-{case.name}-{key}'
                pair[key] = sample(case, paths[key], name, invoke)
            observations[case.name].append(pair)
        print(f'Completed {len(workloads)} cases, paired block {block + 1}/{BLOCKS}', flush=True)
    return [summary(c, observations[c.name]) for c in workloads]


def run(invoke):
    """Audit both builds and preserve priority evidence before repeated large table seeds.

    Both builds use the same runner, server and connection settings. Publish each
    complete group immediately. A later missing group still fails the job.
    """
    engine = os.environ['ORM_DB']
    candidate = os.environ['EXPECTED_KRONOS_SHA']
    if engine not in ('mysql', 'postgres') or candidate == BASELINE:
        raise ValueError('Invalid paired comparison')
    paths = {'B': classpath('B', BASELINE), 'C': classpath('C', candidate)}
    if preflight('B', paths['B'], invoke) != preflight('C', paths['C'], invoke):
        raise ValueError('Paired environments differ')
    workloads = list(cases())
    if len({c.name for c in workloads}) != 27:
        raise ValueError('Expected 27 unique scenarios')
    groups = {
        'reads': [c for c in workloads if c.method == EXTENDED + '.read'],
        'supplement': [c for c in workloads if c.method == SUPPLEMENT + '.read'],
        'writes': [c for c in workloads if c.write],
        'projections': [c for c in workloads if c.method == PACKAGE + 'ReadBenchmark.query'],
    }
    if [len(group) for group in groups.values()] != [8, 8, 5, 6]:
        raise ValueError('Incomplete paired scenario coverage')
    header = [f'{engine} B={BASELINE} C={candidate}',
              'us/op mean/P95 [fork means] med=median paired change d=each change (percent)']
    for group, items in groups.items():
        unit = 'individual transactions' if group == 'writes' else 'one-second iteration means'
        lines = compare(items, paths, invoke)
        notice('Paired ' + group, header + ['P95 of ' + unit] + lines)


@dataclass(frozen=True)
class DiagnosticCase(Case):
    @property
    def iterations(self):
        return 40 if self.write else 4


def screen(invoke):
    """Triage only. Never mix these short forks into the five-block release comparison."""
    engine = os.environ['ORM_DB']
    candidate = os.environ['EXPECTED_KRONOS_SHA']
    if engine not in ('mysql', 'postgres') or candidate == BASELINE:
        raise ValueError('Invalid diagnostic pair')
    paths = {'B': classpath('B', BASELINE), 'C': classpath('C', candidate)}
    if preflight('B', paths['B'], invoke) != preflight('C', paths['C'], invoke):
        raise ValueError('Diagnostic environments differ')
    # The competitor uses the same schema and connection settings as both Kronos builds.
    for action in ('seed', 'Ktorm'):
        if not invoke([JAVA, *ci.JVM_ARGS, '-cp', paths['C'], EXTENDED, action], 'screen-' + action):
            raise RuntimeError('Ktorm extension audit failed')
    lines = [engine + ' baseline=' + BASELINE + ' candidate=' + candidate]
    for index, base in enumerate(cases()):
        if base.name not in ('scalar1','scalar100','entity1','insert100') and base.method != EXTENDED + '.read':
            continue
        case = DiagnosticCase(**vars(base))
        reference = 'Jimmer' if case.name.startswith(('scalar', 'entity')) else 'Ktorm'
        pair = {}
        for key in ('BC' if index % 2 == 0 else 'CB'):
            pair[key] = sample(case, paths[key], 'screen-' + case.name + key, invoke)
        other = sample(case, paths['C'], 'screen-' + case.name + reference, invoke, reference)
        lines.append(summary(case,[pair]) + f' {reference}={fmean(other):.2f}')
    if len(lines) != 13:
        raise ValueError('Missing diagnostic rows')
    notice('Diagnostic pairs', lines)
