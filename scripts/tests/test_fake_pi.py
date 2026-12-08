"""Fixture contract regression only; not evidence of model inference."""
import json
import pathlib
import select
import subprocess
import tempfile
import time
import unittest


class FakePiHistoryTests(unittest.TestCase):
    def test_native_tree_stats_and_anchored_suffix(self):
        fixture = pathlib.Path(__file__).resolve().parents[2] / 'server/tests/fixtures/fake-pi.py'
        with tempfile.TemporaryDirectory() as directory:
            path = pathlib.Path(directory) / 'session.jsonl'
            child = subprocess.Popen(['python3', str(fixture), '--session', str(path)],
                                     stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
            buffer = bytearray()

            def send(kind, identifier, **fields):
                record = dict(fields, type=kind, id=identifier)
                child.stdin.write((json.dumps(record) + '\n').encode())
                child.stdin.flush()

            def until(predicate):
                deadline = time.monotonic() + 5
                while time.monotonic() < deadline:
                    if b'\n' in buffer:
                        line, _, rest = buffer.partition(b'\n')
                        buffer[:] = rest
                        record = json.loads(line.decode())
                        if predicate(record):
                            return record
                        continue
                    ready, _, _ = select.select([child.stdout], [], [], max(0, deadline - time.monotonic()))
                    self.assertTrue(ready, 'fixture response timed out')
                    import os
                    data = os.read(child.stdout.fileno(), 8192)
                    self.assertTrue(data, 'fixture exited before response')
                    buffer.extend(data)
                self.fail('fixture response timed out')

            try:
                send('get_session_stats', 'empty')
                empty = until(lambda r: r.get('id') == 'empty')['data']
                self.assertEqual(empty['totalMessages'], 0)
                self.assertEqual(empty['sessionFile'], str(path))
                send('prompt', 'work', message='fixture task')
                until(lambda r: r.get('type') == 'agent_settled')
                saved = [json.loads(line) for line in path.read_text().splitlines()]
                self.assertEqual(saved[0]['id'], empty['sessionId'])
                self.assertEqual(saved[1]['type'], 'message')
                self.assertIsNone(saved[1]['parentId'])
                send('get_entries', 'leaf', since=saved[1]['id'])
                leaf = until(lambda r: r.get('id') == 'leaf')['data']
                self.assertEqual(leaf, {'entries': [], 'leafId': saved[1]['id']})
                send('get_session_stats', 'count')
                self.assertEqual(until(lambda r: r.get('id') == 'count')['data']['totalMessages'], 1)
            finally:
                child.terminate()
                child.communicate(timeout=5)
