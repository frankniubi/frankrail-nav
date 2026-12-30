#!/usr/bin/env python3
"""Read-only pull of all live MTR 4.0.5 directed rails (including speedLimit1/speedLimit2,
platform/siding flags) AND all live MTR platforms (exact node endpoints position1/position2)
for P1.1 TGE0 real curved rail-track geometry tracing.
Zero remote writes; runs under `nice -n 19 ionice -c 3 python3 -`.
"""
from __future__ import annotations

import json
import os
import subprocess
import time
from pathlib import Path

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[2]
CFG_PATH = ROOT / "server-ops/game-server.json"
OUT_PATH = HERE / "_mtr_directed_rails_platforms.json"

REMOTE_SCRIPT = r'''
import os, glob, struct, json
os.chdir("/home/minecraft/multicraft/servers/server1")

def unpack_mp(buf, pos=0):
    b = buf[pos]; pos += 1
    if b <= 0x7f: return b, pos
    if b >= 0xe0: return b - 256, pos
    if 0x80 <= b <= 0x8f:
        d = {}
        for _ in range(b & 0x0f):
            k, pos = unpack_mp(buf, pos); v, pos = unpack_mp(buf, pos); d[k] = v
        return d, pos
    if 0x90 <= b <= 0x9f:
        a = []
        for _ in range(b & 0x0f):
            v, pos = unpack_mp(buf, pos); a.append(v)
        return a, pos
    if 0xa0 <= b <= 0xbf:
        n = b & 0x1f; return buf[pos:pos+n].decode("utf-8", "replace"), pos + n
    if b == 0xc0: return None, pos
    if b == 0xc2: return False, pos
    if b == 0xc3: return True, pos
    if b == 0xc4: n = buf[pos]; return None, pos + 1 + n
    if b == 0xc5: n = struct.unpack_from(">H", buf, pos)[0]; return None, pos + 2 + n
    if b == 0xc6: n = struct.unpack_from(">I", buf, pos)[0]; return None, pos + 4 + n
    if b == 0xca: return struct.unpack_from(">f", buf, pos)[0], pos + 4
    if b == 0xcb: return struct.unpack_from(">d", buf, pos)[0], pos + 8
    if b == 0xcc: return buf[pos], pos + 1
    if b == 0xcd: return struct.unpack_from(">H", buf, pos)[0], pos + 2
    if b == 0xce: return struct.unpack_from(">I", buf, pos)[0], pos + 4
    if b == 0xcf: return struct.unpack_from(">Q", buf, pos)[0], pos + 8
    if b == 0xd0: return struct.unpack_from(">b", buf, pos)[0], pos + 1
    if b == 0xd1: return struct.unpack_from(">h", buf, pos)[0], pos + 2
    if b == 0xd2: return struct.unpack_from(">i", buf, pos)[0], pos + 4
    if b == 0xd3: return struct.unpack_from(">q", buf, pos)[0], pos + 8
    if b == 0xd9: n = buf[pos]; return buf[pos+1:pos+1+n].decode("utf-8", "replace"), pos + 1 + n
    if b == 0xda: n = struct.unpack_from(">H", buf, pos)[0]; return buf[pos+2:pos+2+n].decode("utf-8", "replace"), pos + 2 + n
    if b == 0xdb: n = struct.unpack_from(">I", buf, pos)[0]; return buf[pos+4:pos+4+n].decode("utf-8", "replace"), pos + 4 + n
    if b == 0xdc:
        n = struct.unpack_from(">H", buf, pos)[0]; a = []; pos += 2
        for _ in range(n): v, pos = unpack_mp(buf, pos); a.append(v)
        return a, pos
    if b == 0xddd or b == 0xdd:
        n = struct.unpack_from(">I", buf, pos)[0]; a = []; pos += 4
        for _ in range(n): v, pos = unpack_mp(buf, pos); a.append(v)
        return a, pos
    if b == 0xde:
        n = struct.unpack_from(">H", buf, pos)[0]; d = {}; pos += 2
        for _ in range(n): k, pos = unpack_mp(buf, pos); v, pos = unpack_mp(buf, pos); d[k] = v
        return d, pos
    if b == 0xdf:
        n = struct.unpack_from(">I", buf, pos)[0]; d = {}; pos += 4
        for _ in range(n): k, pos = unpack_mp(buf, pos); v, pos = unpack_mp(buf, pos); d[k] = v
        return d, pos
    raise ValueError(b)

rails = []
sample_keys = None
for p in sorted(glob.glob("world2/mtr/minecraft/overworld/rails/*/*")):
    try:
        obj, _ = unpack_mp(open(p, "rb").read(), 0)
        items = obj if isinstance(obj, list) else ([obj] if isinstance(obj, dict) else [])
        for r in items:
            if not isinstance(r, dict): continue
            if sample_keys is None: sample_keys = sorted(list(r.keys()))
            n1, n2 = r.get("position1"), r.get("position2")
            if isinstance(n1, dict) and isinstance(n2, dict):
                st_str = str(r.get("styles", "")).lower()
                # Convert unsigned 64-bit msgpack speed limits / IDs cleanly
                sp1 = float(r.get("speedLimit1", 0) or 0)
                sp2 = float(r.get("speedLimit2", 0) or 0)
                rails.append([
                    int(n1.get("x", 0)), int(n1.get("y", 0)), int(n1.get("z", 0)), str(r.get("angle1", "E")),
                    int(n2.get("x", 0)), int(n2.get("y", 0)), int(n2.get("z", 0)), str(r.get("angle2", "E")),
                    str(r.get("shape", "QUADRATIC")),
                    float(r.get("verticalRadius", 0.0) or 0.0),
                    str(r.get("transportMode", "TRAIN")),
                    1 if ("invisible" in st_str or "hidden" in st_str) else 0,
                    sp1,
                    sp2,
                    1 if r.get("isPlatform") else 0,
                    1 if r.get("isSiding") else 0,
                ])
    except Exception:
        pass

platforms = []
plat_keys = None
for p in sorted(glob.glob("world2/mtr/minecraft/overworld/platforms/*/*")):
    try:
        obj, _ = unpack_mp(open(p, "rb").read(), 0)
        items = obj if isinstance(obj, list) else ([obj] if isinstance(obj, dict) else [])
        for pl in items:
            if not isinstance(pl, dict): continue
            if plat_keys is None: plat_keys = sorted(list(pl.keys()))
            pid = int(pl.get("id", 0))
            if pid >= (1 << 63): pid -= (1 << 64)
            n1, n2 = pl.get("position1"), pl.get("position2")
            if isinstance(n1, dict) and isinstance(n2, dict):
                platforms.append({
                    "id": pid,
                    "name": str(pl.get("name", "")),
                    "mode": str(pl.get("transportMode", "TRAIN")),
                    "p1": [int(n1.get("x", 0)), int(n1.get("y", 0)), int(n1.get("z", 0))],
                    "p2": [int(n2.get("x", 0)), int(n2.get("y", 0)), int(n2.get("z", 0))],
                })
    except Exception:
        pass

loadavg = open("/proc/loadavg").read().strip() if os.path.exists("/proc/loadavg") else ""
print("PAYLOAD_START")
print(json.dumps({
    "cpus": os.cpu_count(),
    "loadavg": loadavg,
    "rail_keys": sample_keys,
    "plat_keys": plat_keys,
    "rails_count": len(rails),
    "platforms_count": len(platforms),
    "rails": rails,
    "platforms": platforms,
}))
print("PAYLOAD_END")
'''


def main() -> None:
    cfg = json.loads(CFG_PATH.read_text(encoding="utf-8"))
    t0 = time.time()
    cmd = [
        "plink", "-P", str(cfg["port"]), "-pw", cfg["password"], "-batch",
        "-hostkey", cfg["hostkey_ed25519_sha256"],
        f"{cfg['user']}@{cfg['host']}",
        "nice -n 19 ionice -c 3 python3 -",
    ]
    res = subprocess.run(cmd, input=REMOTE_SCRIPT.encode("utf-8"), capture_output=True, timeout=90, check=True)
    txt = res.stdout.decode("utf-8", "replace")
    j_str = txt.split("PAYLOAD_START\n", 1)[1].split("\nPAYLOAD_END", 1)[0]
    data = json.loads(j_str)
    OUT_PATH.write_text(json.dumps(data), encoding="utf-8")
    print(f"Pulled {data['rails_count']} directed rails & {data['platforms_count']} platforms in {time.time()-t0:.2f}s "
          f"(server cpus={data['cpus']}, loadavg='{data['loadavg']}')")
    print(f"Rail keys: {data['rail_keys']}")
    print(f"Plat keys: {data['plat_keys']}")


if __name__ == "__main__":
    main()
