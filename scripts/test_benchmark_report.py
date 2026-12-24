"""Offline contract checks for the public report, using generated fixture cells only."""
import json
import os
from pathlib import Path
import tempfile
import unittest
from unittest.mock import patch

os.environ.setdefault('PROFILE_DIR', '/tmp')
os.environ.setdefault('JAVA_HOME', '/tmp')
import benchmark_report as report


def cell(method, params, threads, iterations, write=False, paired=False):
    """Include a private JVM field that must never be copied to the public report."""
    return dict(benchmark=method, params={k: str(v) for k, v in params.items()}, threads=threads, forks=1,
                mode='ss' if write else 'avgt', measurementIterations=iterations, jvmArgs=['private-jvm-flag'],
                warmupIterations=(30 if paired else 5) if write else 2,
                primaryMetric=dict(scoreUnit='us/op', rawData=[list(range(1, iterations + 1))]))


def fixture(directory):
    """Mirror the data files left by the four JMH runners, including all five pairs."""
    extended = dict(read1=[], read4=[], write1=[], supplement=[])
    for name, case in report.WORKLOADS.items():
        for orm in report.ADAPTERS:
            params = dict(case.params, orm=orm)
            if name in report.EXTRA:
                extended['supplement'].append(cell(case.method, params, 1, 3))
            elif case.method.startswith(report.EXTENDED):
                group = ('write' if case.write else 'read') + str(case.threads)
                extended[group].append(cell(case.method, params, case.threads, 10 if case.write else 3, case.write))
            else:
                label = report.ci.cell_name(dict(kind='write' if case.write else 'read', block=1, params=params))
                report.write(directory / (label + '.json'), [cell(case.method, params, 1, 5 if case.write else 3, case.write)])
        for index in range(5):
            for key in ['B', 'C']:
                params = dict(case.params, orm='Kronos')
                report.write(directory / f'paired-{index}-{name}-{key}.json',
                             [cell(case.method, params, case.threads, case.iterations, case.write, True)])
    for key, cells in extended.items():
        report.write(directory / (key + '.json'), cells)


class ReportTest(unittest.TestCase):
    def test_numeric_round_trip_and_mixed_run_rejection(self):
        with tempfile.TemporaryDirectory() as directory, patch.dict(
                os.environ, GITHUB_SHA='a' * 40, EXPECTED_KRONOS_SHA='b' * 40, GITHUB_RUN_ID='42', GITHUB_RUN_ATTEMPT='1'):
            root = Path(directory)
            fixture(root)
            db = dict(server='8.0.46', matrix=report.matrix(root), paired=report.paired(root))
            for engine in report.ENGINES:
                report.write(root / (engine + '.json'), dict(identity=report.identity(), engine=engine, data=db))
            output = root / 'benchmark.json'
            report.merge(root, output)
            self.assertNotIn('private-jvm-flag', output.read_text())
            self.assertEqual(27, len(json.loads(output.read_text())['databases']['postgres']['matrix']))
            self.assertLess(output.stat().st_size, 900000)
            with patch.dict(os.environ, GITHUB_RUN_ID='43'), self.assertRaises(ValueError):
                report.merge(root, output)
            self.assertEqual(len(db['paired']), 27)
            self.assertEqual(set(db['paired']), set(db['matrix']))
            db['paired']['countChildren']['candidate'].pop()
            with self.assertRaises(ValueError):
                report.validate(db)

    def test_incomplete_wrong_units_non_numeric_and_duplicates(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            fixture(root)
            path = root / 'read4.json'
            cells = report.read(path)
            for bad in [cells[:-1], cells + cells[:1]]:
                report.write(path, bad)
                with self.assertRaises(ValueError):
                    report.validate(dict(server='8.0.46', matrix=report.matrix(root), paired=report.paired(root)))
            for bad in [0, -1, 'host', None, True, float('nan'), float('inf')]:
                with self.assertRaises(ValueError):
                    report.samples([bad], 1)
            cells[0]['primaryMetric']['scoreUnit'] = 'ms/op'
            report.write(path, cells)
            with self.assertRaises(ValueError):
                report.matrix(root)
