#!/usr/bin/env python3
"""Turbo O(1)-column-sweep 100% READ-ONLY full-world .mca Hybrid Road Voxel Scanner (v4).

Upgrades over v3:
- Material-agnostic walkable column extraction with per-MCA string block palette (`<BhHH` 7-byte records:
  `lxz:u8, y:i16, pal_id:u16, flags:u16`) — eliminates `STRICT_SECTION_TRIGGERS` chunk drops (which dropped
  54.6% of Broville cobblestone streets) and eliminates the `>2m` `mat in (18,19)` deletion tether (which
  dropped 海鷟路, 坝防山步, and Broville gravel roads).
- Zero-collision surface decal normalization (`nether_sprouts`, `*_roots`, `dead_*_coral_fan`, `dead_*_coral`,
  `moss_carpet` in `PASSABLE_EXACT`) so 8,000+ Doondee street decals no longer punch `pass_run=0` holes or
  `+1` step spikes.
- `carpet ON barrier` invisible-support skywalk detection (`铜钿城 L1/E2/E3`), submerged aquatic plant filtering
  (`seagrass`, `tall_seagrass`, `kelp*` treated as water), and in-memory 512x512 `top_y` 4-azimuth bilateral
  urban-canyon (`in_facade_canyon`, `in_curb_corridor`) & `near_grass_turf` flag computation.
- Preserves 100% of v3 wins (`pass_run = 16` open-sky `y % 16 in (14,15)` fix, `cyan_terracotta`, covered stairs).
- Zero writes on remote server (streams via stdin/stdout under `nice -n 19 ionice -c 3`).
"""
from __future__ import annotations

import base64
import json
import os
import subprocess
import sys
import time

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.abspath(os.path.join(HERE, "..", "..", ".."))
CFG_PATH = os.path.join(ROOT, "server-ops", "game-server.json")

OUT_BIN = os.path.join(HERE, "_world2_hybrid_voxels.bin")
OUT_JSONL = os.path.join(HERE, "_world2_hybrid_regions.jsonl")
OUT_META = os.path.join(HERE, "_world2_hybrid_meta.json")

