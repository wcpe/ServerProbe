"""不改变测试进程的调度参数。"""
import tempfile
import time
import unittest
from pathlib import Path

import cpu_guard as guard


class SchedulingTests(unittest.TestCase):
    def test_one_thread_per_physical_core(self):
        groups = [{1, 2}, {3, 4}, {7, 9}, {12, 15}]
        self.assertEqual({7, 12}, guard.build_cpus(groups))
        self.assertEqual({1}, guard.build_cpus(groups[:1]))
        self.assertEqual({3}, guard.build_cpus(groups[:2]))

    def test_busy_sample_resets_window(self):
        counter = iter([(0, 0), (10, 6), (20, 6), (30, 13), (40, 20)])
        guard.wait_quiet(.70, time.monotonic()+10, 2, lambda: next(counter), lambda _: None)
        self.assertIsNone(next(counter, None))

    def test_invalid_or_backward_counters_never_look_idle(self):
        self.assertEqual(1., guard.load_fraction((1, 0), (1, 0)))
        self.assertEqual(1., guard.load_fraction((10, 7), (11, 5)))

    def test_no_overlapping_build_or_load(self):
        with tempfile.TemporaryDirectory() as root:
            path = Path(root)/"guard.lock"
            with path.open("a") as waiting:
                with path.open("a") as owner:
                    guard.acquire(owner, time.monotonic()+2)
                    with self.assertRaises(TimeoutError):
                        guard.acquire(waiting, time.monotonic()-1)
                guard.acquire(waiting, time.monotonic()+1)


if __name__ == "__main__":
    unittest.main()
