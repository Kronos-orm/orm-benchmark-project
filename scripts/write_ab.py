"""Hosted-only, counterbalanced comparison of three sealed Kronos builds on one MySQL instance."""
import math
import os
from pathlib import Path
import re
from statistics import fmean, median
import subprocess
import sys
from types import SimpleNamespace

import artifact_transport as transport
import ci_experiment as ci
from secret_audit import verify_receipt

ROOT = Path(os.environ['PROFILE_DIR']).resolve()
BENCHMARK = '1f344a48607f5746b7417b4ba33d1a57bdcccfc7'
BUILDS = {
    'A': ('51064914306', '0056ff0b9873d42fb5c60764076d90b63d4ffe2a'),
    'B': ('51220787528', '0dfe16f71b1e6c678df47cd4a006fc384098d384'),
    'C': (os.environ['CANDIDATE_RUN_ID'], os.environ['EXPECTED_KRONOS_SHA']),
}
# Each version runs first, middle and last twice. Adjacent blocks reverse order.
ORDERS = ('ABC', 'CBA', 'BCA', 'ACB', 'CAB', 'BAC')
TARGET = 'com.kotlinorm.benchmark.InsertBenchmark.insertTransaction'
WARMUP, MEASURE = 40, 100


def recover():
    """Download into disjoint directories and authenticate the original validation and pilot receipts.

    This is the only step with a GitHub token. No candidate JVM executes during recovery.
    The benchmark revision must be identical for all three, including the fixture and JDBC driver.
    """
    config = ci.read_json(Path('config/mysql.json'))
    image = config['tag'] + '@' + config['digest']
    for key, (run_id, sha) in BUILDS.items():
        if not re.fullmatch('[0-9a-f]{40}', sha):
            raise ValueError('A full candidate commit is required')
        folder = ROOT / key
        plan = transport.freeze_artifacts(run_id, BENCHMARK)
        transport.download_artifacts(plan, folder)
        original = folder / 'approved-preflight'
        frozen = folder / 'reuse-plan.json'
        ci.write_json(frozen, dict(candidateGitSha=sha, benchmarkGitSha=BENCHMARK,
                                   workflowRunAttempt='1', reuseArtifacts=plan))
        bundle = folder / 'runtime-bundle'
        ci.reuse(SimpleNamespace(bundle=bundle, frozen=frozen, source_run_id=run_id,
                                 gate=original/'gate', pilot=original/'pilot', pilot_review='{}'))
        if ci.read_json(bundle / 'build-manifest.json')['mysqlImage'] != image:
            raise ValueError('All pilots must use the pinned database image')
    with Path(os.environ['GITHUB_ENV']).open('a') as env:
        env.write(f'MYSQL_IMAGE={image}\n')


def runtime(key):
    """Recheck bundle bytes and source identity before and after the full alternating sequence."""
    folder = ROOT / key
    seal = ci.read_json(folder / 'approved-preflight/pilot/pilot-review.json')['bundleSha256']
    manifest = ci.verify(folder / 'runtime-bundle', seal)
    if (str(manifest['workflowRunId']), manifest['candidateGitSha']) != BUILDS[key] or manifest['benchmarkGitSha'] != BENCHMARK:
        raise ValueError('Unexpected producer identity')
    return dict(manifest, bundleSha256=seal)


def sample(key, block, rows, manifest):
    """Measure one fresh JMH fork. Every iteration resets, executes and validates one transaction.

    Only the sample count differs from the short pilot. The sealed benchmark still checks affected
    rows, stored count and all returned values. A failed transaction or missing sample aborts the run.
    """
    java = Path(os.environ['JAVA_HOME']) / 'bin/java'
    bundle = ROOT / key / 'runtime-bundle'
    cp = os.pathsep.join(str(bundle / entry) for entry in manifest['runtimeClasspathRelative'])
    stem = ROOT / f'{block}-{key}-{rows}'
    args = [java, '-cp', cp, 'org.openjdk.jmh.Main', '^' + re.escape(TARGET) + '$',
            '-f', '1', '-foe', 'true', '-t', '1', '-jvm', java, '-jvmArgs', ' '.join(ci.JVM_ARGS),
            '-rf', 'json', '-rff', stem.with_suffix('.json'), '-bm', 'ss', '-tu', 'us',
            '-wi', WARMUP, '-i', MEASURE, '-bs', '1', '-wbs', '1',
            '-p', 'orm=Kronos', '-p', f'transactionRows={rows}']
    if ci.run(args, stem.with_suffix('.log'), ROOT):
        raise RuntimeError(f'Failed fork {block}-{key}-{rows}')
    result, = ci.read_json(stem.with_suffix('.json'))
    metric = result['primaryMetric']
    samples, = metric['rawData']
    expected = dict(benchmark=TARGET, mode='ss', forks=1, threads=1,
                    params=dict(orm='Kronos', transactionRows=str(rows)),
                    warmupIterations=WARMUP, measurementIterations=MEASURE,
                    warmupBatchSize=1, measurementBatchSize=1)
    if any(result.get(k) != v for k, v in expected.items()) or metric['scoreUnit'] != 'us/op':
        raise ValueError('Unexpected experiment settings')
    if len(samples) != MEASURE or not all(math.isfinite(v) and v > 0 for v in samples):
        raise ValueError('Incomplete transaction observations')
    return fmean(samples), median(samples), sorted(samples)[94]


