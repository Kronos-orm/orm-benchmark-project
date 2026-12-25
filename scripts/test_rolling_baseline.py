import json
from copy import deepcopy
from pathlib import Path
from tempfile import TemporaryDirectory
import unittest

from rolling_baseline import promote, validate_matrix
from test_benchmark_report import fixture, report


class RollingTest(unittest.TestCase):
    def test_upgrade_keeps_the_previous_six_adapter_snapshot(self):
        with TemporaryDirectory() as folder:
            root = Path(folder)
            fixture(root)
            history = root / 'history'
            db = dict(server='8.0.46', matrix=report.matrix(root))
            current = dict(schemaVersion=2, versions={'exposed': '1.6.2'}, unit='us/op',
                           publishedAt='2026-12-24T00:00:00+00:00', candidate='b'*40,
                           databases={engine: deepcopy(db) for engine in report.ENGINES})
            previous = deepcopy(current)
            previous.update(schemaVersion=1, versions={}, candidate='a'*40,
                            publishedAt='2026-12-23T00:00:00+00:00')
            for database in previous['databases'].values():
                for row in database['matrix'].values():
                    del row['Exposed']
            promote(previous, history)
            mixed = deepcopy(current)
            mixed['databases']['mysql'] = previous['databases']['mysql']
            with self.assertRaises(ValueError):
                validate_matrix(mixed)
            self.assertEqual(promote(current, history), 'a'*40)
            self.assertEqual(json.loads((history / 'latest.json').read_text()), current)
            previous['publishedAt'] = '2026-12-25T00:00:00+00:00'
            with self.assertRaisesRegex(ValueError, 'downgrade'):
                promote(previous, history)

    def test_only_complete_newer_matrices_advance(self):
        with TemporaryDirectory() as folder:
            root = Path(folder)
            fixture(root)
            history = root / 'history'
            db = dict(server='8.0.46', matrix=report.matrix(root))
            data = dict(schemaVersion=2, versions={'exposed': '1.6.2'}, unit='us/op', publishedAt='2026-12-23T00:00:00+00:00',
                        candidate='a'*40, databases={engine: db for engine in report.ENGINES})
            promote(data, history)
            before = (history / 'latest.json').read_text()
            data.update(candidate='b'*40, publishedAt='2026-12-24T00:00:00+00:00')
            raw = db['matrix']['grouped'].pop('Kronos')
            with self.assertRaises(ValueError):
                promote(data, history)
            self.assertEqual((history / 'latest.json').read_text(), before)
            db['matrix']['grouped']['Kronos'] = [2*x for x in raw]
            self.assertEqual(promote(data, history), 'a'*40)
            delta = json.loads(next(history.glob('*.comparison.json')).read_text())
            self.assertEqual(delta['percent']['mysql']['grouped'], 100)
            self.assertEqual(delta['method'], 'consecutive-matrix')
            with self.assertRaises(ValueError):
                promote(json.loads(before), history)
