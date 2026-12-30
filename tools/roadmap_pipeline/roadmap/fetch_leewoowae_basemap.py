#!/usr/bin/env python3
"""
100% READ-ONLY 1-block-resolution top-down architectural basemap extractor
for Leewoowae State (X in [-3500, -150], Z in [-2750, 150], 3351 x 2901 blocks).

Uses chunk Heightmaps (WORLD_SURFACE + OCEAN_FLOOR) to jump directly to the
surface block for every (x, z) column — runs in ~10-20s with `nice -n 19
ionice -c 3`, zero remote temp files, zero mutations on production server.
Saves compressed `work/nav_recon/roadmap/leewoowae_basemap.npz`.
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
OUT_NPZ = "work/nav_recon/roadmap/leewoowae_basemap.npz"

X_MIN, X_MAX = -3500, -150
Z_MIN, Z_MAX = -2750, 150

REMOTE_SCRIPT = r"""
import base64, gzip, os, struct, sys, zlib

X0, X1, Z0, Z1 = -3500, -150, -2750, 150
W = X1 - X0 + 1
H = Z1 - Z0 + 1
REG_DIR = "/home/minecraft/multicraft/servers/server1/world2/region"

def read_chunk_nbt(buf):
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

    def read_longs():
        nonlocal pos
        l = i32()
        arr = struct.unpack_from(f">{l}Q", buf, pos)
        pos += l * 8
        return arr

    if u8() != 10:
        return None, None, None
    _ = rstr()
    sections = None
    ws_hm = None
    of_hm = None
    while pos < n:
        ct = u8()
        if ct == 0: break
        nm = rstr()
        if nm == "Heightmaps" and ct == 10:
            while True:
                ht = u8()
                if ht == 0: break
                hnm = rstr()
                if hnm == "WORLD_SURFACE" and ht == 12:
                    ws_hm = read_longs()
                elif hnm == "OCEAN_FLOOR" and ht == 12:
                    of_hm = read_longs()
                else:
                    skip(ht)
        elif nm == "sections" and ct == 9:
            et = u8(); cnt = i32()
            sections = {}
            for _ in range(cnt):
                sy = None
                pal = None
                sdata = None
                while True:
                    st = u8()
                    if st == 0: break
                    sn = rstr()
                    if sn == "Y" and st == 1:
                        sy = i8()
                    elif sn == "block_states" and st == 10:
                        while True:
                            bt = u8()
                            if bt == 0: break
                            bn = rstr()
                            if bn == "palette" and bt == 9:
                                pet = u8(); pcnt = i32()
                                pal = []
                                for _ in range(pcnt):
                                    bname = ""
                                    while True:
                                        pt = u8()
                                        if pt == 0: break
                                        pn = rstr()
                                        if pn == "Name" and pt == 8:
                                            bname = rstr()
                                        else:
                                            skip(pt)
                                    pal.append(bname)
                            elif bn == "data" and bt == 12:
                                sdata = read_longs()
                            else:
                                skip(bt)
                    else:
                        skip(st)
                if sy is not None and pal:
                    sections[sy] = (pal, sdata)
        else:
            skip(ct)
    return sections, ws_hm, of_hm

SKIP_AIR = {
    "minecraft:air", "minecraft:cave_air", "minecraft:void_air",
    "minecraft:light", "minecraft:barrier", "minecraft:structure_void",
    "minecraft:grass", "minecraft:short_grass", "minecraft:tall_grass", "minecraft:fern", "minecraft:large_fern",
    "minecraft:snow", "minecraft:vine", "minecraft:torch", "minecraft:wall_torch",
    "minecraft:lantern", "minecraft:soul_lantern", "minecraft:chain",
    "minecraft:dandelion", "minecraft:poppy", "minecraft:blue_orchid", "minecraft:allium",
    "minecraft:azure_bluet", "minecraft:oxeye_daisy", "minecraft:cornflower", "minecraft:lily_of_the_valley",
    "minecraft:pink_petals", "minecraft:sunflower", "minecraft:lilac", "minecraft:rose_bush", "minecraft:peony",
    "minecraft:sugar_cane", "minecraft:kelp", "minecraft:kelp_plant", "minecraft:seagrass", "minecraft:tall_seagrass",
    "minecraft:lily_pad", "minecraft:iron_bars", "minecraft:end_rod", "minecraft:lightning_rod",
    "minecraft:dead_bush", "minecraft:sweet_berry_bush",
}

