"""Linux 本机验收入口。构建和压测共用互斥锁，只限制自身及其子进程。"""

import argparse
import fcntl
import os
import subprocess
import sys
import time
from pathlib import Path

LOCK = Path(__file__).resolve().parents[2] / ".tmp" / "performance.lock"


def cpu_sample():
    # guest 与 guest_nice 已包含在 user、nice 中。等待 I/O 的 CPU 可继续调度。
    with open("/proc/stat", encoding="ascii") as file:
        values = [int(n) for n in file.readline().split()[1:9]]
    return sum(values), values[3] + values[4]


def load_fraction(before, after):
    elapsed = after[0] - before[0]
    idle = after[1] - before[1]
    if elapsed <= 0 or not 0 <= idle <= elapsed:
        return 1.0
    return 1 - idle / elapsed


def physical_cores(allowed):
    """每个物理核仅选一个允许使用的逻辑 CPU，无法读取拓扑时按逻辑核降级。"""
    groups = {}
    for cpu in sorted(allowed):
        path = Path(f"/sys/devices/system/cpu/cpu{cpu}/topology/thread_siblings_list")
        try:
            key = path.read_text().strip()
        except OSError:
            key = str(cpu)
        groups.setdefault(key, set()).add(cpu)
    return list(groups.values())


def build_cpus(groups):
    # 默认最多占用两核，至少给其他工作留一半物理核。单核环境用低优先级串行。
    count = max(1, min(2, len(groups) // 2))
    return {min(group) for group in groups[-count:]}


def wait_quiet(limit, deadline, consecutive=5, sample=cpu_sample, sleep=time.sleep):
    """连续一秒窗口都满足门槛才放行，避免单次短暂空闲导致误启动。"""
    before = sample()
    passed = 0
    rounds = 0
    while passed < consecutive:
        if time.monotonic() >= deadline:
            raise TimeoutError("整机负载持续高于验收门槛，本次未启动压测")
        sleep(1)
        current = sample()
        load = load_fraction(before, current)
        passed = passed + 1 if load <= limit else 0
        before = current
        rounds += 1
        if rounds == 1 or rounds % 30 == 0 or passed == consecutive:
            print(f"整机 CPU {load:.1%}，阈值 {limit:.0%}，连续达标 {passed}/{consecutive}", flush=True)


def acquire(lock, deadline):
    """等待另一个受管阶段结束，超时不抢占对方。"""
    while True:
        try:
            fcntl.flock(lock, fcntl.LOCK_EX | fcntl.LOCK_NB)
            return
        except BlockingIOError:
            if time.monotonic() >= deadline:
                raise TimeoutError("另一项构建或验收仍在运行")
            time.sleep(1)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--max-busy", type=int, default=70, choices=range(1, 101), metavar="百分比")
    parser.add_argument("--wait", type=int, default=900, help="等待锁和 CPU 空闲的总秒数")
    parser.add_argument("mode", choices=("build", "load"))
    parser.add_argument("command", nargs=argparse.REMAINDER)
    args = parser.parse_args()
    if not args.command or args.wait <= 0:
        parser.error("请提供要执行的命令和正数等待时间")
    deadline = time.monotonic() + args.wait
    LOCK.parent.mkdir(parents=True, exist_ok=True)
    with LOCK.open("a") as lock:
        acquire(lock, deadline)
        if args.mode == "build":
            cpus = build_cpus(physical_cores(os.sched_getaffinity(0)))
            os.sched_setaffinity(0, cpus)
            os.nice(10)
            os.environ["GOMAXPROCS"] = str(len(cpus))
            print(f"构建限制到 {len(cpus)} 个逻辑 CPU，降低本次进程优先级", flush=True)
        else:
            wait_quiet(args.max_busy / 100, deadline)
        # 用新进程等待，锁不传给 Gradle 守护进程。进程异常退出时由内核释放。
        return subprocess.run(args.command, check=False).returncode


if __name__ == "__main__":
    try:
        sys.exit(main())
    except TimeoutError as error:
        print(error, file=sys.stderr)
        sys.exit(75)