def report(results):
    """Show every fork mean and paired changes without treating individual transactions as independent forks.

    Raw arithmetic means retain stalls. Also display the median within-block ratio and the number of
    faster candidate forks so one outlier cannot be mistaken for consistent improvement.
    """
    lines = ['## Same-host writes (microseconds per transaction)',
             ' '.join(f'{k}={sha[:12]}' for k, (_, sha) in BUILDS.items()),
             f'Each cell: one fork, {WARMUP} warmup and {MEASURE} measured transactions.',
             'Negative change means less time. Diagnostic only.\n',
             '|Rows|Order|A|B|C|', '|---:|---|---:|---:|---:|']
    for rows, blocks in results.items():
        for order, block in zip(ORDERS, blocks):
            lines.append(f'|{rows}|{order}|' + ''.join(f'{block[k]:.3f}|' for k in BUILDS))
        means = {k: fmean(block[k] for block in blocks) for k in BUILDS}
        lines.append(f'|{rows}|mean|' + ''.join(f'{means[k]:.3f}|' for k in BUILDS))
    for rows, blocks in results.items():
        for ref in ('A', 'B'):
            deltas = [block['C'] / block[ref] - 1 for block in blocks]
            mean_change = fmean(b['C'] for b in blocks) / fmean(b[ref] for b in blocks) - 1
            lines.append(f'\n{rows} rows C vs {ref}: mean change {mean_change:+.2%}, '
                         f'median paired change {median(deltas):+.2%}, faster {sum(d < 0 for d in deltas)}/{len(blocks)}')
    return '\n'.join(lines) + '\n'


def read_curve(versions):
    """Keep identical fork setup and vary only the observed time window, with JMH compiler counters.

    The first three measured seconds follow the pilot warmup. Compare them to the final
    three in the same JVM so startup costs are visible without pooling different runners.
    """
    lines = ['Scalar microseconds/op after 2s warmup: first 3s / final 3s of 12s']
    java = Path(os.environ['JAVA_HOME']) / 'bin/java'
    for repeat, rows, order in [(0,1,'BCJ'), (0,100,'JCB'), (1,100,'BCJ'), (1,1,'JCB')]:
        for label in order:
            key = 'C' if label == 'J' else label
            bundle = ROOT / key / 'runtime-bundle'
            cp = os.pathsep.join(str(bundle / entry) for entry in versions[key]['runtimeClasspathRelative'])
            stem = ROOT / f'read-{repeat}-{rows}-{label}'
            orm = 'Jimmer' if label == 'J' else 'Kronos'
            args = [java, '-cp', cp, 'org.openjdk.jmh.Main', '^com[.]kotlinorm[.]benchmark[.]ReadBenchmark[.]query$',
                    '-f','1','-foe','true','-t','1','-jvm',java,'-jvmArgs',' '.join(ci.JVM_ARGS),
                    '-rf','json','-rff',stem.with_suffix('.json'),'-bm','avgt','-tu','us',
                    '-prof','comp','-wi','2','-w','1s','-i','12','-r','1s','-p','orm='+orm,'-p','projection=scalar',
                    '-p','access=uniform','-p','tableRows=100000','-p',f'resultRows={rows}']
            if ci.run(args, stem.with_suffix('.log'), ROOT):
                raise RuntimeError('Scalar diagnostic failed')
            result, = ci.read_json(stem.with_suffix('.json'))
            values, = result['primaryMetric']['rawData']
            if len(values)!=12 or not all(math.isfinite(v) and v>0 for v in values):
                raise ValueError('Incomplete scalar curve')
            # JMH compiler profiler counts global compiler thread time in milliseconds.
            # It includes driver and harness compilation and is not elapsed latency.
            metric = result['secondaryMetrics']['compiler.time.profiled']
            compile_ms = metric['score']
            lines.append(f'{repeat} {rows} {label}: {fmean(values[:3]):.3f} / {fmean(values[-3:]):.3f} comp_ms={compile_ms:.1f}')
    return chr(10).join(lines)