def classify(b):
    if (b in SKIP_AIR or b.endswith("_sign") or b.endswith("_wall_sign") or b.endswith("_hanging_sign")
        or b.endswith("_carpet") or b.endswith("_pressure_plate") or b.endswith("_button")
        or b.endswith("_banner") or b.endswith("_fence") or b.endswith("_pane")
        or "railway_sign" in b or "route_sign" in b or "pids" in b or "apg_glass" in b
        or "clicksigns:" in b or "station_name" in b):
        return -1
    if b in ("minecraft:water", "minecraft:bubble_column", "minecraft:ice", "minecraft:packed_ice", "minecraft:blue_ice"):
        return 1
    if "leaves" in b or b.endswith("_log") or b.endswith("_wood") or "azalea" in b or "bamboo" in b:
        return 3
    if b in ("minecraft:grass_block", "minecraft:moss_block", "minecraft:podzol", "minecraft:mycelium", "minecraft:farmland"):
        return 2
    if b in ("minecraft:sand", "minecraft:red_sand", "minecraft:gravel", "minecraft:dirt", "minecraft:coarse_dirt", "minecraft:dirt_path", "minecraft:snow_block", "minecraft:clay", "minecraft:mud", "minecraft:terracotta"):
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

def unpack_hm_9bit(longs):
    out = [0] * 256
    if not longs or len(longs) < 37:
        return None
    for i in range(256):
        li = i // 7
        sh = (i % 7) * 9
        out[i] = ((longs[li] >> sh) & 0x1FF) - 64
    return out

cls_grid = bytearray(W * H)
y_grid = bytearray(W * H * 2)  # signed int16 little-endian
wdepth_grid = bytearray(W * H)

