"""Run an isolated PostgreSQL instance on the hosted benchmark worker."""
import os
import secrets
import subprocess
import sys
import time
from pathlib import Path

from artifact_transport import require_single_attempt

IMAGE = 'postgres:17-bookworm@sha256:b05ed042e6779f57c6a9b67eb475035c254a7ac8b6dfb1280491aa5bd83da3b8'
NAME = 'benchmark-postgres'
LABEL = 'org.kotlinorm.benchmark.run'


def start(run):
    """Provision a disposable database owned by a non-superuser, with synchronous commits."""
    private = Path(os.environ['RUNNER_TEMP']) / 'benchmark-private'
    private.mkdir(mode=0o700, exist_ok=False)
    password = secrets.token_urlsafe(32)
    path = private / 'benchmark-password'
    with os.fdopen(os.open(path, os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600), 'w') as out:
        out.write(password)
    with open(os.environ['GITHUB_ENV'], 'a') as out:
        out.write(f'BENCH_DB_PASSWORD_FILE={path}\n')
    admin = secrets.token_urlsafe(32)
    with os.fdopen(os.open(private / 'postgres.env', os.O_CREAT | os.O_EXCL | os.O_WRONLY, 0o600), 'w') as out:
        out.write(f'POSTGRES_PASSWORD={admin}\nBENCH_DB_PASSWORD={password}\n')
    subprocess.run(['docker', 'run', '-d', '--name', NAME, '--label', f'{LABEL}={run}',
                    '-e', 'POSTGRES_PASSWORD', '-p', '127.0.0.1:15432:5432', IMAGE,
                    '-c', 'shared_buffers=256MB', '-c', 'timezone=UTC', '-c', 'fsync=on',
                    '-c', 'synchronous_commit=on', '-c', 'full_page_writes=on'],
                   env=dict(os.environ, POSTGRES_PASSWORD=admin), check=True)
    # The temporary init server only accepts Unix sockets. Wait for the final TCP server.
    for _ in range(90):
        if subprocess.run(['docker','exec',NAME,'pg_isready','-h','127.0.0.1','-U','postgres']).returncode == 0:
            break
        time.sleep(2)
    else:
        raise TimeoutError('PostgreSQL did not start')
    subprocess.run(['docker','exec','-i',NAME,'psql','-U','postgres','-v','ON_ERROR_STOP=1'],
                   input=f"CREATE ROLE orm_benchmark LOGIN PASSWORD '{password}';\n"
                         "CREATE DATABASE orm_benchmark_040 OWNER orm_benchmark;\n",
                   text=True, check=True, capture_output=True)


if __name__ == '__main__':
    if os.environ.get('GITHUB_ACTIONS') != 'true' or os.environ.get('GITHUB_EVENT_NAME') != 'workflow_dispatch':
        raise RuntimeError('Manual hosted benchmark only')
    run = os.environ['GITHUB_RUN_ID']
    if sys.argv[1] == 'start':
        require_single_attempt()
        start(run)
    elif sys.argv[1] == 'stop':
        owner = subprocess.run(['docker','inspect',NAME,'--format','{{index .Config.Labels "'+LABEL+'"}}'],
                               capture_output=True, text=True)
        if owner.returncode == 0 and owner.stdout.strip() == run:
            subprocess.run(['docker','rm','-fv',NAME], check=True)
