"""Read-only single authorized Agent observation. No manager heartbeat or identifier output."""
import argparse
import csv
from http.client import HTTPConnection, HTTPException
import ipaddress
import json
import time

FIELDS = "seconds result manager interactive clients generation frames state held remaining_ms format width height target_fps bitrate visual".split()
NETS = tuple(map(ipaddress.ip_network, ["10.0.0.0/8","172.16.0.0/12","192.168.0.0/16","127.0.0.0/8"]))

def address(value):
    ip = ipaddress.IPv4Address(value)
    if not any(ip in n for n in NETS):
        raise ValueError("Use a single internal IPv4 address")
    return str(ip)

def select(doc):
    h, c = doc.get("classroomDisplay"), doc.get("encoderCadence")
    if not isinstance(h, dict):
        raise ValueError("Missing classroom telemetry")
    if not isinstance(c, dict) or c.get("generation") != doc.get("streamGeneration"):
        c = {}
    def num(x):
        return x if type(x) is int and 0 <= x <= 2**63-1 else None
    def flag(x):
        return x if type(x) is bool else None
    def enum(x, allowed):
        return x if x in allowed.split() else "unknown"
    return [flag(doc.get("managerConnected")), flag(doc.get("interactive")),
            num(doc.get("rtspClientCount")),num(doc.get("streamGeneration")),num(doc.get("encodedFrameCount")),
            enum(h.get("state"),"waiting disabled inactive requested expired interrupted grace screen_off teardown capture_stop capture_destroy agent_destroy unavailable unsupported release_failed"),
            flag(h.get("held")),num(h.get("remainingMs")),
            enum(c.get("classroom"),"lesson original unsupported setup_fallback"),
            *[num(c.get(k)) for k in ("width","height","targetFps","bitrate")],"UNVERIFIED"]

def fetch(host):
    conn = HTTPConnection(address(host),18080,timeout=2)
    try:
        conn.request("GET","/status",headers={"Connection":"close"})
        response = conn.getresponse()
        data = response.read(262145)
        if response.status != 200 or len(data)>262144:
            raise ValueError("status unavailable")
        doc = json.loads(data)
        if not isinstance(doc, dict):
            raise ValueError("invalid document")
        return select(doc)
    finally:
        conn.close()

def run():
    a=argparse.ArgumentParser()
    a.add_argument("ipv4",type=address)
    a.add_argument("output")
    a.add_argument("--seconds",type=int,default=240)
    args=a.parse_args()
    if not 1<=args.seconds<=7200:
        a.error("duration must be 1..7200")
    with open(args.output,"x",encoding="utf-8-sig",newline="") as f:
        writer=csv.writer(f)
        writer.writerow(FIELDS)
        start=time.monotonic()
        count=0
        while time.monotonic()-start<args.seconds:
            try:
                row=["SAMPLE",*fetch(args.ipv4)]
                count+=1
            except (OSError,ValueError,HTTPException,RecursionError):
                row=["UNAVAILABLE",*([""]*(len(FIELDS)-3)),"UNVERIFIED"]
            writer.writerow([round(time.monotonic()-start,2),*row])
            f.flush()
            time.sleep(max(0,min(3,args.seconds-(time.monotonic()-start))))
        print("samples",count,"visual UNVERIFIED")
        if not count:
            raise SystemExit(2)

if __name__ == "__main__":
    run()