REMOTE_TURBO_SCAN = r'''
import os, sys, glob, struct, zlib, gzip, time, base64, json
from collections import Counter

os.chdir("/home/minecraft/multicraft/servers/server1")

skip_done = set(__SKIP_LIST__)
only_set = set(__ONLY_LIST__)

_UnpackShort = struct.Struct(">H").unpack_from
_UnpackInt = struct.Struct(">i").unpack_from
_UnpackUInt = struct.Struct(">I").unpack_from
_PackChunkHdr = struct.Struct("<iiI").pack
_PackVoxel = struct.Struct("<BhHH").pack

# Natural overworld terrain blocks (used ONLY to test whether a chunk has any man-made structure/sign/road;
# inside active chunks and their +-2-chunk (32m) halo, gravel/stone/coarse_dirt/snow_block ARE still extracted!)
PURE_WILDERNESS_BLOCKS = {
    "minecraft:air", "minecraft:cave_air", "minecraft:void_air",
    "minecraft:water", "minecraft:lava", "minecraft:bedrock", "minecraft:bubble_column",
    "minecraft:stone", "minecraft:deepslate", "minecraft:tuff", "minecraft:granite", "minecraft:diorite", "minecraft:andesite",
    "minecraft:gravel", "minecraft:coarse_dirt", "minecraft:rooted_dirt", "minecraft:podzol",
    "minecraft:dirt", "minecraft:grass_block", "minecraft:sand", "minecraft:red_sand", "minecraft:clay", "minecraft:mud",
    "minecraft:sandstone", "minecraft:red_sandstone", "minecraft:terracotta",
    "minecraft:white_terracotta", "minecraft:orange_terracotta", "minecraft:yellow_terracotta",
    "minecraft:brown_terracotta", "minecraft:red_terracotta", "minecraft:light_gray_terracotta",
    "minecraft:mycelium", "minecraft:moss_block", "minecraft:snow", "minecraft:snow_block", "minecraft:powder_snow",
    "minecraft:ice", "minecraft:packed_ice", "minecraft:blue_ice", "minecraft:frosted_ice",
    "minecraft:seagrass", "minecraft:tall_seagrass", "minecraft:kelp", "minecraft:kelp_plant", "minecraft:lily_pad",
    "minecraft:grass", "minecraft:tall_grass", "minecraft:fern", "minecraft:large_fern", "minecraft:dead_bush",
    "minecraft:dandelion", "minecraft:poppy", "minecraft:blue_orchid", "minecraft:allium", "minecraft:azure_bluet",
    "minecraft:red_tulip", "minecraft:orange_tulip", "minecraft:white_tulip", "minecraft:pink_tulip",
    "minecraft:oxeye_daisy", "minecraft:cornflower", "minecraft:lily_of_the_valley", "minecraft:sunflower",
    "minecraft:lilac", "minecraft:rose_bush", "minecraft:peony", "minecraft:pink_petals",
    "minecraft:vine", "minecraft:glow_lichen", "minecraft:sugar_cane", "minecraft:cactus", "minecraft:bamboo",
    "minecraft:brown_mushroom", "minecraft:red_mushroom", "minecraft:brown_mushroom_block", "minecraft:red_mushroom_block",
    "minecraft:mushroom_stem", "minecraft:moss_carpet", "minecraft:cocoa", "minecraft:melon", "minecraft:pumpkin",
    "minecraft:sweet_berry_bush", "minecraft:azalea", "minecraft:flowering_azalea", "minecraft:spore_blossom",
    "minecraft:big_dripleaf", "minecraft:small_dripleaf", "minecraft:big_dripleaf_stem", "minecraft:hanging_roots",
    "minecraft:dripstone_block", "minecraft:pointed_dripstone", "minecraft:amethyst_block", "minecraft:budding_amethyst",
    "minecraft:amethyst_cluster", "minecraft:large_amethyst_bud", "minecraft:medium_amethyst_bud", "minecraft:small_amethyst_bud",
    "minecraft:calcite", "minecraft:smooth_basalt", "minecraft:obsidian", "minecraft:crying_obsidian", "minecraft:magma_block",
    "minecraft:raw_iron_block", "minecraft:raw_copper_block", "minecraft:bone_block",
    "minecraft:sculk", "minecraft:sculk_vein", "minecraft:sculk_catalyst", "minecraft:sculk_shrieker", "minecraft:sculk_sensor",
    "minecraft:spawner", "minecraft:chest", "minecraft:cobweb", "minecraft:infested_stone", "minecraft:infested_deepslate",
    "minecraft:bee_nest",
}

MINESHAFT_ONLY_BLOCKS = {
    "minecraft:oak_planks", "minecraft:oak_fence", "minecraft:dark_oak_planks", "minecraft:dark_oak_fence",
    "minecraft:rail", "minecraft:torch", "minecraft:chain",
}

WATER_LIKE = {
    "minecraft:water", "minecraft:seagrass", "minecraft:tall_seagrass",
    "minecraft:kelp", "minecraft:kelp_plant", "minecraft:bubble_column",
}

SCULK_BLOCKS = {"minecraft:sculk", "minecraft:sculk_vein", "minecraft:sculk_catalyst", "minecraft:sculk_shrieker", "minecraft:sculk_sensor"}
AUTO_SLOPE_BLOCKS = {"automobility:slope", "automobility:slope_with_dash_panel"}
AUTO_STEEP_OR_DASH = {
    "automobility:steep_slope", "automobility:steep_slope_with_dash_panel",
    "automobility:dash_panel", "automobility:launch_gel",
}

PASSABLE_EXACT = {
    "minecraft:air", "minecraft:cave_air", "minecraft:void_air", "minecraft:light", "minecraft:structure_void",
    "automobility:slope", "automobility:steep_slope", "automobility:dash_panel",
    "automobility:slope_with_dash_panel", "automobility:steep_slope_with_dash_panel",
    "automobility:launch_gel", "automobility:allow",
    "minecraft:rail", "minecraft:powered_rail", "minecraft:detector_rail", "minecraft:activator_rail",
    "minecraft:snow", "minecraft:tripwire", "minecraft:tripwire_hook", "minecraft:string", "minecraft:lever",
    "minecraft:torch", "minecraft:wall_torch", "minecraft:soul_torch", "minecraft:soul_wall_torch",
    "minecraft:redstone_torch", "minecraft:redstone_wall_torch", "minecraft:redstone_wire",
    "minecraft:repeater", "minecraft:comparator",
    "minecraft:vine", "minecraft:glow_lichen", "minecraft:grass", "minecraft:tall_grass",
    "minecraft:fern", "minecraft:large_fern", "minecraft:dandelion", "minecraft:poppy",
    "minecraft:blue_orchid", "minecraft:allium", "minecraft:azure_bluet",
    "minecraft:red_tulip", "minecraft:orange_tulip", "minecraft:white_tulip", "minecraft:pink_tulip",
    "minecraft:oxeye_daisy", "minecraft:cornflower", "minecraft:lily_of_the_valley",
    "minecraft:sunflower", "minecraft:lilac", "minecraft:rose_bush", "minecraft:peony",
    "minecraft:pink_petals", "minecraft:dead_bush", "minecraft:moss_carpet",
    "minecraft:wheat", "minecraft:carrots", "minecraft:potatoes", "minecraft:beetroots",
    "minecraft:ladder", "clicksigns:road_sign",
    # Zero-collision Greenfield/Doondee street crack & weed decals (y_road + 1):
    "minecraft:nether_sprouts", "minecraft:warped_roots", "minecraft:crimson_roots", "minecraft:hanging_roots",
    "minecraft:dead_brain_coral_fan", "minecraft:dead_bubble_coral_fan", "minecraft:dead_fire_coral_fan",
    "minecraft:dead_horn_coral_fan", "minecraft:dead_tube_coral_fan",
    "minecraft:dead_brain_coral_wall_fan", "minecraft:dead_bubble_coral_wall_fan", "minecraft:dead_fire_coral_wall_fan",
    "minecraft:dead_horn_coral_wall_fan", "minecraft:dead_tube_coral_wall_fan",
    "minecraft:dead_brain_coral", "minecraft:dead_bubble_coral", "minecraft:dead_fire_coral",
    "minecraft:dead_horn_coral", "minecraft:dead_tube_coral",
}

VEG_OVERLAYS = {
    "minecraft:grass", "minecraft:tall_grass", "minecraft:fern", "minecraft:large_fern",
    "minecraft:dandelion", "minecraft:poppy", "minecraft:blue_orchid", "minecraft:allium",
    "minecraft:azure_bluet", "minecraft:red_tulip", "minecraft:orange_tulip",
    "minecraft:white_tulip", "minecraft:pink_tulip", "minecraft:oxeye_daisy",
    "minecraft:cornflower", "minecraft:lily_of_the_valley", "minecraft:sunflower",
    "minecraft:lilac", "minecraft:rose_bush", "minecraft:peony", "minecraft:pink_petals",
    "minecraft:dead_bush", "minecraft:wheat", "minecraft:carrots", "minecraft:potatoes", "minecraft:beetroots",
}

UNIVERSAL_NON_ROAD_FLOORS = {
    "minecraft:grass_block", "minecraft:dirt", "minecraft:sand", "minecraft:red_sand",
    "minecraft:mycelium", "minecraft:moss_block", "minecraft:warped_nylium", "minecraft:crimson_nylium",
    "minecraft:clay", "minecraft:mud", "minecraft:soul_sand", "minecraft:soul_soil",
    "minecraft:netherrack", "minecraft:bedrock", "minecraft:lava", "minecraft:farmland",
    "minecraft:hay_block", "minecraft:melon", "minecraft:pumpkin", "minecraft:carved_pumpkin",
    "minecraft:powder_snow", "minecraft:frosted_ice",
    "minecraft:brown_mushroom", "minecraft:red_mushroom", "minecraft:amethyst_block", "minecraft:budding_amethyst",
    "minecraft:dripstone_block", "minecraft:pointed_dripstone",
    "minecraft:sculk", "minecraft:sculk_vein", "minecraft:sculk_catalyst", "minecraft:sculk_shrieker", "minecraft:sculk_sensor",
    "minecraft:cactus", "minecraft:bamboo", "minecraft:sugar_cane", "minecraft:cobweb", "minecraft:lily_pad",
    "minecraft:iron_bars", "minecraft:chain", "minecraft:lantern", "minecraft:soul_lantern",
    "minecraft:end_rod", "minecraft:lightning_rod",
    "minecraft:chest", "minecraft:trapped_chest", "minecraft:ender_chest", "minecraft:barrel",
    "minecraft:furnace", "minecraft:blast_furnace", "minecraft:smoker", "minecraft:crafting_table",
    "minecraft:anvil", "minecraft:chipped_anvil", "minecraft:damaged_anvil",
    "minecraft:cauldron", "minecraft:water_cauldron", "minecraft:flower_pot", "minecraft:hopper",
    "minecraft:brewing_stand", "minecraft:lectern", "minecraft:bell", "minecraft:beacon",
    "minecraft:spawner", "minecraft:scaffolding", "minecraft:glass_pane",
}

NATURAL_CAVE_ROCK = {
    "minecraft:stone", "minecraft:deepslate", "minecraft:tuff", "minecraft:granite",
    "minecraft:diorite", "minecraft:andesite", "minecraft:dirt", "minecraft:gravel",
    "minecraft:coarse_dirt", "minecraft:dripstone_block", "minecraft:sculk",
}

RAIL_VANILLA = {"minecraft:rail", "minecraft:powered_rail", "minecraft:detector_rail", "minecraft:activator_rail"}

def is_wild_only_name(nm, sy):
    if nm in PURE_WILDERNESS_BLOCKS:
        return True
    if sy <= 2 and nm in MINESHAFT_ONLY_BLOCKS:
        return True
    if nm.endswith("_leaves") or nm.endswith("_ore") or nm.endswith("_sapling") or nm.endswith("_coral") or nm.endswith("_coral_fan") or nm.endswith("_coral_block") or nm.endswith("_coral_wall_fan"):
        if not nm.startswith("minecraft:dead_"):
            return True
    if nm in ("minecraft:oak_log", "minecraft:birch_log", "minecraft:spruce_log", "minecraft:jungle_log",
              "minecraft:acacia_log", "minecraft:dark_oak_log", "minecraft:mangrove_log", "minecraft:cherry_log",
              "minecraft:oak_wood", "minecraft:birch_wood", "minecraft:spruce_wood", "minecraft:dark_oak_wood",
              "minecraft:mangrove_roots", "minecraft:muddy_mangrove_roots"):
        return True
    return False

def skip_tag(buf, pos, t):
    if t == 1: return pos + 1
    if t == 2: return pos + 2
    if t in (3, 5): return pos + 4
    if t in (4, 6): return pos + 8
    if t == 7: return pos + 4 + _UnpackInt(buf, pos)[0]
    if t == 8: return pos + 2 + _UnpackShort(buf, pos)[0]
    if t == 9:
        et = buf[pos]; n = _UnpackInt(buf, pos + 1)[0]; pos += 5
        if et == 1: return pos + n
        if et == 2: return pos + n * 2
        if et in (3, 5): return pos + n * 4
        if et in (4, 6): return pos + n * 8
        for _ in range(n): pos = skip_tag(buf, pos, et)
        return pos
    if t == 10:
        while True:
            et = buf[pos]; pos += 1
            if et == 0: return pos
            nl = _UnpackShort(buf, pos)[0]; pos += 2 + nl
            pos = skip_tag(buf, pos, et)
    if t == 11: return pos + 4 + _UnpackInt(buf, pos)[0] * 4
    if t == 12: return pos + 4 + _UnpackInt(buf, pos)[0] * 8
    raise ValueError(t)

def parse_palette_entry(buf, pos):
    name = ""; props = None
    while True:
        et = buf[pos]; pos += 1
        if et == 0: break
        nl = _UnpackShort(buf, pos)[0]; k = buf[pos+2:pos+2+nl]; pos += 2 + nl
        if et == 8 and k == b"Name":
            sl = _UnpackShort(buf, pos)[0]
            name = buf[pos+2:pos+2+sl].decode("utf-8", "replace"); pos += 2 + sl
        elif et == 10 and k == b"Properties":
            props = {}
            while True:
                pt = buf[pos]; pos += 1
                if pt == 0: break
                pnl = _UnpackShort(buf, pos)[0]; pk = buf[pos+2:pos+2+pnl].decode("utf-8", "replace"); pos += 2 + pnl
                if pt == 8:
                    psl = _UnpackShort(buf, pos)[0]; pv = buf[pos+2:pos+2+psl].decode("utf-8", "replace"); pos += 2 + psl
                    props[pk] = pv
                else: pos = skip_tag(buf, pos, pt)
        else: pos = skip_tag(buf, pos, et)
    return name, props, pos

def classify_entry(nm, pr, pal_map, pal_list):
    pid = pal_map.get(nm)
    if pid is None:
        pid = len(pal_list)
        pal_list.append(nm)
        pal_map[nm] = pid

    if nm in WATER_LIKE:
        is_lvl0_w = (nm == "minecraft:water") and (not pr or pr.get("level", "0") == "0")
        return (pid, False, False, True, False, 0, False, False, False, False, False, False, is_lvl0_w)

    if nm.startswith("mtr:") or nm.startswith("jsblock:"):
        is_ban = any(nm.startswith(p) for p in ("mtr:rail", "mtr:platform", "mtr:apg", "mtr:psd", "mtr:escalator", "mtr:lift", "mtr:ticket"))
        is_sign_ig = ("sign" in nm or "pids" in nm or "pole" in nm) and not is_ban
        return (pid, is_sign_ig, is_sign_ig, False, False, 0, False, False, False, False, False, False, False)

    auto_k = 1 if nm in AUTO_SLOPE_BLOCKS else (2 if nm in AUTO_STEEP_OR_DASH else 0)
    is_carpet = nm.endswith("_carpet") and nm != "minecraft:moss_carpet"
    is_pass = (nm in PASSABLE_EXACT) or is_carpet or any(
        nm.endswith(suf) for suf in ("_pressure_plate", "_button", "_sign", "_hanging_sign", "_banner")
    )
    if nm == "minecraft:snow" and pr and pr.get("layers", "1").isdigit() and int(pr.get("layers", "1")) >= 4:
        is_pass = False

    is_leaves = nm.endswith("_leaves")
    is_sky_ig = is_pass or is_leaves or any(
        nm.endswith(suf) for suf in ("_log", "_wood", "_fence", "_fence_gate", "_wall")
    ) or nm in ("minecraft:iron_bars", "minecraft:chain", "minecraft:lantern", "minecraft:soul_lantern", "minecraft:end_rod", "minecraft:lightning_rod")

    is_non_floor = (
        (nm in UNIVERSAL_NON_ROAD_FLOORS)
        or nm.endswith("_ore")
        or any(nm.endswith(s) for s in ("_fence", "_fence_gate", "_wall", "_pane", "_door", "_bed", "_shulker_box", "_sapling"))
        or nm.startswith("minecraft:potted_")
    )
    if nm.endswith("_trapdoor") and pr:
        if pr.get("open") == "true" or pr.get("half") == "bottom":
            is_non_floor = True

    is_bot_slab = False
    is_stair = False
    if nm.endswith("_slab"):
        if not pr or pr.get("type", "bottom") == "bottom":
            is_bot_slab = True
    elif nm.endswith("_stairs"):
        if not pr or pr.get("half", "bottom") == "bottom":
            is_stair = True
        else:
            # Top-half upside-down stairs are flat full-height surfaces!
            is_stair = False

    is_floor = (not is_pass) and (not is_leaves) and (not is_non_floor) and (nm != "minecraft:barrier")

    return (
        pid,                         # 0: local MCA palette ID
        is_pass,                     # 1: passable air/overlay
        is_sky_ig,                   # 2: sky ignore
        False,                       # 3: is_water
        is_floor,                    # 4: valid non-wild floor candidate
        auto_k,                      # 5: automobility slope (1 or 2)
        is_bot_slab,                 # 6: bottom slab
        is_stair,                    # 7: bottom stair
        is_carpet,                   # 8: carpet overlay
        nm in RAIL_VANILLA,          # 9: vanilla tram rail overlay
        nm in VEG_OVERLAYS,          # 10: wild vegetation overlay
        nm == "minecraft:cave_air",  # 11: cave_air
        False,                       # 12: lvl0 canal water
    )

def decode_section_entries(pi, buf, dpos, dlen, air_e):
    n_pal = len(pi)
    if n_pal == 1 or dlen <= 0:
        return [pi[0]] * 4096
    bits = max(4, (n_pal - 1).bit_length())
    mask = (1 << bits) - 1
    per_long = 64 // bits
    longs = struct.unpack_from(f">{dlen}Q", buf, dpos)
    out = [air_e] * 4096
    idx = 0
    for lv in longs:
        for _ in range(per_long):
            if idx >= 4096:
                break
            out[idx] = pi[lv & mask]
            lv >>= bits
            idx += 1
        if idx >= 4096:
            break
    return out

def decode_mod_counts(raw_names, buf, dpos, dlen, exact_mod_blocks):
    n_pal = len(raw_names)
    if n_pal == 1 or dlen <= 0:
        nm0 = raw_names[0]
        if nm0:
            exact_mod_blocks[nm0] += 4096
        return
    bits = max(4, (n_pal - 1).bit_length())
    mask = (1 << bits) - 1
    per_long = 64 // bits
    longs = struct.unpack_from(f">{dlen}Q", buf, dpos)
    idx = 0
    for lv in longs:
        for _ in range(per_long):
            if idx >= 4096:
                break
            nm = raw_names[lv & mask]
            if nm:
                exact_mod_blocks[nm] += 1
            lv >>= bits
            idx += 1
        if idx >= 4096:
            break

def scan_mca(mca_path):
    bname = os.path.basename(mca_path)
    parts = bname.split(".")
    rx_m, rz_m = int(parts[1]), int(parts[2])

    chunks_scanned = 0
    built_chunks = 0
    voxels_out = 0
    mod_blocks = Counter()
    flag_hist = Counter()

    pal_list = ["minecraft:air"]
    pal_map = {"minecraft:air": 0}
    air_e = (0, True, True, False, False, 0, False, False, False, False, False, False, False)

    top_y_arr = [-32768] * 262144
    top_kind_arr = [0] * 262144  # 0=other/void, 1=grass, 2=water, 3=paved_cand

    parsed_chunks = {}  # (lcx, lcz) -> (cx, cz, buf, raw_secs, is_manmade, chunk_has_sculk)
    manmade_coords = set()

    with open(mca_path, "rb") as f:
        hdr = f.read(4096)
        if len(hdr) < 4096:
            return (rx_m, rz_m, 0, 0, 0, b"", pal_list, mod_blocks, flag_hist)
        for idx in range(1024):
            entry = _UnpackUInt(hdr, idx * 4)[0]
            if entry == 0:
                continue
            f.seek((entry >> 8) * 4096)
            rh = f.read(5)
            if len(rh) < 5:
                continue
            clen = _UnpackUInt(rh, 0)[0]
            ctype = rh[4]
            cdata = f.read(clen - 1)
            if ctype == 2: buf = zlib.decompress(cdata)
            elif ctype == 1: buf = gzip.decompress(cdata)
            elif ctype == 3: buf = cdata
            else: continue

            chunks_scanned += 1
            if not buf or buf[0] != 10:
                continue
            nl = _UnpackShort(buf, 1)[0]
            pos = 3 + nl
            cx = cz = None
            raw_secs = {}
            chunk_has_manmade = False
            chunk_has_sculk = False

            while pos < len(buf):
                et = buf[pos]; pos += 1
                if et == 0: break
                kl = _UnpackShort(buf, pos)[0]; k = buf[pos+2:pos+2+kl]; pos += 2 + kl
                if et == 3 and k == b"xPos":
                    cx = _UnpackInt(buf, pos)[0]; pos += 4
                elif et == 3 and k == b"zPos":
                    cz = _UnpackInt(buf, pos)[0]; pos += 4
                elif et == 9 and k == b"sections":
                    lt = buf[pos]; n = _UnpackInt(buf, pos + 1)[0]; pos += 5
                    if lt == 10:
                        for _ in range(n):
                            sy = None; raw_pals = []; dpos = -1; dlen = 0
                            while True:
                                st = buf[pos]; pos += 1
                                if st == 0: break
                                skl = _UnpackShort(buf, pos)[0]; sk = buf[pos+2:pos+2+skl]; pos += 2 + skl
                                if st == 1 and sk == b"Y":
                                    sy = buf[pos]; sy = sy - 256 if sy >= 128 else sy; pos += 1
                                elif st == 10 and sk == b"block_states":
                                    while True:
                                        bt = buf[pos]; pos += 1
                                        if bt == 0: break
                                        bkl = _UnpackShort(buf, pos)[0]; bk = buf[pos+2:pos+2+bkl]; pos += 2 + bkl
                                        if bt == 9 and bk == b"palette":
                                            pos += 1; pn = _UnpackInt(buf, pos)[0]; pos += 4
                                            for _ in range(pn):
                                                nm, pr, pos = parse_palette_entry(buf, pos)
                                                raw_pals.append((nm, pr))
                                        elif bt == 12 and bk == b"data":
                                            dlen = _UnpackInt(buf, pos)[0]; dpos = pos + 4; pos += 4 + dlen * 8
                                        else: pos = skip_tag(buf, pos, bt)
                                else: pos = skip_tag(buf, pos, st)
                            if sy is not None and raw_pals:
                                pal_entries = []; mod_names = []; sec_hmod = False
                                for nm, pr in raw_pals:
                                    if not chunk_has_manmade and not is_wild_only_name(nm, sy):
                                        chunk_has_manmade = True
                                    if nm in SCULK_BLOCKS:
                                        chunk_has_sculk = True
                                    is_m = nm.startswith("automobility:") or nm == "clicksigns:road_sign"
                                    if is_m:
                                        sec_hmod = True
                                        mod_names.append(nm)
                                    else:
                                        mod_names.append(None)
                                    pal_entries.append(classify_entry(nm, pr, pal_map, pal_list))
                                raw_secs[sy] = (pal_entries, mod_names, dpos, dlen, sec_hmod)
                    else:
                        for _ in range(n): pos = skip_tag(buf, pos, lt)
                else:
                    pos = skip_tag(buf, pos, et)

            if cx is None or not raw_secs:
                continue
            lcx, lcz = cx & 31, cz & 31
            if chunk_has_manmade:
                manmade_coords.add((lcx, lcz))
            parsed_chunks[(lcx, lcz)] = (cx, cz, buf, raw_secs, chunk_has_manmade, chunk_has_sculk)

    if not manmade_coords:
        return (rx_m, rz_m, chunks_scanned, 0, 0, b"", pal_list, mod_blocks, flag_hist)

    # Expand active chunks by a +-2 chunk (32m) halo around every manmade chunk so rural gravel roads are 100% captured!
    active_coords = set()
    for mcx, mcz in manmade_coords:
        for dcx in (-2, -1, 0, 1, 2):
            for dcz in (-2, -1, 0, 1, 2):
                nb = (mcx + dcx, mcz + dcz)
                if nb in parsed_chunks:
                    active_coords.add(nb)

    chunk_records = []
    for (lcx, lcz) in sorted(active_coords):
        cx, cz, buf, raw_secs, is_mm, chunk_has_sculk = parsed_chunks[(lcx, lcz)]
        if is_mm:
            built_chunks += 1
            for sy, (pe, mnames, dpos, dlen, hmod) in raw_secs.items():
                if hmod:
                    decode_mod_counts(mnames, buf, dpos, dlen, mod_blocks)

        nonempty_sys = [sy for sy, (pe, _, _, _, _) in raw_secs.items() if not (len(pe) == 1 and pe[0][1])]
        if not nonempty_sys:
            continue
        max_sy = max(nonempty_sys)
        # In pure halo-only rural chunks (`not is_mm`), skip subterranean caves below surface section `max_sy - 2`!
        min_sy = max(-4, min(nonempty_sys)) if is_mm else max(2, max_sy - 2)

        decoded = {}
        for sy in range(min_sy, max_sy + 1):
            rsec = raw_secs.get(sy)
            if rsec is None:
                continue
            pe, _, dpos, dlen, _ = rsec
            decoded[sy] = pe if len(pe) == 1 else decode_section_entries(pe, buf, dpos, dlen, air_e)

        nat_rock_ids = {pal_map[rn] for rn in NATURAL_CAVE_ROCK if rn in pal_map}
        pure_stone_ids = {pal_map[rn] for rn in ("minecraft:stone", "minecraft:deepslate", "minecraft:tuff", "minecraft:granite", "minecraft:diorite", "minecraft:andesite") if rn in pal_map}
        bar_id = pal_map.get("minecraft:barrier", -999)
        grass_id = pal_map.get("minecraft:grass_block", -999)

        top_y_scan = (max_sy << 4) + 15
        bot_y_scan = min_sy << 4
        base_mx = lcx << 4
        base_mz = lcz << 4

        c_voxels = []
        canal_cands = []

        for lz in range(16):
            z_shift = lz << 4
            mz = base_mz + lz
            row_off = mz << 9
            for lx in range(16):
                col_off = z_shift | lx
                mx = base_mx + lx
                g_idx = row_off | mx

                water_above = 0
                solid_above = 0
                last_solid_y = 99999
                pass_run = 16
                p1 = air_e
                p2 = air_e
                top_recorded = False

                for y in range(top_y_scan, bot_y_scan - 1, -1):
                    sy = y >> 4
                    sec = decoded.get(sy)
                    if sec is None: ce = air_e
                    elif len(sec) == 1: ce = sec[0]
                    else: ce = sec[((y & 15) << 8) | col_off]

                    pid = ce[0]
                    if not top_recorded and not ce[1] and not pal_list[pid].endswith("_leaves"):
                        top_y_arr[g_idx] = y
                        if pid == grass_id:
                            top_kind_arr[g_idx] = 1
                        elif ce[3]:
                            top_kind_arr[g_idx] = 2
                        elif ce[4]:
                            top_kind_arr[g_idx] = 3
                        top_recorded = True

                    if ce[12]:  # lvl0 water for artificial urban boat canals
                        if is_mm and pass_run >= 2 and not p1[3] and not p2[3] and solid_above == 0:
                            canal_cands.append((mx, mz, (lx << 4) | lz, y))
                    else:
                        is_fl = ce[4] or (pid == bar_id and p1[8])
                        # In halo-only chunks (`not is_mm`), keep gravel/coarse_dirt/podzol/sandstone rural paths, skip bare mountain rock
                        if is_fl and (is_mm or (solid_above == 0 and pid not in pure_stone_ids)) and pass_run >= 2 and not p1[10]:
                            is_cave = p1[11] or p2[11]
                            ceil_dy = last_solid_y - y
                            is_cov = 1 if (solid_above > 0 and (ceil_dy <= 14 or solid_above >= 4 or (water_above and ceil_dy <= 32))) else 0

                            keep_v = True
                            if is_cov:
                                if not is_mm:
                                    keep_v = False
                                elif is_cave and pid in nat_rock_ids and p1[5] == 0:
                                    keep_v = False
                                elif sy <= -2 and chunk_has_sculk and pid in nat_rock_ids and p1[5] == 0:
                                    keep_v = False
                                elif ceil_dy > 28 and not water_above:
                                    keep_v = False

                            if keep_v:
                                over_w = 0
                                over_a = 0
                                air_run = 0
                                for dy_b in range(1, 16):
                                    by = y - dy_b
                                    if by < bot_y_scan: break
                                    bsec = decoded.get(by >> 4)
                                    if bsec is None: bce = air_e
                                    elif len(bsec) == 1: bce = bsec[0]
                                    else: bce = bsec[((by & 15) << 8) | col_off]
                                    if bce[3]:
                                        over_w = 1; break
                                    if bce[1]:
                                        air_run += 1
                                    else:
                                        if dy_b > 2: break
                                if not over_w and air_run >= 3:
                                    over_a = 1

                                if not (is_cov and over_a and not over_w and solid_above >= 9 and p1[5] == 0):
                                    hr3 = 1 if pass_run >= 3 else 0
                                    uw_here = 1 if (water_above and ceil_dy <= 32) else 0
                                    auto_k = p1[5]
                                    bot_slab = 1 if (ce[6] and not p1[8]) else 0
                                    base_flags = (
                                        (1 if auto_k == 1 else 0)
                                        | ((1 if auto_k == 2 else 0) << 1)
                                        | (bot_slab << 2)
                                        | (is_cov << 3)
                                        | (over_w << 4)
                                        | (over_a << 5)
                                        | (uw_here << 6)
                                        | (hr3 << 7)
                                        | ((1 if ce[7] else 0) << 8)
                                        | ((1 if p1[8] else 0) << 9)
                                        | ((1 if p1[9] else 0) << 10)
                                        | ((1 if solid_above == 0 else 0) << 13)
                                        | ((1 if is_cave else 0) << 14)
                                    )
                                    c_voxels.append((mx, mz, (lx << 4) | lz, y, pid, base_flags))

                    if ce[3]:
                        water_above = 1
                    elif not ce[2]:
                        solid_above += 1
                        last_solid_y = y

                    if ce[1]:
                        pass_run += 1
                    else:
                        pass_run = 0
                    p2 = p1
                    p1 = ce

        if c_voxels or canal_cands:
            chunk_records.append((cx, cz, c_voxels, canal_cands))
    del parsed_chunks

    # Second pass in-memory over this MCA's 512x512 top_y_arr / top_kind_arr:
    # compute 4-azimuth bilateral urban-canyon (`bit 11`), curb-corridor (`bit 12`), and near_grass_turf (`bit 15`)
    out_parts = []
    water_pid = pal_map.get("minecraft:water", 0)

    for cx, cz, c_voxels, canal_cands in chunk_records:
        chunk_bytes = []
        for mx, mz, lxz, y, pid, bflags in c_voxels:
            fac_canyon = 0
            curb_corr = 0
            for ux, uz in ((1, 0), (0, 1), (1, 1), (1, -1)):
                pf = nf = pc = nc = False
                for d in (3, 6, 9, 12, 16):
                    x1 = mx + ux * d
                    z1 = mz + uz * d
                    if 0 <= x1 < 512 and 0 <= z1 < 512:
                        gi1 = (z1 << 9) | x1
                        ty1 = top_y_arr[gi1]
                        tk1 = top_kind_arr[gi1]
                        if ty1 >= y + 3: pf = True
                        if ty1 >= y + 2 or tk1 in (1, 2): pc = True
                    x2 = mx - ux * d
                    z2 = mz - uz * d
                    if 0 <= x2 < 512 and 0 <= z2 < 512:
                        gi2 = (z2 << 9) | x2
                        ty2 = top_y_arr[gi2]
                        tk2 = top_kind_arr[gi2]
                        if ty2 >= y + 3: nf = True
                        if ty2 >= y + 2 or tk2 in (1, 2): nc = True
                if pf and nf:
                    fac_canyon = 1
                if pc and nc:
                    curb_corr = 1

            # 5x5 grass neighbor check for lawn-turf mimic rejection
            g_cnt = 0
            z0g = max(0, mz - 2); z1g = min(511, mz + 2)
            x0g = max(0, mx - 2); x1g = min(511, mx + 2)
            for zg in range(z0g, z1g + 1):
                roff = zg << 9
                for xg in range(x0g, x1g + 1):
                    if top_kind_arr[roff | xg] == 1:
                        g_cnt += 1
                        if g_cnt >= 4:
                            break
                if g_cnt >= 4:
                    break

            flags = bflags | (fac_canyon << 11) | (curb_corr << 12) | ((1 if g_cnt >= 4 else 0) << 15)
            if flags & 1: flag_hist["auto_slope"] += 1
            if flags & 2: flag_hist["auto_steep_dash"] += 1
            if flags & 8: flag_hist["covered_tunnel"] += 1
            if flags & 16: flag_hist["bridge_over_water"] += 1
            if flags & 32: flag_hist["elevated_over_air"] += 1
            if flags & 64: flag_hist["underwater_tunnel"] += 1
            if flags & 512: flag_hist["carpet_overlay"] += 1
            if flags & 1024: flag_hist["tram_rail"] += 1
            if flags & 2048: flag_hist["facade_canyon"] += 1
            chunk_bytes.append(_PackVoxel(lxz, y, pid, flags))
            voxels_out += 1

        if canal_cands and water_pid > 0:
            for mx, mz, lxz, y in canal_cands:
                # Keep water[level=0] only when bilaterally bounded within 1..7m by paved banks at y..y+3
                wx_l = any(0 <= mx - d < 512 and top_kind_arr[(mz << 9) | (mx - d)] == 3 and y <= top_y_arr[(mz << 9) | (mx - d)] <= y + 3 for d in range(1, 8))
                wx_r = any(0 <= mx + d < 512 and top_kind_arr[(mz << 9) | (mx + d)] == 3 and y <= top_y_arr[(mz << 9) | (mx + d)] <= y + 3 for d in range(1, 8))
                wz_n = any(0 <= mz - d < 512 and top_kind_arr[((mz - d) << 9) | mx] == 3 and y <= top_y_arr[((mz - d) << 9) | mx] <= y + 3 for d in range(1, 8))
                wz_s = any(0 <= mz + d < 512 and top_kind_arr[((mz + d) << 9) | mx] == 3 and y <= top_y_arr[((mz + d) << 9) | mx] <= y + 3 for d in range(1, 8))
                if (wx_l and wx_r) or (wz_n and wz_s):
                    chunk_bytes.append(_PackVoxel(lxz, y, water_pid, 128 | 4096))
                    voxels_out += 1

        if chunk_bytes:
            out_parts.append(_PackChunkHdr(cx, cz, len(chunk_bytes)))
            out_parts.extend(chunk_bytes)

    raw_bin = b"".join(out_parts)
    comp_bin = zlib.compress(raw_bin, 6) if raw_bin else b""
    return (rx_m, rz_m, chunks_scanned, built_chunks, voxels_out, comp_bin, pal_list, mod_blocks, flag_hist)

all_mcas = sorted(glob.glob("world2/region/r.*.*.mca"))
if only_set:
    todo = [mp for mp in all_mcas if os.path.basename(mp) in only_set]
else:
    todo = [mp for mp in all_mcas if os.path.basename(mp) not in skip_done]
sys.stdout.write(f"START {len(all_mcas)} {len(todo)}\n")
sys.stdout.flush()

def _scan_one(mp):
    bname = os.path.basename(mp)
    try:
        rx_m, rz_m, cs, bc, vo, cbin, pal, mb, fh = scan_mca(mp)
        return (bname, None, rx_m, rz_m, cs, bc, vo, cbin, pal, mb, fh)
    except Exception as e:
        return (bname, str(e), 0, 0, 0, 0, 0, b"", [], {}, {})

def _emit_res(res, idx):
    bname, err, rx_m, rz_m, cs, bc, vo, cbin, pal, mb, fh = res
    if err is not None:
        sys.stdout.write(f"ERR {bname} {err}\n")
        sys.stdout.flush()
        return
    meta_str = json.dumps({"rx": rx_m, "rz": rz_m, "pal": pal, "mb": dict(mb), "fh": dict(fh)})
    if vo > 0 and cbin:
        b64 = base64.b64encode(cbin).decode("ascii")
        sys.stdout.write(f"MCA {bname} {cs} {bc} {vo} {b64} {meta_str}\n")
    else:
        sys.stdout.write(f"EMPTY {bname} {cs} {bc} {meta_str}\n")
    if (idx + 1) % 5 == 0:
        sys.stdout.flush()

if len(todo) >= 6:
    import multiprocessing as _mp
    try:
        ctx = _mp.get_context("fork")
        with ctx.Pool(processes=2) as pool:
            for idx, res in enumerate(pool.imap(_scan_one, todo, chunksize=2)):
                _emit_res(res, idx)
    except Exception:
        for idx, mp in enumerate(todo):
            _emit_res(_scan_one(mp), idx)
else:
    for idx, mp in enumerate(todo):
        _emit_res(_scan_one(mp), idx)

sys.stdout.write("DONE\n")
sys.stdout.flush()
'''


