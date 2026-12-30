#!/usr/bin/env python3
"""
100% READ-ONLY 1-block-resolution top-down architectural basemap extractor
for Doowei / Shuyuan Politan (X in [-360, 520], Z in [-560, 320]).

Reads ONLY 4 `.mca` region files (`r.-1.-1.mca`, `r.-1.0.mca`, `r.0.-1.mca`,
`r.0.0.mca`) in-place via read-only SSH (`nice -n 19 ionice -c 3`, zero remote
temp files, zero mutations) and saves `work/nav_recon/roadmap/doowei_basemap.npz`.
"""

from __future__ import annotations

import base64
import json
import os
import struct
import zlib

import numpy as np
import paramiko

CREDS_PATH = "server-ops/game-server.json"
OUT_NPZ = "work/nav_recon/roadmap/doowei_basemap.npz"

X_MIN, X_MAX = -360, 520
Z_MIN, Z_MAX = -560, 320

# Remote inline script: strictly read-only .mca parser (pure stdlib!)
# Extracts per-(x,z) top visible surface category (uint8), surface Y (int16), water depth (uint8).
REMOTE_SCRIPT = r"""
import base64, os, struct, sys, zlib

X0, X1, Z0, Z1 = -360, 520, -560, 320
W = X1 - X0 + 1
H = Z1 - Z0 + 1
REG_DIR = "/home/minecraft/multicraft/servers/server1/world2/region"

# Minimal fast NBT reader (only reads sections -> Y, block_states -> palette & data)
def read_nbt(buf):
    pos = 0
    n = len(buf)
    def u8():
        nonlocal pos; v = buf[pos]; pos += 1; return v
    def i8():
        nonlocal pos; v = struct.unpack_from(">b", buf, pos)[0]; pos += 1; return v
    def i16():
        nonlocal pos; v = struct.unpack_from(">h", buf, pos)[0]; pos += 2; return v
    def u16():
        nonlocal pos; v = struct.unpack_from(">H", buf, pos)[0]; pos += 2; return v
    def i32():
        nonlocal pos; v = struct.unpack_from(">i", buf, pos)[0]; pos += 4; return v
    def rstr():
        nonlocal pos; l = u16(); s = buf[pos:pos+l].decode("utf-8", "replace"); pos += l; return s
    def skip(t):
        nonlocal pos
        if t == 1: pos += 1
        elif t == 2: pos += 2
        elif t == 3 or t == 5: pos += 4
        elif t == 4 or t == 6: pos += 8
        elif t == 7: l = i32(); pos += l
        elif t == 8: l = u16(); pos += l
        elif t == 9:
            et = u8(); cnt = i32()
            if et == 1: pos += cnt
            elif et == 2: pos += cnt * 2
            elif et == 3 or et == 5: pos += cnt * 4
            elif et == 4 or et == 6: pos += cnt * 8
            else:
                for _ in range(cnt): skip(et)
        elif t == 10:
            while True:
                ct = u8()
                if ct == 0: break
                l = u16(); pos += l
                skip(ct)
        elif t == 11: l = i32(); pos += l * 4
        elif t == 12: l = i32(); pos += l * 8

    def read_val(t):
        nonlocal pos
        if t == 1: return i8()
        if t == 2: return i16()
        if t == 3: return i32()
        if t == 8: return rstr()
        if t == 12:
            l = i32()
            arr = struct.unpack_from(f">{l}Q", buf, pos)
            pos += l * 8
            return arr
        if t == 9:
            et = u8(); cnt = i32()
            return [read_val(et) for _ in range(cnt)]
        if t == 10:
            d = {}
            while True:
                ct = u8()
                if ct == 0: break
                nm = rstr()
                d[nm] = read_val(ct)
            return d
        skip(t)
        return None

    # Root compound
    if u8() != 10: return None
    _ = rstr()
    sections = None
    while pos < n:
        ct = u8()
        if ct == 0: break
        nm = rstr()
        if nm == "sections":
            # Read only Y and block_states from each section
            et = u8(); cnt = i32()
            sections = []
            for _ in range(cnt):
                sec = {}
                while True:
                    st = u8()
                    if st == 0: break
                    sn = rstr()
                    if sn == "Y":
                        sec["Y"] = read_val(st)
                    elif sn == "block_states":
                        bs = {}
                        while True:
                            bt = u8()
                            if bt == 0: break
                            bn = rstr()
                            if bn == "palette":
                                pet = u8(); pcnt = i32()
                                pal = []
                                for _ in range(pcnt):
                                    bname = ""
                                    while True:
                                        pt = u8()
                                        if pt == 0: break
                                        pn = rstr()
                                        if pn == "Name": bname = read_val(pt)
                                        else: skip(pt)
                                    pal.append(bname)
                                bs["palette"] = pal
                            elif bn == "data":
                                bs["data"] = read_val(bt)
                            else:
                                skip(bt)
                        sec["block_states"] = bs
                    else:
                        skip(st)
                sections.append(sec)
        else:
            skip(ct)
    return sections

# Surface block classification codes:
#  0 = void/unknown
#  1 = water / ice
#  2 = grass / turf / moss / farmland
#  3 = trees / leaves / foliage
#  4 = sand / beach / gravel / dirt / snow
#  5 = asphalt / concrete road / wool road / terracotta road
#  6 = stone / smooth_stone / cobble / brick / andesite / deepslate road or plaza
#  7 = froglight / sea_lantern / glowstone / walkway highlight
#  8 = rail / mtr track / platform
#  9 = building roof / terracotta / copper / wood / glass / quartz / calcite / iron / wool roof
SKIP_AIR = {
    "minecraft:air", "minecraft:cave_air", "minecraft:void_air",
    "minecraft:light", "minecraft:barrier", "minecraft:structure_void",
    "minecraft:grass", "minecraft:tall_grass", "minecraft:fern", "minecraft:large_fern",
    "minecraft:snow", "minecraft:vine", "minecraft:torch", "minecraft:wall_torch",
    "minecraft:lantern", "minecraft:soul_lantern", "minecraft:chain",
    "minecraft:dandelion", "minecraft:poppy", "minecraft:blue_orchid", "minecraft:allium",
    "minecraft:azure_bluet", "minecraft:oxeye_daisy", "minecraft:cornflower", "minecraft:lily_of_the_valley",
    "minecraft:pink_petals", "minecraft:sunflower", "minecraft:lilac", "minecraft:rose_bush", "minecraft:peony",
    "minecraft:sugar_cane", "minecraft:kelp", "minecraft:kelp_plant", "minecraft:seagrass", "minecraft:tall_seagrass",
    "minecraft:lily_pad", "minecraft:iron_bars", "minecraft:end_rod", "minecraft:lightning_rod",
}

def classify(b):
    if b in SKIP_AIR or b.endswith("_sign") or b.endswith("_wall_sign") or b.endswith("_hanging_sign") or b.endswith("_carpet") or b.endswith("_pressure_plate") or b.endswith("_button") or b.endswith("_banner") or b.endswith("_fence") or b.endswith("_pane") or "railway_sign" in b or "route_sign" in b or "pids" in b or "apg_glass" in b or "clicksigns:" in b or "station_name" in b:
        return -1  # transparent / pass-through to surface below
    if b in ("minecraft:water", "minecraft:bubble_column", "minecraft:ice", "minecraft:packed_ice", "minecraft:blue_ice"):
        return 1
    if "leaves" in b or b.endswith("_log") or b.endswith("_wood") or "azalea" in b or "bamboo" in b:
        return 3
    if b in ("minecraft:grass_block", "minecraft:moss_block", "minecraft:podzol", "minecraft:mycelium", "minecraft:farmland"):
        return 2
    if b in ("minecraft:sand", "minecraft:red_sand", "minecraft:gravel", "minecraft:dirt", "minecraft:coarse_dirt", "minecraft:dirt_path", "minecraft:snow_block", "minecraft:clay", "minecraft:mud"):
        return 4
    if "froglight" in b or b in ("minecraft:sea_lantern", "minecraft:glowstone", "minecraft:shroomlight"):
        return 7
    if b.startswith("mtr:") or b.startswith("jsblock:") or "rail" in b:
        return 8
    if b.startswith("automobility:") or b in ("minecraft:gray_concrete", "minecraft:black_concrete", "minecraft:gray_concrete_powder", "minecraft:black_concrete_powder", "minecraft:gray_wool", "minecraft:black_wool", "minecraft:cyan_terracotta", "minecraft:gray_terracotta", "minecraft:yellow_concrete", "minecraft:white_concrete"):
        return 5
    if any(k in b for k in ("smooth_stone", "andesite", "deepslate", "blackstone", "cobblestone", "stone_brick", "tuff", "diorite", "basalt", "stone")):
        return 6
    return 9

cls_grid = bytearray(W * H)
y_grid = [0] * (W * H)
wdepth_grid = bytearray(W * H)

cx0, cx1 = X0 >> 4, X1 >> 4
cz0, cz1 = Z0 >> 4, Z1 >> 4

for rx in range(cx0 >> 5, (cx1 >> 5) + 1):
    for rz in range(cz0 >> 5, (cz1 >> 5) + 1):
        path = os.path.join(REG_DIR, f"r.{rx}.{rz}.mca")
        if not os.path.exists(path):
            continue
        with open(path, "rb") as f:
            hdr = f.read(4096)
            for lcz in range(32):
                cz = rz * 32 + lcz
                if cz < cz0 or cz > cz1: continue
                for lcx in range(32):
                    cx = rx * 32 + lcx
                    if cx < cx0 or cx > cx1: continue
                    off_idx = 4 * (lcx + lcz * 32)
                    loc = struct.unpack_from(">I", hdr, off_idx)[0]
                    if loc == 0: continue
                    sec_off = (loc >> 8) * 4096
                    f.seek(sec_off)
                    clen, ctype = struct.unpack(">IB", f.read(5))
                    raw = f.read(clen - 1)
                    if ctype == 2:
                        data = zlib.decompress(raw)
                    elif ctype == 1:
                        import gzip; data = gzip.decompress(raw)
                    else:
                        data = raw
                    secs = read_nbt(data)
                    if not secs: continue
                    # Sort sections top-down (skip sky builds y > 130 so rooftop flyers don't occlude city)
                    parsed = []
                    for s in secs:
                        sy = s.get("Y")
                        if sy is None or sy > 8 or sy < -4:
                            continue
                        bs = s.get("block_states") or {}
                        pal = bs.get("palette") or []
                        if not pal: continue
                        pcls = [classify(bn) for bn in pal]
                        if all(c == -1 for c in pcls): continue
                        parsed.append((sy, pcls, bs.get("data")))
                    parsed.sort(key=lambda t: -t[0])

                    bx_base = cx * 16
                    bz_base = cz * 16
                    for lz in range(16):
                        wz = bz_base + lz
                        if wz < Z0 or wz > Z1: continue
                        row_off = (wz - Z0) * W
                        for lx in range(16):
                            wx = bx_base + lx
                            if wx < X0 or wx > X1: continue
                            found_cls = 0
                            found_y = 63
                            water_top = None
                            for sy, pcls, sdata in parsed:
                                if sdata is None:
                                    c = pcls[0]
                                    if c == -1: continue
                                    if c == 1:
                                        if water_top is None: water_top = sy * 16 + 15
                                        continue
                                    found_cls = c
                                    found_y = sy * 16 + 15
                                    break
                                bits = max(4, (len(pcls) - 1).bit_length())
                                per_long = 64 // bits
                                mask = (1 << bits) - 1
                                hit_solid = False
                                for ly in range(15, -1, -1):
                                    idx = (ly << 8) | (lz << 4) | lx
                                    li = idx // per_long
                                    if li >= len(sdata): continue
                                    sh = (idx % per_long) * bits
                                    pi = (sdata[li] >> sh) & mask
                                    if pi >= len(pcls): continue
                                    c = pcls[pi]
                                    if c == -1: continue
                                    wy = sy * 16 + ly
                                    if c == 1:
                                        if water_top is None: water_top = wy
                                        continue
                                    found_cls = c
                                    found_y = wy
                                    hit_solid = True
                                    break
                                if hit_solid:
                                    break
                            gi = row_off + (wx - X0)
                            if water_top is not None:
                                cls_grid[gi] = 1
                                y_grid[gi] = water_top
                                wdepth_grid[gi] = min(255, max(1, water_top - found_y))
                            else:
                                cls_grid[gi] = found_cls
                                y_grid[gi] = found_y
                                wdepth_grid[gi] = 0

y_bytes = struct.pack(f"<{W*H}h", *y_grid)
payload = zlib.compress(bytes(cls_grid) + bytes(wdepth_grid) + y_bytes, level=6)
sys.stdout.write(base64.b64encode(payload).decode("ascii"))
"""


