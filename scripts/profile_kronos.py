"""Remote-only diagnostics on a frozen pilot. No JMH scores or raw recordings leave the VM."""
import os
from pathlib import Path
import re
import sys
from types import SimpleNamespace

import artifact_transport as transport
import ci_experiment as ci

PILOT = '51043710668'
BENCHMARK = '1f344a48607f5746b7417b4ba33d1a57bdcccfc7'
CANDIDATE = '689c5069ff2e4d44b93f453dea5404ee0bcb3d40'
PRIVATE = Path(os.environ['PROFILE_DIR'])
BUNDLE = PRIVATE / 'runtime-bundle'
SUMMARY = Path('profile-summary')
JAVA = Path(os.environ['JAVA_HOME']) / 'bin/java'
CASES = ('entity-1', 'entity-100', 'map-1', 'map-100', 'scalar-1', 'scalar-100', 'insert-100')


def recover():
    """Pin both archives to the source run, then verify each original pilot cell and audit receipt."""
    plan = transport.freeze_artifacts(PILOT, BENCHMARK)
    transport.download_artifacts(plan, PRIVATE)
    original = PRIVATE / 'approved-preflight'
    frozen = PRIVATE / 'reuse-plan.json'
    ci.write_json(frozen, dict(candidateGitSha=CANDIDATE, benchmarkGitSha=BENCHMARK,
                               workflowRunAttempt='1', reuseArtifacts=plan))
    ci.reuse(SimpleNamespace(bundle=BUNDLE, frozen=frozen, source_run_id=PILOT,
                             gate=original/'gate', pilot=original/'pilot', pilot_review='{}'))


def verify():
    """A rebuild has its own controller SHA and producer ID. Never call it the original runtime."""
    rebuilt = os.environ.get('REBUILT_SEAL')
    seal = rebuilt or ci.read_json(PRIVATE/'approved-preflight/pilot/pilot-review.json')['bundleSha256']
    manifest = ci.verify(BUNDLE, seal)
    expected = os.environ.get('EXPECTED_KRONOS_SHA') or ('' if rebuilt else CANDIDATE)
    identity = (expected, os.environ['GITHUB_SHA'] if rebuilt else BENCHMARK,
                os.environ['GITHUB_RUN_ID'] if rebuilt else PILOT)
    actual = (manifest['candidateGitSha'], manifest['benchmarkGitSha'], str(manifest['workflowRunId']))
    if actual != identity or not re.fullmatch('[0-9a-f]{40}', expected):
        raise ValueError('Runtime source or producer mismatch')
    mysql = ci.read_json(Path('config/mysql.json'))
    if manifest['mysqlImage'] != mysql['tag'] + '@' + mysql['digest']:
        raise ValueError('Unexpected database image')
    with Path(os.environ['GITHUB_ENV']).open('a') as env:
        env.write(f"MYSQL_IMAGE={manifest['mysqlImage']}\nBUNDLE_SEAL={seal}\n")


def workloads():
    """Use the pinned pilot parameters, excluding other ORMs and unrequested row counts."""
    selected = {}
    for kind, values in ci.cases('pilot'):
        key = f"{values['projection']}-{values['resultRows']}" if kind == 'read' else f"insert-{values['transactionRows']}"
        if key in CASES:
            selected[key] = (kind, dict(values, orm='Kronos'))
    if tuple(selected) != CASES:
        raise ValueError('Profile scenarios differ from the expected pilot order')
    selected["ktorm-100"] = ("insert", dict(selected["insert-100"][1], orm="Ktorm"))
    return selected


def sample(label, kind, params, classpath):
    """Attach recording only to the JMH child. Keep setup and harness output in private files."""
    method = 'ReadBenchmark.query' if kind == 'read' else 'InsertBenchmark.insertTransaction'
    target = 'com.kotlinorm.benchmark.' + method
    result = PRIVATE / (label + '.json')
    recording = PRIVATE / (label + '.jfr')
    settings = Path('scripts/kronos-profile.jfc').resolve()
    if kind != 'read':
        # Record socket waits only for the two write diagnostics, never in the scored run.
        extra = '<event name="jdk.SocketRead"><setting name="enabled">true</setting><setting name="threshold">0 ms</setting><setting name="stackTrace">true</setting></event>'
        writes = PRIVATE / 'writes.jfc'
        writes.write_text(settings.read_text().replace('</configuration>', extra + '</configuration>'))
        settings = writes
    flags = [*ci.JVM_ARGS, '-XX:FlightRecorderOptions=stackdepth=128',
             f'-XX:StartFlightRecording=settings={settings},filename={recording},dumponexit=true']
    args = [JAVA, '-cp', classpath, 'org.openjdk.jmh.Main', '^' + re.escape(target) + '$',
            '-f', '1', '-foe', 'true', '-t', '1', '-jvm', JAVA, '-jvmArgs', ' '.join(flags),
            '-rf', 'json', '-rff', result, '-tu', 'us']
    for key, value in sorted(params.items()):
        args += ['-p', f'{key}={value}']
    # Inserts reset and verify one transaction per iteration. Do not batch transactions.
    if kind == 'read':
        args += ['-bm', 'avgt', '-wi', '5', '-w', '2s', '-i', '10', '-r', '2s']
    else:
        args += ['-bm', 'ss', '-wi', '80', '-i', '320', '-bs', '1', '-wbs', '1']
    if ci.run(args, PRIVATE/(label + '.log'), PRIVATE):
        raise RuntimeError('JMH failed for ' + label)
    row, = ci.read_json(result)
    if row['benchmark'] != target or row['params'] != {key: str(v) for key, v in params.items()}:
        raise ValueError('Unexpected JMH workload')
    return [recording, label, target]


def record():
    """Stream JFR through a names-only reducer. Only the report is eligible for upload after audit."""
    seal = os.environ['BUNDLE_SEAL']
    manifest = ci.verify(BUNDLE, seal)
    cp = os.pathsep.join(str(BUNDLE / entry) for entry in manifest['runtimeClasspathRelative'])
    args = [JAVA, 'scripts/ProfileRankings.java', PRIVATE/'filtered.md']
    for label, (kind, params) in workloads().items():
        args += sample(label, kind, params, cp)
    if ci.run(args, PRIVATE/'reducer.log', PRIVATE):
        raise RuntimeError('JFR reduction failed or a workload has no matching samples')
    ci.verify(BUNDLE, seal)
    manifest.update(bundleSha256=seal, executionWorkflowRunId=os.environ['GITHUB_RUN_ID'],
                    executionWorkflowRunAttempt='1', executionStage='profile')
    ci.write_json(SUMMARY/'build-manifest.json', manifest)
    header = (f"# Kronos JFR · `{manifest['candidateGitSha']}`\n\n"
              f"Producer {manifest['workflowRunId']} · seal `{seal}`\n\n"
              "Includes warmup and measurement. CPU counts Java execution samples. "
              "Allocation weights estimate bytes, not per-operation totals. "
              "Only stacks inside the benchmark method are counted. Leaf first.\n\n")
    (SUMMARY/'rankings.md').write_text(header + (PRIVATE/'filtered.md').read_text())


if __name__ == '__main__':
    if os.environ.get('GITHUB_ACTIONS') != 'true' or os.environ.get('GITHUB_EVENT_NAME') != 'workflow_dispatch':
        raise SystemExit('Manual hosted diagnostics only')
    transport.require_single_attempt()
    os.umask(0o077)
    {'recover': recover, 'verify': verify, 'record': record}[sys.argv[1]]()
