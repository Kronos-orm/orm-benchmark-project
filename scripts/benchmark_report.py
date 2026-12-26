"""Export only validated numeric JMH observations from a complete dual-database run."""
import datetime as dt
import json
import math
import os
from pathlib import Path
import re
import sys
import tomllib

from paired_matrix import BASELINE, BLOCKS, READ_WARMUPS, EXTENDED, EXTRA, PACKAGE, cases, ci, PRIVATE

ENGINES = ('mysql', 'postgres')
# Keep the archived formal experiment and its 48-cell pilot independent of
# this dual-engine report. A schema version fixes the complete adapter set.
V1_ADAPTERS = ('Jdbc', 'Kronos', 'Jpa', 'Jimmer', 'Ktorm', 'Mybatis')
ADAPTERS = (*V1_ADAPTERS, 'Exposed')
WORKLOADS = {case.name: case for case in cases()}
FORMAT = 2


def require(condition, message):
    if not condition:
        raise ValueError(message)


def read(path):
    return json.loads(path.read_text(encoding='utf8'))


def write(path, data):
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(data, allow_nan=False, separators=(',', ':')) + '\n', encoding='utf8')


def samples(raw, count):
    """Averages for one-second read iterations and whole transactions for writes."""
    require(isinstance(raw, list) and len(raw) == count, 'Wrong iteration count')
    require(all(type(n) in (float, int) and math.isfinite(n) and n > 0 for n in raw), 'Bad latency')
    return raw


def observations(cell, method, params, threads, write_case, iterations, warmups):
    """Do not copy JMH environment strings, Java flags, SQL, server addresses or logs."""
    identity = dict(benchmark=method, params={k: str(v) for k, v in params.items()},
                    threads=threads, mode='ss' if write_case else 'avgt', forks=1,
                    measurementIterations=iterations, warmupIterations=warmups)
    require(all(cell.get(key) == value for key, value in identity.items()), 'JMH configuration mismatch')
    metric = cell['primaryMetric']
    require(metric['scoreUnit'] == 'us/op', 'Unexpected measurement unit')
    raw, = metric['rawData']
    return samples(raw, iterations)


def report_adapters(data):
    """Never infer a schema from the number of completed cells."""
    version = data['schemaVersion']
    require(type(version) is int and version in (1, FORMAT), 'Unknown matrix schema')
    if version == 1:
        require('exposed' not in data.get('versions', {}), 'Exposed requires schema 2')
        return V1_ADAPTERS
    exposed = data.get('versions', {}).get('exposed')
    require(isinstance(exposed, str) and exposed.strip(), 'Missing Exposed version')
    return ADAPTERS


def validate_rows(rows, adapters):
    """Validate each workload separately so missing cells cannot cancel out extra cells."""
    require(set(rows) == set(WORKLOADS), 'Incomplete measurements')
    for name, row in rows.items():
        require(set(row) == set(adapters), f'{name}: expected {len(adapters)} adapters')
        count = (5 if name.startswith('insert') else 10) if WORKLOADS[name].write else 3
        for raw in row.values():
            samples(raw, count)


def matrix(directory):
    """Take the base, graph and supplementary observations from the same worker."""
    rows = {name: {} for name in WORKLOADS}
    for name, case in WORKLOADS.items():
        if name in EXTRA or case.method.startswith(EXTENDED):
            continue
        for orm in ADAPTERS:
            params = dict(case.params, orm=orm)
            label = ci.cell_name(dict(kind='write' if case.write else 'read', block=1, params=params))
            cell, = read(directory / (label + '.json'))
            rows[name][orm] = observations(cell, case.method, params, 1, case.write,
                                           5 if case.write else 3, 5 if case.write else READ_WARMUPS)

    for label, threads, method in [('read1', 1, EXTENDED + '.read'), ('read4', 4, EXTENDED + '.read'),
                                   ('write1', 1, EXTENDED + '.write'),
                                   ('supplement', 1, PACKAGE + 'SupplementBenchmark.read')]:
        for cell in read(directory / (label + '.json')):
            op, adapter = cell['params']['op'], cell['params']['orm']
            if label == 'supplement':
                require(op in EXTRA, 'Unknown supplemental workload')
                name = op
            else:
                name = op + str(threads)
                require(WORKLOADS[name].method == method, 'Unexpected extended workload')
            require(adapter in ADAPTERS and adapter not in rows[name], 'Duplicate or unknown adapter')
            writing = label == 'write1'
            rows[name][adapter] = observations(cell, method, dict(op=op, orm=adapter), threads,
                                               writing, 10 if writing else 3, 5 if writing else READ_WARMUPS)
    return rows


