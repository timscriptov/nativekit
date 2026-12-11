"""Pure owner-cleanup regression; no native runtime, network or Chrome."""
import threading
import unittest

import harness


class FakeApi:
    def __init__(self):
        self.operations = []
        self.functions = dict(peer_close=self.peer_close, close=self.close,
                              event=lambda *_: -2, request=lambda *_: 0)

    def peer_close(self, *_):
        self.operations.append('peer_close')
        return 1

    def close(self, *_):
        self.operations.append('runtime_close')
        return 2 if self.operations.count('runtime_close') == 1 else 0

    def job(self, handle):
        if handle == 1:
            raise harness.GateError('NativePeerCloseFailed')
        if handle != 2:
            raise AssertionError('unexpected job')

    def buffer(self, data):
        return data


class CleanupTest(unittest.TestCase):
    def test_runtime_close_is_joined_after_peer_close_failure(self):
        session = harness.NativeSession.__new__(harness.NativeSession)
        session.api = FakeApi()
        session.lock = threading.RLock()
        session.stop = threading.Event()
        session.thread = None
        session.runtime, session.peer, session.closed = 17, 23, False
        with self.assertRaisesRegex(harness.GateError, 'NativePeerCloseFailed'):
            session.close()
        self.assertEqual(session.api.operations, ['peer_close', 'runtime_close', 'runtime_close'])
        self.assertTrue(session.closed)
        self.assertEqual(session.runtime, 0)
        session.close()
        self.assertEqual(len(session.api.operations), 3)


if __name__ == '__main__':
    unittest.main()
