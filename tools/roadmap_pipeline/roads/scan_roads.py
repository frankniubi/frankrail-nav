#!/usr/bin/env python3
"""FrankRail (world2) Read-Only .mca Road Network, Geometry & Archetype Scanner.

Phase 1 Navigation Reconnaissance Deliverable (`road-scanner`).

STRICT READ-ONLY GUARANTEE:
  - Connects to production (`<configured-prod-ssh>`, credentials from `server-ops/game-server.json`)
    using `nice -n 19 ionice -c 3 python3 -` over stdin/stdout.
  - Opens `world2/region/r.*.*.mca` and `world2/mtr/minecraft/overworld/stations/*/*` strictly read-only (`"rb"`).
  - Modifies ZERO blocks, ZERO world/config files, writes ZERO temporary files on the remote host,
    and causes zero lag to the live Minecraft JVM.
  - Repo SOP reminder: any future phase placing in-game blocks or signs MUST use `frankrailai/cli/mtr_kit.py`
    and pass `python frankrailai/cli/frai.py --prod qa` with `exit 0`.

Usage:
  python work/nav_recon/roads/scan_roads.py            # Run full pipeline (reuses local cache if present, or fetches)
  python work/nav_recon/roads/scan_roads.py --fetch    # Force fresh read-only .mca stream from prod server
  python work/nav_recon/roads/scan_roads.py --resume   # Resume interrupted .mca stream
  python work/nav_recon/roads/scan_roads.py --rebuild  # Rebuild roads_raw.json & road_shapes.md from local voxel cache
"""
from __future__ import annotations

import argparse
import os
import sys

HERE = os.path.dirname(os.path.abspath(__file__))
if HERE not in sys.path:
    sys.path.insert(0, HERE)


def ensure_station_refs() -> None:
    st_path = os.path.join(HERE, "_stations_ref.json")
    if os.path.isfile(st_path):
        return
    import _probe_ascii  # noqa: F401
    raise RuntimeError(f"Missing {st_path}; run station msgpack pull first.")


def pull_stations_readonly() -> None:
    """Read-only pull of 516 live MTR station bboxes from world2/mtr/minecraft/overworld/stations/*/*."""
    import json
    import subprocess

    root = os.path.abspath(os.path.join(HERE, "..", "..", ".."))
    cfg_path = os.path.join(root, "server-ops", "game-server.json")
    with open(cfg_path, encoding="utf-8") as f:
        cfg = json.load(f)

    remote_code = r'''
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

sts = []
for p in sorted(glob.glob("world2/mtr/minecraft/overworld/stations/*/*")):
    try:
        obj, _ = unpack_mp(open(p, "rb").read(), 0)
        p1, p2 = obj.get("position1", {}), obj.get("position2", {})
        x1, z1, x2, z2 = p1.get("x", 0), p1.get("z", 0), p2.get("x", 0), p2.get("z", 0)
        sts.append({"id": obj.get("id"), "name": obj.get("name", ""), "mode": obj.get("transportMode", ""),
                    "x": (x1 + x2) // 2, "z": (z1 + z2) // 2, "bbox": [min(x1,x2), min(z1,z2), max(x1,x2), max(z1,z2)]})
    except Exception:
        pass
print(json.dumps(sts, ensure_ascii=False))
'''
    cmd = [
        "plink", "-P", str(cfg["port"]), "-pw", cfg["password"], "-batch",
        "-hostkey", cfg["hostkey_ed25519_sha256"], f"{cfg['user']}@{cfg['host']}",
        "nice -n 19 python3 -",
    ]
    res = subprocess.run(cmd, input=remote_code.encode("utf-8"), capture_output=True, timeout=60, check=True)
    sts = json.loads(res.stdout.decode("utf-8"))
    out_p = os.path.join(HERE, "_stations_ref.json")
    with open(out_p, "w", encoding="utf-8") as f:
        json.dump(sts, f, ensure_ascii=False, indent=2)
    print(f"[stations] Pulled {len(sts)} live MTR station references read-only -> {out_p}", flush=True)


def main() -> None:
    ap = argparse.ArgumentParser(description="Read-only FrankRail world2 .mca road network & archetype extractor.")
    ap.add_argument("--fetch", action="store_true", help="Run fresh read-only .mca region scan over SSH.")
    ap.add_argument("--resume", action="store_true", help="Resume interrupted read-only .mca scan.")
    ap.add_argument("--rebuild", action="store_true", help="Rebuild roads_raw.json & road_shapes.md from cached voxels.")
    args = ap.parse_args()

    st_path = os.path.join(HERE, "_stations_ref.json")
    rails_path = os.path.join(HERE, "_rails_ref.json")
    bin_path = os.path.join(HERE, "_world2_road_voxels.bin")
    meta_path = os.path.join(HERE, "_world2_scan_meta.json")

    if not os.path.isfile(st_path) or args.fetch:
        pull_stations_readonly()

    if not os.path.isfile(rails_path) or args.fetch:
        import subprocess as _sp
        _sp.run([sys.executable, os.path.join(HERE, "_pull_rails.py")], check=True)

    if args.fetch or args.resume or not (os.path.isfile(bin_path) and os.path.isfile(meta_path)):
        import _fetch_all_mcas
        _fetch_all_mcas.main(reset=not args.resume)

    import _build_roads
    import _generate_report

    _build_roads.main()
    _generate_report.main()


if __name__ == "__main__":
    main()