def paired(directory):
    """Keep fork boundaries. Pooling all iterations would erase the matched design."""
    result = {}
    for name, case in WORKLOADS.items():
        result[name] = {}
        for key, side in [('B', 'baseline'), ('C', 'candidate')]:
            forks = []
            for block in range(BLOCKS):
                cell, = read(directory / f'paired-{block}-{name}-{key}.json')
                forks.append(observations(cell, case.method, dict(case.params, orm='Kronos'), case.threads,
                                          case.write, case.iterations, 30 if case.write else READ_WARMUPS))
            result[name][side] = forks
    return result


def validate(db):
    """Reject incomplete shards and unexpected fields before publishing any result."""
    require(set(db) == {'matrix', 'paired', 'server'}, 'Unexpected fields in shard')
    require(re.fullmatch(r'[0-9]+(?:\.[0-9]+){1,3}', db['server']), 'Invalid server version')
    validate_rows(db['matrix'], ADAPTERS)
    require(set(db['paired']) == set(WORKLOADS), 'Incomplete block pairs')
    for name, groups in db['paired'].items():
        require(set(groups) == {'baseline', 'candidate'}, 'Unknown side')
        for forks in groups.values():
            require(len(forks) == BLOCKS, 'Expected five forks')
            for fork in forks:
                samples(fork, WORKLOADS[name].iterations)


def identity():
    """Bind both shards to this workflow, candidate and verified previous build."""
    run = os.environ['GITHUB_RUN_ID']
    candidate = os.environ['EXPECTED_KRONOS_SHA']
    controller = os.environ['GITHUB_SHA']
    require(run.isdecimal() and os.environ['GITHUB_RUN_ATTEMPT'] == '1', 'Unexpected attempt')
    require(all(re.fullmatch('[0-9a-f]{40}', sha) for sha in [candidate, controller, BASELINE]),
            'Missing revision')
    return dict(run=run, candidate=candidate, baseline=BASELINE, benchmark=controller)


def export(directory, output):
    """Verify the runtime seal and scan against the live credentials before artifact upload."""
    import subprocess
    engine = os.environ['ORM_DB']
    require(engine in ENGINES, 'Unexpected database')
    # Recovering the previous runtime also writes BUNDLE_SEAL to the shared job environment.
    # Read the candidate receipt from its own verified directory instead.
    seal = read(directory / 'approved-preflight/pilot/pilot-review.json')['bundleSha256']
    runtime = ci.verify(directory / 'runtime-bundle', seal)
    metadata = identity()
    require(runtime['candidateGitSha'] == metadata['candidate'], 'Runtime identity mismatch')
    environment = read(directory / 'base-environment.json')
    version = environment['postgresql' if engine == 'postgres' else 'mysql']
    db = dict(server=re.match(r'\d+(?:\.\d+)+', version).group(), matrix=matrix(directory), paired=paired(directory))
    validate(db)
    runtime.update(bundleSha256=seal, executionWorkflowRunId=metadata['run'],
                   executionWorkflowRunAttempt='1', executionStage='dual-report')
    write(output / 'build-manifest.json', runtime)
    write(output / (engine + '.json'), dict(identity=metadata, engine=engine, data=db))
    subprocess.run([sys.executable, 'scripts/secret_audit.py', 'audit', output], check=True)


def merge(directory, destination):
    """Revalidate both audited shards, then produce a single portable report."""
    meta = identity()
    results = {}
    for engine in ENGINES:
        shard = read(directory / (engine + '.json'))
        require(shard['identity'] == meta and shard['engine'] == engine, 'Mismatched database run')
        validate(shard['data'])
        results[engine] = shard['data']
    catalog = tomllib.loads(Path('libs.versions.toml').read_text())['versions']
    keys = ('kronos', 'kotlin', 'hibernate', 'mybatisPlus', 'mybatisDynamicSql', 'exposed', 'jimmer', 'ktorm', 'jmh', 'druid',
            'mysql-jdbc-driver', 'postgresql-jdbc-driver')
    versions = {key: catalog[key] if isinstance(catalog[key], str) else catalog[key]['strictly'] for key in keys}
    timestamp = dt.datetime.now(dt.timezone.utc).isoformat(timespec='seconds')
    report = dict(schemaVersion=FORMAT, unit='us/op', publishedAt=timestamp, **meta,
                  versions=versions, databases=results)
    report_adapters(report)
    write(destination, report)


if __name__ == '__main__':
    if sys.argv[1:] == ['export']:
        export(PRIVATE, PRIVATE / 'publication')
    elif sys.argv[1:] == ['merge']:
        merge(Path('shards'), Path('report/benchmark.json'))
    else:
        raise SystemExit('Expected export or merge')
