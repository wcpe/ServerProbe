"""从已经停止的 mc-testkit 地图准备场景导出可复用的测试模板。"""
import argparse
import gzip
import json
import os
import shutil
import tempfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
PLATFORMS = {"paper": "1.20.1", "folia": "1.21.4"}
DIMENSIONS = {"world": "", "world_nether": "DIM-1", "world_the_end": "DIM1"}


def region_file(world, x, z):
    return Path(world, DIMENSIONS[world], "region", f"r.{x // 32}.{z // 32}.mca")


def check_chunk(header, size, x, z):
    """Anvil 位置表每项记录 3 字节起始扇区和 1 字节扇区数。负坐标也从零开始索引。"""
    index = 4 * (x % 32 + z % 32 * 32)
    record = header[index:index + 4]
    offset = int.from_bytes(record[:3], "big")
    if len(record) != 4 or offset < 2 or not record[3] or (offset + record[3]) * 4096 > size:
        raise ValueError(f"地图未完整保存，检查区块 ({x}, {z})")


def expected_chunks(result, platform):
    if result.get("status") != "PASS" or result.get("assertions.failed") != "0":
        raise ValueError("地图准备场景没有通过断言")
    expected = {"world"} if platform == "paper" else set(DIMENSIONS)
    radius = 28 if platform == "paper" else 12
    points = set()
    attempts = 0
    for key, value in result.items():
        if not key.startswith("area."):
            continue
        world, sx, sz, sr = value.split(",")
        if world not in expected or int(sr) != radius:
            raise ValueError("平台、世界或半径与准备场景不匹配")
        for z in range(int(sz) - radius, int(sz) + radius + 1):
            for x in range(int(sx) - radius, int(sx) + radius + 1):
                points.add((world, x, z))
                attempts += 1
    if {w for w, _, _ in points} != expected or attempts != int(result["chunks"]):
        raise ValueError("世界清单或区块请求数缺失")
    return points


def validate(folder, points):
    headers = {}
    for world, x, z in points:
        path = folder / region_file(world, x, z)
        if path not in headers:
            with path.open("rb") as stream:
                headers[path] = (stream.read(4096), path.stat().st_size)
        check_chunk(*headers[path], x, z)


def export(platform, root=ROOT):
    name = f"terrain-{platform}"
    runtime = root / "build/mc-testkit"
    source = runtime / f"run-{name}"
    result = runtime / "results" / f"{name}.properties"
    if not source.is_dir() or source.is_symlink() or any(source.glob("*.pid")):
        raise ValueError("等待 mc-testkit 关闭并保存地图后再导出")
    props = dict(line.split("=", 1) for line in result.read_text().splitlines()
                 if "=" in line and not line.startswith("#"))
    points = expected_chunks(props, platform)
    parent = root / ".tmp/performance/maps"
    parent.mkdir(parents=True, exist_ok=True)
    target = parent / f"{platform}-{PLATFORMS[platform]}"
    if target.exists():
        raise FileExistsError(f"请先归档或移开原模板 {target.name}")
    with tempfile.TemporaryDirectory(dir=parent) as tmp:
        stage = Path(tmp) / "snapshot"
        data_root = stage / "terrain"
        for world in sorted({w for w, _, _ in points}):
            base = source / world
            info = base / "level.dat"
            if info.is_symlink() or base.is_symlink():
                raise ValueError("拒绝链接到其他地图的世界目录")
            with gzip.open(info, "rb") as stream:
                data = stream.read()
            if not data.startswith(b"\x0a") or b"\x01\x00\x0binitialized\x01" not in data:
                raise ValueError(f"世界尚未初始化完成 {world}")
            (data_root / world).mkdir(parents=True)
            shutil.copyfile(info, data_root / world / "level.dat")
            for category in ("region", "entities", "poi"):
                folder = Path(world, DIMENSIONS[world], category)
                for file in (source / folder).glob("r.*.mca"):
                    if file.is_symlink() or not file.resolve().is_relative_to(base.resolve()):
                        raise ValueError("拒绝模板外的区块数据")
                    (data_root / folder).mkdir(parents=True, exist_ok=True)
                    shutil.copyfile(file, data_root / folder / file.name)
        validate(data_root, points)
        # 只复制仓库内明确列出的测试配置，运行时的账号、玩家档案和插件文件不进入模板。
        template = root / "e2e/templates" / name
        shutil.copyfile(template / "server.properties", stage / "server.properties")
        if platform == "folia":
            shutil.copytree(template.parent / "terrain-replay-folia" / "config", stage / "config")
        else:
            shutil.copyfile(template / "bukkit.yml", stage / "bukkit.yml")
        summary = {"platform": platform, "version": PLATFORMS[platform], "chunks": len(points),
                   "areas": [v for k, v in props.items() if k.startswith("area.")]}
        (stage / "terrain.json").write_text(json.dumps(summary, indent=2) + "\n")
        os.rename(stage, target)
    return target, summary


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("platform", choices=PLATFORMS)
    directory, details = export(parser.parse_args().platform)
    print(f"{directory.name} 已校验 {details['chunks']} 个区块")