def main() -> None:
    with open(CREDS_PATH, encoding="utf-8") as f:
        creds = json.load(f)

    cli = paramiko.SSHClient()
    cli.set_missing_host_key_policy(paramiko.AutoAddPolicy())
    cli.connect(
        hostname=creds["host"],
        port=int(creds["port"]),
        username=creds["user"],
        password=creds["password"],
        timeout=20,
    )
    try:
        b64_script = base64.b64encode(REMOTE_SCRIPT.encode("utf-8")).decode("ascii")
        cmd = f"nice -n 19 ionice -c 3 python3 -c 'import base64; exec(base64.b64decode(\"{b64_script}\").decode())'"
        stdin, stdout, stderr = cli.exec_command(cmd, timeout=180)
        out = stdout.read().decode("ascii").strip()
        err = stderr.read().decode("utf-8", "replace").strip()
        rc = stdout.channel.recv_exit_status()
        if rc != 0 or not out:
            raise RuntimeError(f"Remote basemap pull failed rc={rc}: {err}")
    finally:
        cli.close()

    raw = zlib.decompress(base64.b64decode(out))
    W = X_MAX - X_MIN + 1
    H = Z_MAX - Z_MIN + 1
    N = W * H
    cls = np.frombuffer(raw[:N], dtype=np.uint8).reshape((H, W))
    wdepth = np.frombuffer(raw[N:2 * N], dtype=np.uint8).reshape((H, W))
    y_arr = np.frombuffer(raw[2 * N:2 * N + 2 * N], dtype=np.int16).reshape((H, W))

    np.savez_compressed(
        OUT_NPZ,
        cls=cls,
        wdepth=wdepth,
        y=y_arr,
        bbox=np.array([X_MIN, Z_MIN, X_MAX, Z_MAX], dtype=np.int32),
    )
    vals, cnts = np.unique(cls, return_counts=True)
    print(f"Saved {OUT_NPZ} ({os.path.getsize(OUT_NPZ)/1024:.1f} KB) shape={cls.shape} class_dist={dict(zip(vals.tolist(), cnts.tolist()))}")


if __name__ == "__main__":
    main()