def rebuild_meta_from_jsonl(wall_sec: float) -> dict:
    latest_by_mca = {}
    with open(OUT_JSONL, encoding="utf-8") as jf:
        for ln in jf:
            if not ln.strip():
                continue
            r = json.loads(ln)
            latest_by_mca[r["mca"]] = r

    all_recs = [latest_by_mca[k] for k in sorted(latest_by_mca.keys())]
    tot_chunks = tot_built = tot_voxels = tot_bytes = 0
    mod_tot = {}
    flg_tot = {}
    active_regs = []

    for r in all_recs:
        tot_chunks += r["chunks"]
        tot_built += r["built_chunks"]
        tot_voxels += r["voxels"]
        tot_bytes += r["length"]
        for k, v in r.get("mb", {}).items():
            mod_tot[k] = mod_tot.get(k, 0) + v
        for k, v in r.get("fh", {}).items():
            flg_tot[k] = flg_tot.get(k, 0) + v
        if r["voxels"] > 0:
            active_regs.append({
                "mca": r["mca"],
                "rx": r.get("rx", int(r["mca"].split(".")[1])),
                "rz": r.get("rz", int(r["mca"].split(".")[2])),
                "chunks": r["chunks"],
                "built_chunks": r["built_chunks"],
                "voxels": r["voxels"],
                "offset": r["offset"],
                "length": r["length"],
                "pal": r.get("pal", ["minecraft:air"]),
            })

    summary = {
        "format": "hybrid_v4_7byte",
        "total_mca_files": len(all_recs),
        "active_mca_files": len(active_regs),
        "total_chunks_scanned": tot_chunks,
        "built_chunks_scanned": tot_built,
        "total_candidate_voxels": tot_voxels,
        "local_wall_sec": round(wall_sec, 2),
        "compressed_cache_bytes": tot_bytes,
        "exact_mod_block_counts": dict(sorted(mod_tot.items(), key=lambda kv: -kv[1])),
        "flag_histogram": flg_tot,
        "regions": active_regs,
    }
    with open(OUT_META, "w", encoding="utf-8") as mf:
        json.dump(summary, mf, ensure_ascii=False, indent=2)
    return summary


