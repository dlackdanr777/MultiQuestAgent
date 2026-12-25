"""Read-only paired comparison of internal MQ-06R collect.py logs. No network."""
import argparse
import json
import math
import re
import sys
from pathlib import Path


def require(ok, reason):
    if not ok:
        raise ValueError(reason)


def number(x):
    return type(x) in (int, float) and math.isfinite(x) and x >= 0


def read(path):
    require(0 < path.stat().st_size <= 32 * 1024 * 1024, "file size")
    run = None
    last = None
    devices = {}
    with path.open(encoding="utf-8-sig") as src:
        for line in src:
            row = json.loads(line)
            require(row["Format"] == "MQ-Field-1" and row["Interval"] == 10, "format")
            if run is None:
                run = row["Run"]
            require(isinstance(run, str) and run and row["Run"] == run, "mixed run")
            t = row["Seconds"]
            require(number(t) and (t <= 2 if last is None else 8 <= t-last <= 12), "sampling gap")
            seen = set()
            for d in row["Devices"]:
                key = d["deviceId"].upper()
                require(re.fullmatch("[0-9A-F]{16}", key) and key not in seen
                        and key not in ("0"*16, "B2097CDCF576C50C"), "identity")
                seen.add(key)
                require(not d.get("error") and d["state"] == "RUNNING" and d["stopped"] is False
                        and d["interactive"] is True and d["idle"] is False
                        and d["supply"] == "drain", "power, stop or stream")
                require(all(type(d[k]) is int and d[k] >= 0 for k in
                            ("gen", "batteryTick", "uptime", "clients", "frames", "age", "battery"))
                        and d["clients"] > 0 and d["age"] <= 3000 and d["battery"] <= 100
                        and d["frames"] > 0, "missing or stale sample")
                if last is None:
                    devices[key] = dict(first=d, prev=d, serial=None, tickAt=t)
                s = devices[key]
                prev = s["prev"]
                if d.get("serial"):
                    require(isinstance(d["serial"], str) and s["serial"] in (None, d["serial"]), "serial changed")
                    s["serial"] = d["serial"]
                if last is not None:
                    require(d["gen"] == prev["gen"] and d["clients"] == prev["clients"]
                            and d["frames"] > prev["frames"] and d["uptime"] > prev["uptime"],
                            "restart, client change or stalled frames")
                    require(d["batteryTick"] >= prev["batteryTick"], "battery clock")
                    if d["batteryTick"] > prev["batteryTick"]:
                        s["tickAt"] = t
                    require(t-s["tickAt"] <= 30, "battery stale")
                else:
                    s["start"] = t
                s["prev"] = d
            require(seen and seen == set(devices), "device set")
            last = t
    require(devices and last >= 5998, "need 100 minutes")
    return run, last, devices


def compare(a, b):
    ra, ta, da = read(a)
    rb, tb, db = read(b)
    require(ra != rb and set(da) == set(db) and abs(ta-tb) <= 3, "unpaired runs")
    result = []
    for index, key in enumerate(sorted(da), 1):
        x, y = da[key], db[key]
        require(not x["serial"] or not y["serial"] or x["serial"] == y["serial"], "serial mismatch")
        require(x["first"]["clients"] == y["first"]["clients"]
                and abs(x["first"]["battery"]-y["first"]["battery"]) <= 3, "initial conditions")
        def rates(s, end):
            dt = end-s["start"]
            return ((s["first"]["battery"]-s["prev"]["battery"])*3600/dt,
                    (s["prev"]["frames"]-s["first"]["frames"])/dt)
        old, f0 = rates(x, ta)
        new, f1 = rates(y, tb)
        require(min(old, new) > 0 and abs(f1-f0) <= 0.05*f0, "drain or fps mismatch")
        result.append(dict(pair=index, beforePpH=round(old, 3), afterPpH=round(new, 3),
                           reductionPpH=round(old-new, 3), beforeFps=round(f0, 3), afterFps=round(f1, 3)))
    return dict(status="OBSERVATION_ONLY", pairs=result)


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("before", type=Path)
    parser.add_argument("after", type=Path)
    args = parser.parse_args()
    try:
        print(json.dumps(compare(args.before, args.after), indent=2))
    except (OSError, ValueError, KeyError, TypeError, AttributeError, OverflowError, RecursionError) as error:
        reason = str(error) if type(error) is ValueError else "unreadable or invalid input"
        print("INCONCLUSIVE - " + reason, file=sys.stderr)
        sys.exit(2)
