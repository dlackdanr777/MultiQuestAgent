import json
import tempfile
import unittest
from pathlib import Path
from compare import compare


def write(path, run, loss, change=None):
    with path.open("w", encoding="utf8") as f:
        for t in range(0, 6001, 10):
            devices = [dict(deviceId=k*16, serial="DEMO"+k, battery=88-t*loss//6000,
                            state="RUNNING", interactive=True, idle=False, stopped=False,
                            supply="drain", gen=3, frames=1+t*10, age=120, clients=1,
                            uptime=t*1000+50000, batteryTick=t*1000+49990) for k in "AB"]
            if t == 3000 and change:
                devices[0].update(change)
            if run == "B":
                devices.reverse()
            print(json.dumps(dict(Format="MQ-Field-1", Run=run, Interval=10, Seconds=t,
                                  Devices=devices)), file=f)


class Comparison(unittest.TestCase):
    def test_pairs(self):
        with tempfile.TemporaryDirectory() as folder:
            a, b = Path(folder)/"a", Path(folder)/"b"
            write(a, "A", 50)
            for loss, delta in [(45, 3), (50, 0), (55, -3)]:
                write(b, "B", loss)
                report = compare(a, b)
                self.assertEqual([p["reductionPpH"] for p in report["pairs"]], [delta, delta])
                self.assertNotIn("DEMO", json.dumps(report))
            with self.assertRaises(ValueError):
                compare(a, a)
            for k, v in dict(deviceId="B"*16, serial="OTHER", stopped=True, frames=1, age=4500,
                             gen=4, supply="charge", clients=0, idle=True, batteryTick=0).items():
                with self.subTest(k=k), self.assertRaises(ValueError):
                    write(b, "B", 45, {k: v})
                    compare(a, b)


if __name__ == "__main__":
    unittest.main()