cx0, cx1 = X0 >> 4, X1 >> 4
cz0, cz1 = Z0 >> 4, Z1 >> 4
chunks_read = 0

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
                    loc = struct.unpack_from(">I", hdr, 4 * (lcx + lcz * 32))[0]
                    if loc == 0: continue
                    f.seek((loc >> 8) * 4096)
                    clen, ctype = struct.unpack(">IB", f.read(5))
                    raw = f.read(clen - 1)
                    if ctype == 2:
                        data = zlib.decompress(raw)
                    elif ctype == 1:
                        data = gzip.decompress(raw)
                    else:
                        data = raw
                    secs, ws_hm, of_hm = read_chunk_nbt(data)
                    if not secs: continue
                    chunks_read += 1

                    # Pre-classify palettes per section
                    sec_fast = {}
                    for sy, (pal, sdata) in secs.items():
                        if sy > 12 or sy < -4: continue
                        pcls = [classify(bn) for bn in pal]
                        if sdata is None:
                            sec_fast[sy] = (pcls, None, 0, 0, 0)
                        else:
                            bits = max(4, (len(pcls) - 1).bit_length())
                            sec_fast[sy] = (pcls, sdata, bits, 64 // bits, (1 << bits) - 1)

                    ws_arr = unpack_hm_9bit(ws_hm)
                    of_arr = unpack_hm_9bit(of_hm)
                    bx_base = cx * 16
                    bz_base = cz * 16

                    for lz in range(16):
                        wz = bz_base + lz
                        if wz < Z0 or wz > Z1: continue
                        row_off = (wz - Z0) * W
                        z_hm_off = lz << 4
                        for lx in range(16):
                            wx = bx_base + lx
                            if wx < X0 or wx > X1: continue
                            hi = z_hm_off | lx
                            start_y = (ws_arr[hi] - 1) if ws_arr is not None else 185
                            if start_y > 195:
                                start_y = 195
                            if start_y < -60:
                                continue

                            found_cls = 0
                            found_y = 63
                            water_top = None
                            cur_y = start_y
                            steps = 0
                            while cur_y >= -64 and steps < 96:
                                sy = cur_y >> 4
                                sf = sec_fast.get(sy)
                                if sf is None:
                                    cur_y = (sy << 4) - 1
                                    continue
                                pcls, sdata, bits, per_long, mask = sf
                                if sdata is None:
                                    c = pcls[0]
                                    if c == -1:
                                        cur_y = (sy << 4) - 1
                                        continue
                                    if c == 1:
                                        if water_top is None: water_top = cur_y
                                        if of_arr is not None:
                                            found_cls = 1
                                            found_y = of_arr[hi] - 1
                                            break
                                        cur_y = (sy << 4) - 1
                                        continue
                                    found_cls = c
                                    found_y = cur_y
                                    break
                                ly = cur_y & 15
                                idx = (ly << 8) | (lz << 4) | lx
                                li = idx // per_long
                                if li < len(sdata):
                                    pi = (sdata[li] >> ((idx % per_long) * bits)) & mask
                                    c = pcls[pi] if pi < len(pcls) else -1
                                else:
                                    c = -1
                                if c == -1:
                                    cur_y -= 1
                                    steps += 1
                                    continue
                                if c == 1:
                                    if water_top is None: water_top = cur_y
                                    if of_arr is not None:
                                        found_cls = 1
                                        found_y = of_arr[hi] - 1
                                        break
                                    cur_y -= 1
                                    steps += 1
                                    continue
                                found_cls = c
                                found_y = cur_y
                                break

                            gi = row_off + (wx - X0)
                            if water_top is not None:
                                cls_grid[gi] = 1
                                struct.pack_into("<h", y_grid, gi * 2, water_top)
                                wdepth_grid[gi] = min(255, max(1, water_top - found_y))
                            else:
                                cls_grid[gi] = found_cls
                                struct.pack_into("<h", y_grid, gi * 2, found_y)

payload = zlib.compress(bytes(cls_grid) + bytes(y_grid) + bytes(wdepth_grid), level=6)
sys.stdout.write(f"CHUNKS:{chunks_read}\n")
sys.stdout.write("B64START\n")
sys.stdout.write(base64.b64encode(payload).decode("ascii"))
sys.stdout.write("\nB64END\n")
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
        timeout=30,
    )
    try:
        cmd = "nice -n 19 ionice -c 3 python3 -"
        print(f"Streaming read-only 1-block basemap for Leewoowae State X[{X_MIN},{X_MAX}] Z[{Z_MIN},{Z_MAX}]...")
        stdin, stdout, stderr = cli.exec_command(cmd, timeout=240)
        stdin.write(REMOTE_SCRIPT)
        stdin.flush()
        stdin.channel.shutdown_write()

        out = stdout.read().decode("utf-8", "replace")
        err = stderr.read().decode("utf-8", "replace")
        rc = stdout.channel.recv_exit_status()
        if err.strip():
            print("STDERR:", err[:800])
        if rc != 0:
            raise RuntimeError(f"Remote read-only extractor failed rc={rc}")
    finally:
        cli.close()

    m0 = out.index("B64START\n") + len("B64START\n")
    m1 = out.index("\nB64END")
    header = out[:m0].strip()
    print("Remote:", header)
    raw = zlib.decompress(base64.b64decode(out[m0:m1]))
    W = X_MAX - X_MIN + 1
    H = Z_MAX - Z_MIN + 1
    n = W * H
    cls_arr = np.frombuffer(raw[:n], dtype=np.uint8).reshape((H, W))
    y_arr = np.frombuffer(raw[n : n + 2 * n], dtype="<i2").reshape((H, W))
    wd_arr = np.frombuffer(raw[n + 2 * n : n + 3 * n], dtype=np.uint8).reshape((H, W))

    os.makedirs(os.path.dirname(OUT_NPZ), exist_ok=True)
    np.savez_compressed(
        OUT_NPZ,
        cls=cls_arr,
        y=y_arr,
        wdepth=wd_arr,
        bbox=np.array([X_MIN, Z_MIN, X_MAX, Z_MAX], dtype=np.int32),
    )
    vals, cnts = np.unique(cls_arr, return_counts=True)
    print(f"Saved {OUT_NPZ} ({os.path.getsize(OUT_NPZ)/1024:.1f} KB) shape={cls_arr.shape}")
    print("Class distribution:", dict(zip(vals.tolist(), cnts.tolist())))


if __name__ == "__main__":
    main()
