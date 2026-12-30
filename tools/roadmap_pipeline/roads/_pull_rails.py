#!/usr/bin/env python3
"""Read-only pull of all 14,704 live MTR 4.0.5 rail segments with angles & shape for exact 3D RailMath envelope subtraction."""
import json
import os
import subprocess
import sys
import time

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.abspath(os.path.join(HERE, "..", "..", ".."))
CFG_PATH = os.path.join(ROOT, "server-ops", "game-server.json")
OUT_RAILS = os.path.join(HERE, "_rails_ref.json")

REMOTE_RAILS = r'''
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
    if b == 0xdd:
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
for p in sorted(glob.glob("world2/mtr/minecraft/overworld/rails/*/*")):
    try:
        obj, _ = unpack_mp(open(p, "rb").read(), 0)
        items = obj if isinstance(obj, list) else ([obj] if isinstance(obj, dict) else [])
        for r in items:
            if not isinstance(r, dict):
                continue
            n1, n2 = r.get("position1"), r.get("position2")
            if isinstance(n1, dict) and isinstance(n2, dict):
                st_str = str(r.get("styles", "")).lower()
                rails.append([
                    int(n1.get("x", 0)), int(n1.get("y", 0)), int(n1.get("z", 0)), str(r.get("angle1", "E")),
                    int(n2.get("x", 0)), int(n2.get("y", 0)), int(n2.get("z", 0)), str(r.get("angle2", "E")),
                    str(r.get("shape", "QUADRATIC")),
                    float(r.get("verticalRadius", 0.0) or 0.0),
                    str(r.get("transportMode", "TRAIN")),
                    1 if ("invisible" in st_str or "hidden" in st_str) else 0,
                ])
    except Exception:
        pass

print("RAILS_JSON_START")
print(json.dumps(rails))
print("RAILS_JSON_END")
'''

if __name__ == "__main__":
    with open(CFG_PATH, encoding="utf-8") as f:
        cfg = json.load(f)
    t0 = time.time()
    cmd = [
        "plink", "-P", str(cfg["port"]), "-pw", cfg["password"], "-batch",
        "-hostkey", cfg["hostkey_ed25519_sha256"], f"{cfg['user']}@{cfg['host']}",
        "nice -n 19 python3 -",
    ]
    res = subprocess.run(cmd, input=REMOTE_RAILS.encode("utf-8"), capture_output=True, timeout=90, check=True)
    out = res.stdout.decode("utf-8", "replace")
    jtxt = out.split("RAILS_JSON_START\n", 1)[1].split("\nRAILS_JSON_END", 1)[0]
    rlist = json.loads(jtxt)
    with open(OUT_RAILS, "w", encoding="utf-8") as f:
        json.dump(rlist, f)
    print(f"Saved {len(rlist)} full MTR rail splines in {time.time()-t0:.2f}s -> {OUT_RAILS}")
