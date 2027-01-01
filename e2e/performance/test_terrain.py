"""离线模板只接受明确验收并已写入完整扇区的区块。"""
import tempfile
import unittest
from pathlib import Path

import terrain


class TerrainTests(unittest.TestCase):
    def test_negative_chunk_and_dimension(self):
        self.assertEqual(Path('world_nether/DIM-1/region/r.-1.-2.mca'), terrain.region_file('world_nether', -1, -33))
        header = bytes(4092) + bytes([0, 0, 2, 1])
        terrain.check_chunk(header, 12288, -1, -33)
        for size, data in [(12000, header), (12288, bytes(4096)), (12288, header[:4095])]:
            with self.assertRaises(ValueError):
                terrain.check_chunk(data, size, -1, -33)

    def test_deduplicate_overlap_and_reject_missing_dimension(self):
        result = {"status": "PASS", "assertions.failed": "0",
                  "area.0": "world,2,0,12", "area.1": "world,0,0,12",
                  "area.2": "world_nether,0,0,12", "area.3": "world_the_end,0,0,12",
                  "chunks": "2500"}
        points = terrain.expected_chunks(result, "folia")
        self.assertEqual(25 * 27 + 2 * 625, len(points))
        self.assertIn(("world", -12, -12), points)
        for key, value in [("status", "FAIL"), ("area.2", "world,0,0,12"),
                           ("area.1", "../outside,0,0,12"), ("chunks", "2501")]:
            with self.assertRaises(ValueError):
                terrain.expected_chunks(dict(result, **{key: value}), "folia")

    def test_running_backend_cannot_be_exported(self):
        with tempfile.TemporaryDirectory() as tmp:
            directory = Path(tmp) / 'build/mc-testkit/run-terrain-paper'
            directory.mkdir(parents=True)
            (directory / "terrain-paper.pid").write_text("1")
            with self.assertRaises(ValueError):
                terrain.export("paper", Path(tmp))
            self.assertFalse((Path(tmp) / ".tmp/performance/maps").exists())
