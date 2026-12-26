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
import base_matrix
import extended
import supplement


def cell(method, params, threads, iterations, write=False, paired=False):
    """Include a private JVM field that must never be copied to the public report."""
    return dict(benchmark=method, params={k: str(v) for k, v in params.items()}, threads=threads, forks=1,
                mode='ss' if write else 'avgt', measurementIterations=iterations, jvmArgs=['private-jvm-flag'],
                warmupIterations=(30 if paired else 5) if write else report.READ_WARMUPS,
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
    def test_mixed_read_warmups_are_rejected(self):
        """An old two-iteration shard cannot enter a warmed comparison."""
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            fixture(root)
            self.assertEqual(report.READ_WARMUPS, 8)
            path = root / "supplement.json"
            cells = report.read(path)
            cells[0]["warmupIterations"] = 2
            report.write(path, cells)
            with self.assertRaisesRegex(ValueError, "JMH configuration mismatch"):
                report.matrix(root)

    def test_all_dual_suites_require_the_seventh_adapter(self):
        self.assertEqual(report.ADAPTERS, ('Jdbc', 'Kronos', 'Jpa', 'Jimmer', 'Ktorm', 'Mybatis', 'Exposed'))
        self.assertEqual(extended.orms, report.ADAPTERS)
        self.assertEqual(supplement.orms, report.ADAPTERS)
        self.assertEqual(supplement.OPS, report.EXTRA)
        self.assertEqual(extended.OPERATIONS['read'], ('page', 'seek', 'join', 'load'))
        self.assertEqual(extended.OPERATIONS['write'], ('batch', 'update', 'delete'))
        # A successful legacy pilot does not prove that Exposed passed SQL and resource checks.
        with patch.object(base_matrix, 'invoke', return_value=True), patch.object(
                base_matrix.ci, 'read_json', return_value=dict(status='PASS', adapters=list(report.V1_ADAPTERS))):
            with self.assertRaisesRegex(ValueError, 'base validation'):
                base_matrix.validate('fixture')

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
            document = report.read(output)
            self.assertEqual(document['schemaVersion'], 2)
            self.assertTrue(document['versions']['exposed'])
            self.assertTrue(document['versions']['mybatisDynamicSql'])
            self.assertEqual(report.report_adapters(document), (*report.V1_ADAPTERS, 'Exposed'))
            rows = [row for engine in document['databases'].values() for row in engine['matrix'].values()]
            self.assertEqual(len(rows), 54)
            self.assertEqual(sum(len(row) for row in rows), 378)
            self.assertEqual(sum(len(raw) for row in rows for raw in row.values()), 1484)
            for row in rows:
                self.assertEqual(set(row), set(report.ADAPTERS))
            self.assertLess(output.stat().st_size, 900000)
            with patch.dict(os.environ, GITHUB_RUN_ID='43'), self.assertRaises(ValueError):
                report.merge(root, output)
            self.assertEqual(len(db['paired']), 27)
            self.assertEqual(set(db['paired']), set(db['matrix']))
            db['paired']['countChildren']['candidate'].pop()
            with self.assertRaises(ValueError):
                report.validate(db)

    def test_new_shards_must_have_exposed_in_each_kind_of_workload(self):
        with tempfile.TemporaryDirectory() as directory:
            root = Path(directory)
            fixture(root)
            db = dict(server='17.12', matrix=report.matrix(root), paired=report.paired(root))
            for name in ('entity1', 'insert100', 'join4', 'batch1', 'grouped'):
                with self.subTest(name=name):
                    row = db['matrix'][name]
                    row['Other'] = row.pop('Exposed')
                    with self.assertRaisesRegex(ValueError, name):
                        report.validate(db)
                    row['Exposed'] = row.pop('Other')

    def test_schema_requires_exposed_version_only_for_v2(self):
        for version, versions in [(1, {'exposed': '1.6.2'}), (2, {}), (2, {'exposed': ' '}),
                                  (2, {'exposed': 1}), (True, {}), (3, {})]:
            with self.subTest(version=version, versions=versions), self.assertRaises(ValueError):
                report.report_adapters(dict(schemaVersion=version, versions=versions))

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
