"""Isolated disposable-fixture regressions for CUR13-DEF-001 (no shared product runtime)."""

from __future__ import annotations

import json
import os
import tempfile
import unittest
from multiprocessing import Process, Queue
from pathlib import Path

from platform_dev_runner_lock import (
    CustodyError,
    RuntimeBusy,
    acquire,
    broken_claim_held_without_flock,
    broken_gate_on_json_free,
    broken_publish_free_without_release,
    flock_held_by_others,
    status,
)


def _temp_lock() -> Path:
    d = tempfile.mkdtemp(prefix="aud015-lock-")
    p = Path(d) / "disposable.lock"
    p.write_text("{}\n")
    return p


def _hold_in_child(path: str, q: Queue, release_q: Queue) -> None:
    lease = acquire(path, {"owner": "child", "dispatch": "AUD-CUR-015-FIXTURE"})
    q.put({"pid": os.getpid(), "inode": lease.inode, "status": "HELD"})
    release_q.get()  # wait for parent
    lease.release({"note": "child release"})
    q.put({"pid": os.getpid(), "released": True})


class CorrectLifecycleTests(unittest.TestCase):
    def test_01_acquire_requires_flock_before_held_metadata(self):
        path = _temp_lock()
        inode = path.stat().st_ino
        lease = acquire(path, {"owner": "t1", "dispatch": "AUD-CUR-015"})
        try:
            meta = json.loads(path.read_text())
            self.assertEqual(meta["status"], "HELD")
            self.assertEqual(meta["event"], "RUNTIME_ACQUIRED")
            self.assertEqual(meta["inode"], inode)
            self.assertEqual(path.stat().st_ino, inode)
            st = status(path)
            self.assertFalse(st["kernel_free"])
            self.assertEqual(st["custody"], "BUSY")
            self.assertFalse(st["available_for_acquire"])
        finally:
            lease.release({"dispatch": "AUD-CUR-015"})
        self.assertEqual(path.stat().st_ino, inode)
        st = status(path)
        self.assertTrue(st["kernel_free"])
        self.assertTrue(st["available_for_acquire"])
        self.assertEqual(json.loads(path.read_text())["status"], "FREE")

    def test_02_competing_ownership_rejected(self):
        path = _temp_lock()
        lease = acquire(path, {"owner": "primary"})
        try:
            with self.assertRaises(RuntimeBusy):
                acquire(path, {"owner": "competitor"})
        finally:
            lease.release()

    def test_03_same_inode_preserved(self):
        path = _temp_lock()
        inode = path.stat().st_ino
        lease = acquire(path, {"owner": "inode"})
        self.assertEqual(lease.inode, inode)
        lease.release()
        self.assertEqual(path.stat().st_ino, inode)

    def test_04_cancellation_recovery_child_process(self):
        path = _temp_lock()
        inode = path.stat().st_ino
        q: Queue = Queue()
        release_q: Queue = Queue()
        child = Process(target=_hold_in_child, args=(str(path), q, release_q))
        child.start()
        held = q.get(timeout=5)
        self.assertEqual(held["status"], "HELD")
        with self.assertRaises(RuntimeBusy):
            acquire(path, {"owner": "parent-competitor"})
        # Simulate cancellation: terminate child without cooperative release
        child.terminate()
        child.join(timeout=5)
        self.assertFalse(child.is_alive())
        # Process death releases flock (Platform_13 §22.5)
        self.assertFalse(flock_held_by_others(path))
        self.assertEqual(path.stat().st_ino, inode)
        # Parent can acquire after orphan death
        lease = acquire(path, {"owner": "parent-recovery"})
        lease.release()
        self.assertEqual(path.stat().st_ino, inode)

    def test_05_foreign_resource_not_required_for_release(self):
        """Release only unlocks ownership; no docker/foreign mutation APIs exist."""
        path = _temp_lock()
        lease = acquire(path, {"owner": "foreign-check"})
        rec = lease.release({"foreign_resources_touched": False})
        self.assertFalse(rec.get("foreign_resources_touched"))


class BrokenWrapperFailingFirstTests(unittest.TestCase):
    """Prove anti-patterns are detectable (failing-first evidence for CUR-006/008/010)."""

    def test_f1_contradictory_free_metadata_rejected_by_status(self):
        path = _temp_lock()
        lease = acquire(path, {"owner": "cur006"})
        broken_publish_free_without_release(path, lease)
        st = status(path)
        # Metadata says FREE but kernel busy → must not be available
        self.assertEqual(json.loads(path.read_text())["status"], "FREE")
        self.assertFalse(st["kernel_free"])
        self.assertEqual(st["custody"], "BUSY")
        self.assertFalse(st["available_for_acquire"])
        # Correct status() rejects JSON-only gate
        self.assertTrue(broken_gate_on_json_free(path))  # broken gate would allow
        self.assertFalse(st["available_for_acquire"])  # correct gate denies
        # Cleanup: actually release
        lease.release()
        self.assertTrue(status(path)["available_for_acquire"])

    def test_f2_claim_held_without_flock_does_not_block_real_acquire(self):
        path = _temp_lock()
        broken_claim_held_without_flock(path, {"owner": "cur010"})
        self.assertEqual(json.loads(path.read_text())["status"], "HELD")
        self.assertTrue(status(path)["kernel_free"])
        # Real acquire still succeeds because no flock — metadata alone is not custody
        lease = acquire(path, {"owner": "real"})
        self.assertFalse(status(path)["kernel_free"])
        lease.release()

    def test_f3_incomplete_cleanup_blocks_competitor_until_real_release(self):
        path = _temp_lock()
        lease = acquire(path, {"owner": "incomplete"})
        broken_publish_free_without_release(path, lease)
        with self.assertRaises(RuntimeBusy):
            acquire(path, {"owner": "next-lane"})
        lease.release()
        lease2 = acquire(path, {"owner": "next-lane"})
        lease2.release()

    def test_f4_premature_release_metadata_cannot_satisfy_status_available(self):
        path = _temp_lock()
        lease = acquire(path, {"owner": "premature"})
        broken_publish_free_without_release(path, lease)
        self.assertFalse(status(path)["available_for_acquire"])
        lease.release()


if __name__ == "__main__":
    unittest.main(verbosity=2)