def main(reset: bool = True, only_mcas=None):
    if reset and not only_mcas:
        for p in (OUT_BIN, OUT_JSONL, OUT_META):
            if os.path.exists(p):
                os.remove(p)

    done_names = set()
    if not only_mcas and os.path.exists(OUT_JSONL):
        with open(OUT_JSONL, encoding="utf-8") as jf:
            for ln in jf:
                if ln.strip():
                    done_names.add(json.loads(ln)["mca"])

    with open(CFG_PATH, encoding="utf-8") as f:
        cfg = json.load(f)
    cmd = [
        "plink",
        "-P", str(cfg["port"]),
        "-pw", cfg["password"],
        "-batch",
        "-hostkey", cfg["hostkey_ed25519_sha256"],
        f"{cfg['user']}@{cfg['host']}",
        "nice -n 19 ionice -c 3 python3 -",
    ]

    t0 = time.time()
    proc = subprocess.Popen(cmd, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=subprocess.PIPE)
    assert proc.stdin is not None and proc.stdout is not None
    payload = (
        REMOTE_TURBO_SCAN
        .replace("__SKIP_LIST__", json.dumps(sorted(done_names)))
        .replace("__ONLY_LIST__", json.dumps(sorted(only_mcas) if only_mcas else []))
        .encode("utf-8")
    )
    proc.stdin.write(payload)
    proc.stdin.close()

    total_mcas = 0
    todo_mcas = 0
    done_this_run = 0

    with open(OUT_BIN, "ab") as bf, open(OUT_JSONL, "a", encoding="utf-8") as jf:
        for raw_line in proc.stdout:
            line = raw_line.decode("utf-8", "replace").strip()
            if not line:
                continue
            if line.startswith("START "):
                _, tot_s, todo_s = line.split()
                total_mcas, todo_mcas = int(tot_s), int(todo_s)
                print(f"[hybrid-scan] Connected read-only; total={total_mcas} MCAs, todo={todo_mcas}...", flush=True)
            elif line.startswith("MCA "):
                parts = line.split(" ", 6)
                mname, cs, bc, vo, b64, mjson = parts[1], int(parts[2]), int(parts[3]), int(parts[4]), parts[5], json.loads(parts[6])
                cbin = base64.b64decode(b64)
                off = bf.tell()
                bf.write(cbin)
                bf.flush()
                rec = {
                    "mca": mname, "chunks": cs, "built_chunks": bc, "voxels": vo,
                    "offset": off, "length": len(cbin), **mjson,
                }
                jf.write(json.dumps(rec) + "\n")
                jf.flush()
                done_this_run += 1
                if done_this_run % 25 == 0 or done_this_run == todo_mcas:
                    print(
                        f"  [{done_this_run:3d}/{todo_mcas}] {mname:15s} chunks={cs:4d} built={bc:4d} vox={vo:7,d} "
                        f"({time.time()-t0:.1f}s)",
                        flush=True,
                    )
            elif line.startswith("EMPTY "):
                parts = line.split(" ", 4)
                mname, cs, bc, mjson = parts[1], int(parts[2]), int(parts[3]), json.loads(parts[4])
                rec = {
                    "mca": mname, "chunks": cs, "built_chunks": bc, "voxels": 0,
                    "offset": bf.tell(), "length": 0, **mjson,
                }
                jf.write(json.dumps(rec) + "\n")
                jf.flush()
                done_this_run += 1
                if done_this_run % 25 == 0 or done_this_run == todo_mcas:
                    print(f"  [{done_this_run:3d}/{todo_mcas}] {mname:15s} (empty) ({time.time()-t0:.1f}s)", flush=True)
            elif line.startswith("ERR "):
                print(f"  [WARN] {line}", flush=True)
            elif line == "DONE":
                break

    rc = proc.wait(timeout=30)
    if rc != 0:
        err = proc.stderr.read().decode("utf-8", "replace") if proc.stderr else ""
        raise RuntimeError(f"Remote scan exited {rc}: {err}")

    summary = rebuild_meta_from_jsonl(time.time() - t0)
    print(
        f"[hybrid-scan] COMPLETE: {summary['total_mca_files']} MCAs ({summary['active_mca_files']} active), "
        f"{summary['total_chunks_scanned']:,d} chunks, {summary['total_candidate_voxels']:,d} candidate voxels, "
        f"cache={summary['compressed_cache_bytes']/1048576:.2f} MB in {summary['local_wall_sec']}s",
        flush=True,
    )


if __name__ == "__main__":
    import argparse
    ap = argparse.ArgumentParser()
    ap.add_argument("--resume", action="store_true", help="Resume without deleting existing hybrid jsonl/bin")
    ap.add_argument("--only-mcas", type=str, default="", help="Comma-separated list of specific .mca basenames to rescan")
    args = ap.parse_args()
    only = [x.strip() for x in args.only_mcas.split(",") if x.strip()] if args.only_mcas else None
    main(reset=(not args.resume and not only), only_mcas=only)