def write_stages(versions):
    """Instrument only separate diagnostic JVMs after all uninstrumented transactions finish."""
    java = Path(os.environ['JAVA_HOME']) / 'bin'
    flag = '--add-exports=java.base/jdk.internal.org.objectweb.asm=ALL-UNNAMED'
    classes = ROOT/'classes'
    classes.mkdir()
    def cp(key):
        return os.pathsep.join(str(ROOT/key/'runtime-bundle'/x) for x in versions[key]['runtimeClasspathRelative'])
    def invoke(args, name):
        log=ROOT/(name+'.log')
        if ci.run(args,log,ROOT):
            raise RuntimeError(name)
        return log.read_text()
    invoke([java/'javac',flag,'-proc:none','-cp',cp('C'),'-d',classes,'scripts/ReadStages.java'],'compile')
    (ROOT/'manifest').write_text('Premain-Class: ReadStages'+chr(10))
    jar=ROOT/'timing.jar'
    invoke([java/'jar','cfm',jar,ROOT/'manifest','-C',classes,'.'],'pack')
    lines=['Single insert mean/p50/p95 ns: execute, commit, remainder']
    for i,key in enumerate('ABCCBA'):
        log=invoke([java/'java',flag,*ci.JVM_ARGS,'-javaagent:'+str(jar),'-cp',str(jar)+os.pathsep+cp(key),
                    'ReadStages','write'],'tx'+str(i))
        data=re.findall(r'^TX ([0-9]+ [0-9]+ [0-9]+)$',log,re.M)
        if len(data)!=3: raise ValueError('Missing stage')
        lines.append(key+' '+', '.join(data))
    return chr(10).join(lines)


def record():
    """Alternate revisions and row counts on one host; publish only the audited numerical summary.

    Keep raw JSON and commands outside the report directory. Record all seals alongside the report
    so the audit covers the reference versions as well as the candidate and current execution.
    """
    versions = {key: runtime(key) for key in BUILDS}
    if os.environ.get('ONLY_COMPILATION') == 'true':
        # Only numerical diagnostics from the already validated scalar workload.
        curve = read_curve(versions)
        if versions != {key: runtime(key) for key in BUILDS}:
            raise ValueError('Runtime changed during compilation diagnostic')
        print('::notice title=Compilation curve::' + curve.replace(chr(10), '%0A'))
        return
    results = {1: [], 100: []}
    for index, order in enumerate(ORDERS):
        for rows in ((1, 100) if index % 2 == 0 else (100, 1)):
            results[rows].append({k: sample(k, index, rows, versions[k]) for k in order})
    curve = read_curve(versions) + chr(10) + write_stages(versions)
    if versions != {key: runtime(key) for key in BUILDS}:
        raise ValueError('Runtime changed during comparison')
    out = ROOT / 'summary'
    out.mkdir()
    execution = os.environ['GITHUB_RUN_ID']
    manifest = dict(versions['C'], executionWorkflowRunId=execution,
                    executionWorkflowRunAttempt='1', executionStage='write-ab',
                    comparedBundles={k: v['bundleSha256'] for k, v in versions.items()})
    ci.write_json(out / 'build-manifest.json', manifest)
    # Keep the mean including stalls. Distinguish shifts in the typical transaction from long tails.
    means = {n: [{k: v[0] for k, v in block.items()} for block in blocks] for n, blocks in results.items()}
    tails = ['Median of six fork p50 / p95 (us)']
    for n, blocks in results.items():
        for k in BUILDS:
            tails.append(f'{n} {k}: {median(b[k][1] for b in blocks):.3f} / {median(b[k][2] for b in blocks):.3f}')
    summary = report(means) + chr(10) + chr(10).join(tails) + chr(10) + curve
    (out / 'writes.md').write_text(summary)
    subprocess.run([sys.executable, '-B', 'scripts/secret_audit.py', 'audit', out], check=True)
    verify_receipt(out, manifest, execution)
    with Path(os.environ['GITHUB_STEP_SUMMARY']).open('a') as stream:
        stream.write(summary)
    print('::notice title=Write AB::' + summary.replace('%', '%25').replace('\n', '%0A'))


if __name__ == '__main__':
    if os.environ.get('GITHUB_ACTIONS') != 'true' or os.environ.get('GITHUB_EVENT_NAME') != 'workflow_dispatch':
        raise SystemExit('Manual hosted diagnostics only')
    transport.require_single_attempt()
    os.umask(0o077)
    {'recover': recover, 'record': record}[sys.argv[1]]()
