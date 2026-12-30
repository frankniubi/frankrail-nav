#!/usr/bin/env python3
"""
FrankRail Read-Only VoxelMap v4 Surface Tile & Zero-Void LOD Baker.

Reads Minecraft 1.20.1 Anvil (.mca) region files strictly read-only and outputs:
  1. Standard VoxelMap DATA_VERSION=4 256x256 surface-only tiles (regions/X,Z.zip)
     with exact 22-plane 1,441,792-byte 'data', ASCII 'key' (no cave_air/void_air),
     ASCII 'biomes', and 'control' ("version:4\\r\\n") in canonical ZIP entry order.
  2. Zero-void overview LOD pyramid PNGs (lod/L2..L4/<tx>,<tz>.png, plus optional L0..L1)
     aligned to VoxelMap's WorldMapLod tile grid (256x256 RGBA).
  3. region_manifest.json with per-tile SHA-256 digests and sizes.

Anti-X-Ray Security Rules (Slice 2 R1-R6):
  - Overworld surface dimensions only (never Nether/ceiling or 3D ColumnStore).
  - Surface scan stops immediately at the first opaque block from the sky.
  - Rule R3: Underwater oceanFloor descent stops at the FIRST solid, glass, stained glass,
    tinted glass, barrier, or air pocket beneath water — underwater glass tunnels never leak.
  - Rule R4: Transparent sky descent capped at MAX_TRANSPARENT_DROP (24 blocks).
  - Rule R5: Surface-only lighting (never reads subsurface light nibbles).
  - Rule R6: Unpopulated chunks remain standard unexplored sentinels (height = -32768).
"""

from __future__ import annotations

import argparse
import datetime
import hashlib
import io
import json
import math
import multiprocessing
import os
import struct
import sys
import tempfile
import time
import zipfile
import zlib
from pathlib import Path
from typing import Any, Dict, Iterable, List, Optional, Tuple

try:
    from PIL import Image  # type: ignore
except ImportError:
    Image = None

# ---- VoxelMap v4 Constants ----
DATA_VERSION = 4
REGION_WIDTH = 256
REGION_CELLS = REGION_WIDTH * REGION_WIDTH  # 65,536
LAYERS = 22
EXPECTED_DATA_LEN = REGION_CELLS * LAYERS  # 1,441,792
UNEXPLORED_HEIGHT = -32768  # Short.MIN_VALUE
MIN_BUILD_Y = -64
MAX_TRANSPARENT_DROP = 24

# Plane byte offsets (matching CompressibleMapData.java)
P_HEIGHT = 0
P_BLOCK = 2
P_LIGHT = 4
P_OCEAN_HEIGHT = 5
P_OCEAN_BLOCK = 7
P_OCEAN_LIGHT = 9
P_TRANS_HEIGHT = 10
P_TRANS_BLOCK = 12
P_TRANS_LIGHT = 14
P_FOLIAGE_HEIGHT = 15
P_FOLIAGE_BLOCK = 17
P_FOLIAGE_LIGHT = 19
P_BIOME = 20

# ---- Block Classification Sets ----
AIR_BLOCKS = frozenset({
    "minecraft:air",
    "minecraft:cave_air",
    "minecraft:void_air",
    "minecraft:light",
    "minecraft:structure_void",
})

WATER_LIKE_BLOCKS = frozenset({
    "minecraft:water",
    "minecraft:bubble_column",
    "minecraft:kelp",
    "minecraft:kelp_plant",
    "minecraft:seagrass",
    "minecraft:tall_seagrass",
})

ICE_BLOCKS = frozenset({
    "minecraft:ice",
    "minecraft:frosted_ice",
})

FOLIAGE_BLOCKS = frozenset({
    "minecraft:grass",
    "minecraft:short_grass",
    "minecraft:tall_grass",
    "minecraft:fern",
    "minecraft:large_fern",
    "minecraft:dead_bush",
    "minecraft:dandelion",
    "minecraft:poppy",
    "minecraft:blue_orchid",
    "minecraft:allium",
    "minecraft:azure_bluet",
    "minecraft:red_tulip",
    "minecraft:orange_tulip",
    "minecraft:white_tulip",
    "minecraft:pink_tulip",
    "minecraft:oxeye_daisy",
    "minecraft:cornflower",
    "minecraft:lily_of_the_valley",
    "minecraft:sunflower",
    "minecraft:lilac",
    "minecraft:rose_bush",
    "minecraft:peony",
    "minecraft:rail",
    "minecraft:powered_rail",
    "minecraft:detector_rail",
    "minecraft:activator_rail",
    "minecraft:vine",
    "minecraft:lily_pad",
    "minecraft:red_mushroom",
    "minecraft:brown_mushroom",
    "minecraft:sweet_berry_bush",
    "minecraft:sugar_cane",
})

EMISSIVE_BLOCKS = frozenset({
    "minecraft:lava",
    "minecraft:magma_block",
    "minecraft:glowstone",
    "minecraft:sea_lantern",
    "minecraft:ochre_froglight",
    "minecraft:pearlescent_froglight",
    "minecraft:verdant_froglight",
    "minecraft:shroomlight",
    "minecraft:torch",
    "minecraft:lantern",
    "minecraft:beacon",
})


def is_air(name: str) -> bool:
    return name in AIR_BLOCKS


def is_water_column_passable(name: str) -> bool:
    """Only open water & underwater plants pass oceanFloor descent (Rule R3: NEVER glass/barrier/air!)."""
    return name in WATER_LIKE_BLOCKS


def is_surface_water_or_ice(name: str) -> bool:
    return name in WATER_LIKE_BLOCKS or name in ICE_BLOCKS


def is_foliage(name: str) -> bool:
    if name in FOLIAGE_BLOCKS:
        return True
    short = name.split(":", 1)[-1]
    return short.endswith("_carpet") or short.endswith("_pressure_plate") or short.endswith("_rail")


def is_sky_transparent(name: str) -> bool:
    """Sky-transparent non-opaque blocks (e.g. glass skylight, iron bars, fences, signs)."""
    short = name.split(":", 1)[-1]
    if "glass" in short or short == "barrier" or short == "iron_bars" or short == "chain":
        return True
    if short.endswith("_fence") or short.endswith("_fence_gate") or short.endswith("_sign"):
        return True
    return False


# ---- Minimal Fast Pure-Stdlib NBT Reader ----

TAG_END = 0
TAG_BYTE = 1
TAG_SHORT = 2
TAG_INT = 3
TAG_LONG = 4
TAG_FLOAT = 5
TAG_DOUBLE = 6
TAG_BYTE_ARRAY = 7
TAG_STRING = 8
TAG_LIST = 9
TAG_COMPOUND = 10
TAG_INT_ARRAY = 11
TAG_LONG_ARRAY = 12


class _NbtCursor:
    __slots__ = ("buf", "pos")

    def __init__(self, buf: bytes):
        self.buf = buf
        self.pos = 0

    def u8(self) -> int:
        v = self.buf[self.pos]
        self.pos += 1
        return v

    def i8(self) -> int:
        v = struct.unpack_from(">b", self.buf, self.pos)[0]
        self.pos += 1
        return v

    def i16(self) -> int:
        v = struct.unpack_from(">h", self.buf, self.pos)[0]
        self.pos += 2
        return v

    def u16(self) -> int:
        v = struct.unpack_from(">H", self.buf, self.pos)[0]
        self.pos += 2
        return v

    def i32(self) -> int:
        v = struct.unpack_from(">i", self.buf, self.pos)[0]
        self.pos += 4
        return v

    def i64(self) -> int:
        v = struct.unpack_from(">q", self.buf, self.pos)[0]
        self.pos += 8
        return v

    def f32(self) -> float:
        v = struct.unpack_from(">f", self.buf, self.pos)[0]
        self.pos += 4
        return v

    def f64(self) -> float:
        v = struct.unpack_from(">d", self.buf, self.pos)[0]
        self.pos += 8
        return v

    def read_str(self) -> str:
        n = self.u16()
        s = self.buf[self.pos : self.pos + n].decode("utf-8", errors="replace")
        self.pos += n
        return s

    def skip_payload(self, tag_type: int) -> None:
        if tag_type == TAG_BYTE:
            self.pos += 1
        elif tag_type == TAG_SHORT:
            self.pos += 2
        elif tag_type in (TAG_INT, TAG_FLOAT):
            self.pos += 4
        elif tag_type in (TAG_LONG, TAG_DOUBLE):
            self.pos += 8
        elif tag_type == TAG_BYTE_ARRAY:
            n = self.i32()
            self.pos += n
        elif tag_type == TAG_STRING:
            n = self.u16()
            self.pos += n
        elif tag_type == TAG_LIST:
            elem_type = self.u8()
            n = self.i32()
            if elem_type == TAG_BYTE:
                self.pos += n
            elif elem_type == TAG_SHORT:
                self.pos += 2 * n
            elif elem_type in (TAG_INT, TAG_FLOAT):
                self.pos += 4 * n
            elif elem_type in (TAG_LONG, TAG_DOUBLE):
                self.pos += 8 * n
            else:
                for _ in range(n):
                    self.skip_payload(elem_type)
        elif tag_type == TAG_COMPOUND:
            while True:
                t = self.u8()
                if t == TAG_END:
                    break
                name_len = self.u16()
                self.pos += name_len
                self.skip_payload(t)
        elif tag_type == TAG_INT_ARRAY:
            n = self.i32()
            self.pos += 4 * n
        elif tag_type == TAG_LONG_ARRAY:
            n = self.i32()
            self.pos += 8 * n

    def read_payload(self, tag_type: int) -> Any:
        if tag_type == TAG_BYTE:
            return self.i8()
        if tag_type == TAG_SHORT:
            return self.i16()
        if tag_type == TAG_INT:
            return self.i32()
        if tag_type == TAG_LONG:
            return self.i64()
        if tag_type == TAG_FLOAT:
            return self.f32()
        if tag_type == TAG_DOUBLE:
            return self.f64()
        if tag_type == TAG_BYTE_ARRAY:
            n = self.i32()
            b = self.buf[self.pos : self.pos + n]
            self.pos += n
            return b
        if tag_type == TAG_STRING:
            return self.read_str()
        if tag_type == TAG_LIST:
            elem_type = self.u8()
            n = self.i32()
            return [self.read_payload(elem_type) for _ in range(n)]
        if tag_type == TAG_COMPOUND:
            out: Dict[str, Any] = {}
            while True:
                t = self.u8()
                if t == TAG_END:
                    break
                name = self.read_str()
                out[name] = self.read_payload(t)
            return out
        if tag_type == TAG_INT_ARRAY:
            n = self.i32()
            vals = struct.unpack_from(f">{n}i", self.buf, self.pos)
            self.pos += 4 * n
            return vals
        if tag_type == TAG_LONG_ARRAY:
            n = self.i32()
            vals = struct.unpack_from(f">{n}q", self.buf, self.pos)
            self.pos += 8 * n
            return vals
        raise ValueError(f"Unknown NBT tag type: {tag_type}")


def parse_chunk_surface_nbt(raw: bytes) -> Optional[Dict[str, Any]]:
    """Parses ONLY Status, xPos, zPos, and sections (block_states + biomes) from chunk NBT."""
    cur = _NbtCursor(raw)
    root_type = cur.u8()
    if root_type != TAG_COMPOUND:
        return None
    _ = cur.read_str()
    result: Dict[str, Any] = {}
    wanted = {"Status", "xPos", "zPos", "sections"}
    while True:
        t = cur.u8()
        if t == TAG_END:
            break
        name = cur.read_str()
        if name in wanted:
            result[name] = cur.read_payload(t)
        else:
            cur.skip_payload(t)
    return result


# ---- Minimal NBT Writer (used by --self-test to synthesize real 1.20.1 .mca files) ----

def _nbt_write_str(out: bytearray, s: str) -> None:
    b = s.encode("utf-8")
    out.extend(struct.pack(">H", len(b)))
    out.extend(b)


def _nbt_write_tag(out: bytearray, tag_type: int, name: Optional[str], value: Any) -> None:
    if name is not None:
        out.append(tag_type)
        _nbt_write_str(out, name)
    if tag_type == TAG_BYTE:
        out.extend(struct.pack(">b", value))
    elif tag_type == TAG_INT:
        out.extend(struct.pack(">i", value))
    elif tag_type == TAG_STRING:
        _nbt_write_str(out, value)
    elif tag_type == TAG_LONG_ARRAY:
        out.extend(struct.pack(">i", len(value)))
        for v in value:
            out.extend(struct.pack(">q", v))
    elif tag_type == TAG_LIST:
        elem_type, items = value
        out.append(elem_type)
        out.extend(struct.pack(">i", len(items)))
        for item in items:
            _nbt_write_tag(out, elem_type, None, item)
    elif tag_type == TAG_COMPOUND:
        for k, (vt, vv) in value.items():
            _nbt_write_tag(out, vt, k, vv)
        out.append(TAG_END)
    else:
        raise ValueError(f"Unsupported writer tag type {tag_type}")


def encode_nbt_compound(root_fields: Dict[str, Tuple[int, Any]]) -> bytes:
    out = bytearray()
    _nbt_write_tag(out, TAG_COMPOUND, "", root_fields)
    return bytes(out)


# ---- Section Palette Unpacking (Minecraft 1.16+ non-spanning bit packing) ----

def unpack_section_indices(data_longs: Optional[Tuple[int, ...]], palette_len: int, count: int, min_bits: int) -> List[int]:
    if palette_len <= 1 or not data_longs:
        return [0] * count
    bits = max(min_bits, (palette_len - 1).bit_length())
    vals_per_long = 64 // bits
    mask = (1 << bits) - 1
    out = [0] * count
    idx = 0
    for word in data_longs:
        u = word & 0xFFFFFFFFFFFFFFFF
        for _ in range(vals_per_long):
            if idx >= count:
                return out
            v = u & mask
            out[idx] = v if v < palette_len else 0
            u >>= bits
            idx += 1
    return out


def pack_section_indices(indices: List[int], palette_len: int, min_bits: int) -> List[int]:
    bits = max(min_bits, max(1, (palette_len - 1).bit_length()))
    vals_per_long = 64 // bits
    longs: List[int] = []
    for i in range(0, len(indices), vals_per_long):
        word = 0
        chunk = indices[i : i + vals_per_long]
        for j, v in enumerate(chunk):
            word |= (v & ((1 << bits) - 1)) << (j * bits)
        if word >= (1 << 63):
            word -= (1 << 64)
        longs.append(word)
    return longs


def format_voxelmap_blockstate(entry: Dict[str, Any]) -> str:
    """Formats an Anvil palette entry as VoxelMap's canonical ASCII key string."""
    name = str(entry.get("Name", "minecraft:air"))
    if name in ("minecraft:cave_air", "minecraft:void_air"):
        name = "minecraft:air"
    elif name == "minecraft:grass":
        # VoxelMap 1.20.1 BlockStateParser modernStateString compatibility
        name = "minecraft:short_grass"
    # Ensure strict 7-bit ASCII
    name = name.encode("ascii", errors="ignore").decode("ascii")
    props = entry.get("Properties")
    if isinstance(props, dict) and props:
        pairs = []
        for k in sorted(props.keys()):
            ak = str(k).encode("ascii", errors="ignore").decode("ascii")
            av = str(props[k]).encode("ascii", errors="ignore").decode("ascii")
            if ak and av:
                pairs.append(f"{ak}={av}")
        if pairs:
            return f"Block{{{name}}}[{','.join(pairs)}]"
    return f"Block{{{name}}}"


def sanitize_biome_id(biome: str) -> str:
    s = str(biome or "minecraft:plains").strip()
    if ":" not in s:
        s = "minecraft:" + s
    return s.encode("ascii", errors="ignore").decode("ascii") or "minecraft:plains"


# ---- Block Color Table for Zero-Void LOD Preview PNGs ----

def block_rgb_color(block_name: str, biome_name: str) -> Tuple[int, int, int]:
    short = block_name.split(":", 1)[-1]
    if short in ("water", "bubble_column", "kelp", "kelp_plant", "seagrass", "tall_seagrass"):
        return (44, 98, 178)
    if short in ("ice", "packed_ice", "blue_ice", "frosted_ice"):
        return (155, 204, 240)
    if short in ("grass_block", "moss_block"):
        if "desert" in biome_name or "savanna" in biome_name:
            return (164, 172, 92)
        if "taiga" in biome_name or "snow" in biome_name:
            return (104, 148, 108)
        return (112, 168, 78)
    if "leaves" in short:
        if "spruce" in short:
            return (64, 106, 68)
        if "birch" in short:
            return (118, 158, 78)
        if "cherry" in short:
            return (228, 162, 188)
        return (76, 134, 58)
    if short in ("sand", "sandstone", "smooth_sandstone", "cut_sandstone"):
        return (218, 206, 156)
    if "snow" in short or short == "calcite" or short == "white_concrete":
        return (234, 238, 242)
    if "deepslate" in short or "basalt" in short or "blackstone" in short or "gray_concrete" in short or "black_concrete" in short:
        return (72, 76, 84)
    if "stone" in short or "andesite" in short or "diorite" in short or "cobblestone" in short or "tuff" in short or "gravel" in short:
        return (138, 142, 148)
    if "dirt" in short or "podzol" in short or "mud" in short or "farmland" in short:
        return (134, 102, 74)
    if "planks" in short or "log" in short or "wood" in short or "stripped_" in short:
        return (148, 114, 72)
    if "brick" in short or "terracotta" in short or "granite" in short:
        return (166, 102, 82)
    if "copper" in short:
        return (110, 166, 142) if ("oxidized" in short or "weathered" in short) else (188, 120, 86)
    if "iron" in short or "quartz" in short or "light_gray" in short:
        return (196, 200, 206)
    if "glass" in short:
        return (162, 202, 218)
    if "rail" in short or block_name.startswith("mtr:"):
        return (112, 120, 130)
    if "lava" in short or "magma" in short:
        return (226, 98, 32)
    if "red_" in short:
        return (176, 62, 58)
    if "blue_" in short or "cyan_" in short:
        return (66, 116, 178)
    if "yellow_" in short or "gold" in short or "ochre" in short:
        return (214, 186, 86)
    if "green_" in short or "lime_" in short:
        return (94, 152, 72)
    return (142, 146, 150)


# ---- VoxelMap v4 Region Builder ----

class VoxelMapRegionBuilder:
    """Accumulates up to 16x16 chunks (256x256 blocks) into a VoxelMap v4 planar archive."""

    def __init__(self, rx: int, rz: int):
        self.rx = rx
        self.rz = rz
        self.data = bytearray(EXPECTED_DATA_LEN)
        self.block_palette: Dict[str, int] = {}
        self.biome_palette: Dict[str, int] = {}
        self.has_any_chunk = False
        # 256x256 top-down RGB preview buffer for L0..L4 LOD generation (RGBA)
        self.preview_rgba = bytearray(REGION_CELLS * 4)
        self.surface_heights = [UNEXPLORED_HEIGHT] * REGION_CELLS

        # Initialize height planes to unexplored/absent defaults
        unexp_hi = (UNEXPLORED_HEIGHT >> 8) & 0xFF
        unexp_lo = UNEXPLORED_HEIGHT & 0xFF
        min_hi = (MIN_BUILD_Y >> 8) & 0xFF
        min_lo = MIN_BUILD_Y & 0xFF

        self._fill_plane_i16(P_HEIGHT, unexp_hi, unexp_lo)
        self._fill_plane_i16(P_OCEAN_HEIGHT, min_hi, min_lo)
        self._fill_plane_i16(P_TRANS_HEIGHT, min_hi, min_lo)
        self._fill_plane_i16(P_FOLIAGE_HEIGHT, min_hi, min_lo)

    def _fill_plane_i16(self, layer: int, hi: int, lo: int) -> None:
        o0 = layer * REGION_CELLS
        o1 = (layer + 1) * REGION_CELLS
        self.data[o0 : o0 + REGION_CELLS] = bytes([hi]) * REGION_CELLS
        self.data[o1 : o1 + REGION_CELLS] = bytes([lo]) * REGION_CELLS

    def _block_id(self, state_str: str) -> int:
        if not state_str or state_str == "Block{minecraft:air}":
            return 0
        existing = self.block_palette.get(state_str)
        if existing is not None:
            return existing
        new_id = len(self.block_palette) + 1
        if new_id > 65535:
            return 0
        self.block_palette[state_str] = new_id
        return new_id

    def _biome_id(self, biome_str: str) -> int:
        s = sanitize_biome_id(biome_str)
        existing = self.biome_palette.get(s)
        if existing is not None:
            return existing
        new_id = len(self.biome_palette) + 1
        if new_id > 65535:
            return 0
        self.biome_palette[s] = new_id
        return new_id

    def _set_i16(self, layer: int, cell: int, val: int) -> None:
        val = max(-32768, min(32767, val))
        self.data[layer * REGION_CELLS + cell] = (val >> 8) & 0xFF
        self.data[(layer + 1) * REGION_CELLS + cell] = val & 0xFF

    def _set_u16(self, layer: int, cell: int, val: int) -> None:
        val = max(0, min(65535, val))
        self.data[layer * REGION_CELLS + cell] = (val >> 8) & 0xFF
        self.data[(layer + 1) * REGION_CELLS + cell] = val & 0xFF

    def _set_u8(self, layer: int, cell: int, val: int) -> None:
        self.data[layer * REGION_CELLS + cell] = val & 0xFF

    def ingest_chunk(self, chunk_nbt: Dict[str, Any], local_cx: int, local_cz: int) -> None:
        status = str(chunk_nbt.get("Status", ""))
        if status not in ("minecraft:full", "full"):
            return
        sections_raw = chunk_nbt.get("sections")
        if not isinstance(sections_raw, list) or not sections_raw:
            return

        # Unpack non-empty sections keyed by section Y
        sections: Dict[int, Tuple[List[Dict[str, Any]], List[int], List[str], List[int]]] = {}
        min_sy = 999
        max_sy = -999
        for sec in sections_raw:
            if not isinstance(sec, dict) or "Y" not in sec:
                continue
            sy = int(sec["Y"])
            bs = sec.get("block_states")
            if not isinstance(bs, dict):
                continue
            palette = bs.get("palette")
            if not isinstance(palette, list) or not palette:
                continue
            # Check if entire section is pure air
            if len(palette) == 1 and is_air(str(palette[0].get("Name", ""))):
                continue
            b_idx = unpack_section_indices(bs.get("data"), len(palette), 4096, 4)
            biomes_sec = sec.get("biomes")
            if isinstance(biomes_sec, dict) and isinstance(biomes_sec.get("palette"), list) and biomes_sec["palette"]:
                bio_pal = [sanitize_biome_id(b) for b in biomes_sec["palette"]]
                bio_idx = unpack_section_indices(biomes_sec.get("data"), len(bio_pal), 64, 1)
            else:
                bio_pal = ["minecraft:plains"]
                bio_idx = [0] * 64
            sections[sy] = (palette, b_idx, bio_pal, bio_idx)
            if sy < min_sy:
                min_sy = sy
            if sy > max_sy:
                max_sy = sy

        if not sections:
            return

        self.has_any_chunk = True
        base_x = local_cx * 16
        base_z = local_cz * 16
        sorted_sys = sorted(sections.keys(), reverse=True)
        min_y = min_sy * 16

        # Pre-format palette strings & boolean flags per section for fast scanning
        sec_cache: Dict[int, Tuple[List[str], List[str], List[bool], List[bool], List[bool], List[int], List[str], List[int]]] = {}
        for sy, (pal, b_idx, bio_pal, bio_idx) in sections.items():
            names = [str(e.get("Name", "minecraft:air")) for e in pal]
            formatted = [format_voxelmap_blockstate(e) for e in pal]
            air_flags = [is_air(n) for n in names]
            fol_flags = [is_foliage(n) for n in names]
            trans_flags = [is_sky_transparent(n) for n in names]
            sec_cache[sy] = (names, formatted, air_flags, fol_flags, trans_flags, b_idx, bio_pal, bio_idx)

        def sample_block(lx: int, y: int, lz: int) -> Tuple[str, str, str]:
            sy = y >> 4
            sc = sec_cache.get(sy)
            if sc is None:
                return ("minecraft:air", "Block{minecraft:air}", "minecraft:plains")
            names, formatted, _af, _ff, _tf, b_idx, bio_pal, bio_idx = sc
            ly = y & 15
            pi = b_idx[(ly << 8) | (lz << 4) | lx]
            bi = bio_idx[((ly >> 2) << 4) | ((lz >> 2) << 2) | (lx >> 2)]
            return (names[pi], formatted[pi], bio_pal[bi])

        for lz in range(16):
            rz_px = base_z + lz
            lz_shift = lz << 4
            b_lz = (lz >> 2) << 2
            for lx in range(16):
                rx_px = base_x + lx
                cell = rx_px + rz_px * REGION_WIDTH
                col_xz = lz_shift | lx
                b_xz = b_lz | (lx >> 2)

                surface_y: Optional[int] = None
                surface_name = "minecraft:air"
                surface_fmt = "Block{minecraft:air}"
                surface_biome = "minecraft:plains"

                trans_y: Optional[int] = None
                trans_fmt = ""
                foliage_y: Optional[int] = None
                foliage_fmt = ""

                # Top-down scan from highest populated section
                for sy in sorted_sys:
                    names, formatted, air_flags, fol_flags, trans_flags, b_idx, bio_pal, bio_idx = sec_cache[sy]
                    y_base = sy * 16
                    for ly in range(15, -1, -1):
                        y = y_base + ly
                        pi = b_idx[(ly << 8) | col_xz]
                        if air_flags[pi]:
                            # Rule R4: cap transparent sky descent so deep glass-roofed shafts never leak
                            if trans_y is not None and (trans_y - y) >= MAX_TRANSPARENT_DROP:
                                surface_y = trans_y
                                surface_name = "minecraft:glass"
                                surface_fmt = trans_fmt
                                bi = bio_idx[((ly >> 2) << 4) | b_xz]
                                surface_biome = bio_pal[bi]
                                trans_y = None
                                trans_fmt = ""
                                break
                            continue

                        if fol_flags[pi]:
                            if foliage_y is None:
                                foliage_y = y
                                foliage_fmt = formatted[pi]
                            continue

                        if trans_flags[pi]:
                            if trans_y is None:
                                trans_y = y
                                trans_fmt = formatted[pi]
                            continue

                        # Hit first opaque / water / ice / leaves block from the sky -> STOP!
                        surface_y = y
                        surface_name = names[pi]
                        surface_fmt = formatted[pi]
                        bi = bio_idx[((ly >> 2) << 4) | b_xz]
                        surface_biome = bio_pal[bi]
                        break
                    if surface_y is not None:
                        break

                if surface_y is None:
                    if trans_y is not None:
                        surface_y = trans_y
                        surface_name = "minecraft:glass"
                        surface_fmt = trans_fmt
                        trans_y = None
                        trans_fmt = ""
                    else:
                        continue

                # Surface plane (v4 stores blockY + 1)
                surf_h = surface_y + 1
                self.surface_heights[cell] = surf_h
                self._set_i16(P_HEIGHT, cell, surf_h)
                self._set_u16(P_BLOCK, cell, self._block_id(surface_fmt))
                surf_light = 0xFE if surface_name in EMISSIVE_BLOCKS else 0xF0
                self._set_u8(P_LIGHT, cell, surf_light)
                self._set_u16(P_BIOME, cell, self._biome_id(surface_biome))

                # Transparent overlay above surface
                if trans_y is not None and trans_y > surface_y:
                    self._set_i16(P_TRANS_HEIGHT, cell, trans_y + 1)
                    self._set_u16(P_TRANS_BLOCK, cell, self._block_id(trans_fmt))
                    self._set_u8(P_TRANS_LIGHT, cell, 0xF0)

                # Foliage overlay immediately above surface
                if foliage_y is not None and foliage_y > surface_y:
                    self._set_i16(P_FOLIAGE_HEIGHT, cell, foliage_y + 1)
                    self._set_u16(P_FOLIAGE_BLOCK, cell, self._block_id(foliage_fmt))
                    self._set_u8(P_FOLIAGE_LIGHT, cell, 0xF0)

                # Ocean floor (ONLY when surface is open water/ice) — STRICT Rule R3 Anti-X-Ray!
                ocean_rgb: Optional[Tuple[int, int, int]] = None
                if is_surface_water_or_ice(surface_name):
                    for oy in range(surface_y - 1, max(min_y - 1, surface_y - 48), -1):
                        oname, ofmt, obiome = sample_block(lx, oy, lz)
                        if is_water_column_passable(oname) or oname in ICE_BLOCKS:
                            continue
                        # Rule R3: STOP IMMEDIATELY on ANY non-water block (solid, glass, stained glass, barrier, OR air pocket!)
                        if is_air(oname):
                            # Air pocket under water/ice cap: do NOT pierce below!
                            break
                        self._set_i16(P_OCEAN_HEIGHT, cell, oy + 1)
                        self._set_u16(P_OCEAN_BLOCK, cell, self._block_id(ofmt))
                        self._set_u8(P_OCEAN_LIGHT, cell, 0xB0)
                        ocean_rgb = block_rgb_color(oname, obiome)
                        break

                # Compute preview RGBA pixel for LOD pyramid
                r, g, b = block_rgb_color(surface_name, surface_biome)
                if ocean_rgb is not None:
                    # Subtle water tint blend over shallow floor
                    r = int(r * 0.65 + ocean_rgb[0] * 0.35)
                    g = int(g * 0.65 + ocean_rgb[1] * 0.35)
                    b = int(b * 0.65 + ocean_rgb[2] * 0.35)
                p = cell * 4
                self.preview_rgba[p] = r
                self.preview_rgba[p + 1] = g
                self.preview_rgba[p + 2] = b
                self.preview_rgba[p + 3] = 255

    def apply_preview_slope_shading(self) -> None:
        """Adds gentle north-south height slope shading to the 256x256 preview buffer."""
        for z in range(REGION_WIDTH):
            for x in range(REGION_WIDTH):
                cell = x + z * REGION_WIDTH
                h = self.surface_heights[cell]
                if h == UNEXPLORED_HEIGHT:
                    continue
                p = cell * 4
                if self.preview_rgba[p + 3] == 0:
                    continue
                north_h = self.surface_heights[cell - REGION_WIDTH] if z > 0 else h
                if north_h == UNEXPLORED_HEIGHT:
                    north_h = h
                dh = max(-4, min(4, h - north_h))
                factor = 1.0 + dh * 0.045
                self.preview_rgba[p] = max(0, min(255, int(self.preview_rgba[p] * factor)))
                self.preview_rgba[p + 1] = max(0, min(255, int(self.preview_rgba[p + 1] * factor)))
                self.preview_rgba[p + 2] = max(0, min(255, int(self.preview_rgba[p + 2] * factor)))

    def downsample_32x32(self) -> bytearray:
        """Downsamples this 256x256 region preview to a 32x32 RGBA patch for WorldMapLod L0."""
        patch = bytearray(32 * 32 * 4)
        for ty in range(32):
            for tx in range(32):
                rs = gs = bs = cnt = 0
                for dy in range(8):
                    row = (ty * 8 + dy) * REGION_WIDTH
                    for dx in range(8):
                        p = (row + tx * 8 + dx) * 4
                        if self.preview_rgba[p + 3] > 0:
                            rs += self.preview_rgba[p]
                            gs += self.preview_rgba[p + 1]
                            bs += self.preview_rgba[p + 2]
                            cnt += 1
                if cnt > 0:
                    op = (ty * 32 + tx) * 4
                    patch[op] = rs // cnt
                    patch[op + 1] = gs // cnt
                    patch[op + 2] = bs // cnt
                    patch[op + 3] = 255
        return patch

    def to_zip_bytes(self) -> bytes:
        """Serializes this region as a canonical VoxelMap v4 ZIP ('data', 'key', 'biomes', 'control')."""
        buf = io.BytesIO()
        key_lines = [f"{bid} {state}\r\n" for state, bid in sorted(self.block_palette.items(), key=lambda kv: kv[1])]
        biome_lines = [f"{bid} {bio}\r\n" for bio, bid in sorted(self.biome_palette.items(), key=lambda kv: kv[1])]
        control_bytes = f"version:{DATA_VERSION}\r\n".encode("ascii")

        with zipfile.ZipFile(buf, mode="w", compression=zipfile.ZIP_DEFLATED, compresslevel=6) as zf:
            # Canonical order required by CachedRegion / ComparisonCachedRegion
            zf.writestr("data", bytes(self.data))
            zf.writestr("key", "".join(key_lines).encode("ascii"))
            zf.writestr("biomes", "".join(biome_lines).encode("ascii"))
            zf.writestr("control", control_bytes)
        return buf.getvalue()


# ---- Minimal Pure-Stdlib PNG Encoder Fallback ----

def encode_rgba_png(width: int, height: int, rgba: bytes) -> bytes:
    if Image is not None:
        img = Image.frombytes("RGBA", (width, height), rgba)
        out = io.BytesIO()
        img.save(out, format="PNG", optimize=True)
        return out.getvalue()

    def chunk(tag: bytes, payload: bytes) -> bytes:
        crc = zlib.crc32(tag + payload) & 0xFFFFFFFF
        return struct.pack(">I", len(payload)) + tag + payload + struct.pack(">I", crc)

    raw_rows = bytearray()
    stride = width * 4
    for y in range(height):
        raw_rows.append(0)
        raw_rows.extend(rgba[y * stride : (y + 1) * stride])
    ihdr = struct.pack(">IIBBBBB", width, height, 8, 6, 0, 0, 0)
    return (
        b"\x89PNG\r\n\x1a\n"
        + chunk(b"IHDR", ihdr)
        + chunk(b"IDAT", zlib.compress(bytes(raw_rows), 6))
        + chunk(b"IEND", b"")
    )


def downsample_2x2_tile(src_256: bytearray) -> bytearray:
    """Downsamples a 256x256 RGBA tile to 128x128 RGBA using alpha-weighted 2x2 box averaging."""
    dst = bytearray(128 * 128 * 4)
    for y in range(128):
        for x in range(128):
            rs = gs = bs = cnt = 0
            for dy in (0, 1):
                row = (y * 2 + dy) * 256
                for dx in (0, 1):
                    p = (row + x * 2 + dx) * 4
                    if src_256[p + 3] > 0:
                        rs += src_256[p]
                        gs += src_256[p + 1]
                        bs += src_256[p + 2]
                        cnt += 1
            if cnt > 0:
                op = (y * 128 + x) * 4
                dst[op] = rs // cnt
                dst[op + 1] = gs // cnt
                dst[op + 2] = bs // cnt
                dst[op + 3] = 255
    return dst


def blit_rgba(dst: bytearray, dst_w: int, src: bytearray, src_w: int, src_h: int, ox: int, oy: int) -> None:
    row_bytes = src_w * 4
    for y in range(src_h):
        so = y * row_bytes
        do = ((oy + y) * dst_w + ox) * 4
        dst[do : do + row_bytes] = src[so : so + row_bytes]


# ---- .mca Region File Parser ----

def iter_mca_chunks(mca_path: Path) -> Iterable[Tuple[int, int, Dict[str, Any]]]:
    """Yields (local_cx_0_31, local_cz_0_31, parsed_chunk_dict) strictly read-only."""
    data = mca_path.read_bytes()
    if len(data) < 8192:
        return
    for local_cz in range(32):
        for local_cx in range(32):
            idx = local_cx + local_cz * 32
            loc = struct.unpack_from(">I", data, idx * 4)[0]
            sector_offset = loc >> 8
            sector_count = loc & 0xFF
            if sector_offset < 2 or sector_count == 0:
                continue
            byte_off = sector_offset * 4096
            if byte_off + 5 > len(data):
                continue
            length = struct.unpack_from(">I", data, byte_off)[0]
            compression = data[byte_off + 4]
            if length <= 1 or byte_off + 4 + length > len(data):
                continue
            compressed = data[byte_off + 5 : byte_off + 4 + length]
            try:
                if compression == 2:
                    raw = zlib.decompress(compressed)
                elif compression == 1:
                    raw = zlib.decompress(compressed, 16 + zlib.MAX_WBITS)
                elif compression == 3:
                    raw = compressed
                else:
                    continue
                parsed = parse_chunk_surface_nbt(raw)
                if parsed is not None:
                    yield (local_cx, local_cz, parsed)
            except Exception:
                continue


def parse_mca_coords(mca_path: Path) -> Optional[Tuple[int, int]]:
    parts = mca_path.name.split(".")
    if len(parts) != 4 or parts[0] != "r" or parts[3] != "mca":
        return None
    try:
        return (int(parts[1]), int(parts[2]))
    except ValueError:
        return None


def _bake_single_mca_worker(task: Tuple[str, str]) -> List[Tuple[Dict[str, Any], int, int, bytes]]:
    """Worker process entry: bakes 1 .mca (up to 4 VoxelMap regions) directly to out_dir/regions/."""
    mca_path_str, out_dir_str = task
    mca_path = Path(mca_path_str)
    out_dir = Path(out_dir_str)
    coords = parse_mca_coords(mca_path)
    if coords is None:
        return []
    mx, mz = coords
    quads = {
        (qx, qz): VoxelMapRegionBuilder(mx * 2 + qx, mz * 2 + qz)
        for qx in (0, 1)
        for qz in (0, 1)
    }
    for local_cx, local_cz, chunk_nbt in iter_mca_chunks(mca_path):
        qx = local_cx >> 4
        qz = local_cz >> 4
        quads[(qx, qz)].ingest_chunk(chunk_nbt, local_cx & 15, local_cz & 15)

    results: List[Tuple[Dict[str, Any], int, int, bytes]] = []
    for builder in quads.values():
        if not builder.has_any_chunk:
            continue
        builder.apply_preview_slope_shading()
        zip_bytes = builder.to_zip_bytes()
        sha = hashlib.sha256(zip_bytes).hexdigest()
        rel_key = f"regions/{builder.rx},{builder.rz}.zip"
        dst = out_dir / rel_key
        tmp_dst = out_dir / f"regions/.{builder.rx},{builder.rz}.zip.tmp"
        tmp_dst.write_bytes(zip_bytes)
        os.replace(tmp_dst, dst)
        meta = {
            "rx": builder.rx,
            "rz": builder.rz,
            "sha256": sha,
            "size": len(zip_bytes),
            "blob_key": rel_key,
        }
        results.append((meta, builder.rx, builder.rz, bytes(builder.downsample_32x32())))
    return results


def bake_world(
    region_dir: Path,
    out_dir: Path,
    world_name: str = "world2",
    max_mca: int = 0,
    write_all_lods: bool = False,
    workers: int = 1,
) -> Dict[str, Any]:
    """Bakes surface-only VoxelMap v4 tiles, L2..L4 LOD PNGs, and region_manifest.json."""
    t0 = time.monotonic()
    regions_out = out_dir / "regions"
    regions_out.mkdir(parents=True, exist_ok=True)

    mca_files = sorted(region_dir.glob("r.*.*.mca"))
    if max_mca > 0:
        mca_files = mca_files[:max_mca]

    manifest_regions: List[Dict[str, Any]] = []
    # L0 tiles (each 256x256 RGBA, covering 8x8 VoxelMap regions; each region is 32x32)
    l0_tiles: Dict[Tuple[int, int], bytearray] = {}

    tasks = [(str(p), str(out_dir)) for p in mca_files]
    total_mca = len(tasks)
    done_mca = 0

    def ingest_results(batch: List[Tuple[Dict[str, Any], int, int, bytes]]) -> None:
        for meta, rx, rz, patch32 in batch:
            manifest_regions.append(meta)
            tx = math.floor(rx / 8)
            tz = math.floor(rz / 8)
            tile_buf = l0_tiles.get((tx, tz))
            if tile_buf is None:
                tile_buf = bytearray(256 * 256 * 4)
                l0_tiles[(tx, tz)] = tile_buf
            ox = (rx - tx * 8) * 32
            oy = (rz - tz * 8) * 32
            blit_rgba(tile_buf, 256, bytearray(patch32), 32, 32, ox, oy)

    worker_count = max(1, int(workers))
    if worker_count > 1 and total_mca > 1:
        with multiprocessing.Pool(processes=worker_count) as pool:
            for batch in pool.imap_unordered(_bake_single_mca_worker, tasks, chunksize=4):
                ingest_results(batch)
                done_mca += 1
                if total_mca >= 100 and (done_mca % 100 == 0 or done_mca == total_mca):
                    print(f"[bake] {done_mca}/{total_mca} .mca ({len(manifest_regions)} regions, {time.monotonic() - t0:.1f}s)", flush=True)
    else:
        for task in tasks:
            ingest_results(_bake_single_mca_worker(task))
            done_mca += 1
            if total_mca >= 100 and (done_mca % 100 == 0 or done_mca == total_mca):
                print(f"[bake] {done_mca}/{total_mca} .mca ({len(manifest_regions)} regions, {time.monotonic() - t0:.1f}s)", flush=True)

    # Build pyramid L0 -> L1 -> L2 -> L3 -> L4
    pyramid: Dict[int, Dict[Tuple[int, int], bytearray]] = {0: l0_tiles}
    for level in range(1, 5):
        parent_map: Dict[Tuple[int, int], bytearray] = {}
        for (cx, cz), child_buf in pyramid[level - 1].items():
            px = math.floor(cx / 2)
            pz = math.floor(cz / 2)
            pbuf = parent_map.get((px, pz))
            if pbuf is None:
                pbuf = bytearray(256 * 256 * 4)
                parent_map[(px, pz)] = pbuf
            ox = (cx - px * 2) * 128
            oy = (cz - pz * 2) * 128
            blit_rgba(pbuf, 256, downsample_2x2_tile(child_buf), 128, 128, ox, oy)
        pyramid[level] = parent_map

    emit_levels = [0, 1, 2, 3, 4] if write_all_lods else [2, 3, 4]
    manifest_lods: List[Dict[str, Any]] = []
    for level in emit_levels:
        lvl_dir = out_dir / "lod" / f"L{level}"
        lvl_dir.mkdir(parents=True, exist_ok=True)
        for (tx, tz), rgba_buf in sorted(pyramid[level].items()):
            png_bytes = encode_rgba_png(256, 256, bytes(rgba_buf))
            sha = hashlib.sha256(png_bytes).hexdigest()
            rel_path = f"lod/L{level}/{tx},{tz}.png"
            (out_dir / rel_path).write_bytes(png_bytes)
            manifest_lods.append({
                "level": level,
                "tx": tx,
                "tz": tz,
                "path": rel_path,
                "blob_key": rel_path,
                "sha256": sha,
                "size": len(png_bytes),
            })

    manifest_regions.sort(key=lambda r: (r["rx"], r["rz"]))
    body_for_hash = json.dumps({"regions": manifest_regions, "lods": manifest_lods}, sort_keys=True).encode("utf-8")
    manifest_hash = hashlib.sha256(body_for_hash).hexdigest()
    manifest = {
        "version": 1,
        "world": world_name,
        "generated_at_utc": datetime.datetime.now(datetime.timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
        "manifest_hash": manifest_hash,
        "region_count": len(manifest_regions),
        "lod_count": len(manifest_lods),
        "regions": manifest_regions,
        "lods": manifest_lods,
    }
    (out_dir / "region_manifest.json").write_text(
        json.dumps(manifest, ensure_ascii=False, indent=2),
        encoding="utf-8",
    )
    return manifest


# ---- Built-in Self-Test (Verifies VoxelMap v4 Format, LOD Pyramid, and Rule R3 Anti-X-Ray) ----

def _build_synthetic_chunk_nbt(cx: int, cz: int) -> bytes:
    """
    Creates a valid 1.20.1 chunk with:
      - Normal grass surface at y=64 (lx in 0..7)
      - Ocean surface (water at y=62..64) over an UNDERWATER GLASS TUNNEL (lx in 8..15):
          * y=64,63,62: minecraft:water
          * y=61: minecraft:glass (tunnel roof)
          * y=60,59: minecraft:cave_air (tunnel air interior — MUST NOT LEAK!)
          * y=58: minecraft:diamond_block (secret underground base floor — MUST NOT LEAK!)
          * y=57: minecraft:stone
    """
    palette_entries = [
        {"Name": (TAG_STRING, "minecraft:air")},
        {"Name": (TAG_STRING, "minecraft:grass_block"), "Properties": (TAG_COMPOUND, {"snowy": (TAG_STRING, "false")})},
        {"Name": (TAG_STRING, "minecraft:grass")},
        {"Name": (TAG_STRING, "minecraft:water"), "Properties": (TAG_COMPOUND, {"level": (TAG_STRING, "0")})},
        {"Name": (TAG_STRING, "minecraft:glass")},
        {"Name": (TAG_STRING, "minecraft:cave_air")},
        {"Name": (TAG_STRING, "minecraft:diamond_block")},
        {"Name": (TAG_STRING, "minecraft:stone")},
    ]
    # Section Y=3 covers y=48..63, Section Y=4 covers y=64..79
    sec3 = [0] * 4096
    sec4 = [0] * 4096
    for lz in range(16):
        for lx in range(16):
            if lx < 8:
                # Grass at y=64 (sec4 ly=0), tall/short grass at y=65 (sec4 ly=1), stone below
                sec4[(0 << 8) | (lz << 4) | lx] = 1  # grass_block
                sec4[(1 << 8) | (lz << 4) | lx] = 2  # grass (should normalize to short_grass)
                sec3[(15 << 8) | (lz << 4) | lx] = 7  # stone
            else:
                # Underwater glass tunnel column!
                sec4[(0 << 8) | (lz << 4) | lx] = 3  # water y=64
                sec3[(15 << 8) | (lz << 4) | lx] = 3  # water y=63
                sec3[(14 << 8) | (lz << 4) | lx] = 3  # water y=62
                sec3[(13 << 8) | (lz << 4) | lx] = 4  # glass roof y=61
                sec3[(12 << 8) | (lz << 4) | lx] = 5  # cave_air y=60
                sec3[(11 << 8) | (lz << 4) | lx] = 5  # cave_air y=59
                sec3[(10 << 8) | (lz << 4) | lx] = 6  # diamond_block y=58 (MUST NEVER APPEAR!)
                sec3[(9 << 8) | (lz << 4) | lx] = 7  # stone y=57

    def make_section(sy: int, indices: List[int]) -> Dict[str, Tuple[int, Any]]:
        packed = pack_section_indices(indices, len(palette_entries), 4)
        return {
            "Y": (TAG_BYTE, sy),
            "block_states": (TAG_COMPOUND, {
                "palette": (TAG_LIST, (TAG_COMPOUND, palette_entries)),
                "data": (TAG_LONG_ARRAY, packed),
            }),
            "biomes": (TAG_COMPOUND, {
                "palette": (TAG_LIST, (TAG_STRING, ["minecraft:plains"])),
            }),
        }

    root = {
        "Status": (TAG_STRING, "minecraft:full"),
        "xPos": (TAG_INT, cx),
        "zPos": (TAG_INT, cz),
        "sections": (TAG_LIST, (TAG_COMPOUND, [make_section(3, sec3), make_section(4, sec4)])),
    }
    return encode_nbt_compound(root)


def run_self_test() -> int:
    with tempfile.TemporaryDirectory(prefix="frankrail_tile_test_") as tmp:
        tmp_path = Path(tmp)
        reg_dir = tmp_path / "region"
        out_dir = tmp_path / "out"
        reg_dir.mkdir()

        # Build a valid synthetic r.0.0.mca containing 1 chunk at (0, 0)
        chunk_raw = _build_synthetic_chunk_nbt(0, 0)
        chunk_comp = zlib.compress(chunk_raw)
        header = bytearray(8192)
        payload_len = len(chunk_comp) + 1
        sectors = (payload_len + 4 + 4095) // 4096
        struct.pack_into(">I", header, 0, (2 << 8) | sectors)
        chunk_sector = bytearray(sectors * 4096)
        struct.pack_into(">I", chunk_sector, 0, payload_len)
        chunk_sector[4] = 2  # zlib
        chunk_sector[5 : 5 + len(chunk_comp)] = chunk_comp
        (reg_dir / "r.0.0.mca").write_bytes(bytes(header) + bytes(chunk_sector))

        manifest = bake_world(reg_dir, out_dir, world_name="selftest")
        assert manifest["region_count"] == 1, f"Expected 1 region, got {manifest['region_count']}"
        assert manifest["lod_count"] == 3, f"Expected 3 LODs (L2..L4), got {manifest['lod_count']}"

        tile_path = out_dir / "regions" / "0,0.zip"
        assert tile_path.is_file(), "Missing regions/0,0.zip"
        with zipfile.ZipFile(tile_path, "r") as zf:
            names = zf.namelist()
            assert names == ["data", "key", "biomes", "control"], f"Unexpected ZIP entry order: {names}"
            data = zf.read("data")
            key_txt = zf.read("key").decode("ascii")
            biomes_txt = zf.read("biomes").decode("ascii")
            ctrl_txt = zf.read("control").decode("ascii")

        assert len(data) == EXPECTED_DATA_LEN, f"Data len mismatch: {len(data)} != {EXPECTED_DATA_LEN}"
        assert ctrl_txt == "version:4\r\n", f"Control mismatch: {ctrl_txt!r}"
        assert "cave_air" not in key_txt and "void_air" not in key_txt, f"Air variant leaked into key: {key_txt}"
        assert "minecraft:short_grass" in key_txt, f"Expected short_grass normalization in key: {key_txt}"
        assert "diamond_block" not in key_txt, f"Rule R3 VIOLATION: secret underwater tunnel floor leaked! key={key_txt}"
        assert "minecraft:glass" in key_txt, f"Expected underwater glass roof recorded as oceanFloor: {key_txt}"
        assert "1 minecraft:plains\r\n" in biomes_txt, f"Unexpected biomes: {biomes_txt!r}"

        # Verify column (lx=10, lz=0) recorded water surface at y=65 and glass oceanFloor at y=62 (61+1)
        cell = 10 + 0 * REGION_WIDTH
        surf_h = struct.unpack_from(">h", bytes([data[P_HEIGHT * REGION_CELLS + cell], data[(P_HEIGHT + 1) * REGION_CELLS + cell]]))[0]
        ocean_h = struct.unpack_from(">h", bytes([data[P_OCEAN_HEIGHT * REGION_CELLS + cell], data[(P_OCEAN_HEIGHT + 1) * REGION_CELLS + cell]]))[0]
        assert surf_h == 65, f"Expected surface height 65, got {surf_h}"
        assert ocean_h == 62, f"Expected Rule R3 glass oceanFloor height 62, got {ocean_h}"

        # Verify unexplored cell (lx=200, lz=200) has Short.MIN_VALUE sentinel (-32768)
        empty_cell = 200 + 200 * REGION_WIDTH
        empty_h = struct.unpack_from(">h", bytes([data[P_HEIGHT * REGION_CELLS + empty_cell], data[(P_HEIGHT + 1) * REGION_CELLS + empty_cell]]))[0]
        assert empty_h == UNEXPLORED_HEIGHT, f"Expected unexplored sentinel -32768, got {empty_h}"

        # Verify L2..L4 PNGs are valid 256x256 PNGs
        for lvl in (2, 3, 4):
            png_path = out_dir / "lod" / f"L{lvl}" / "0,0.png"
            assert png_path.is_file(), f"Missing {png_path}"
            png_bytes = png_path.read_bytes()
            assert png_bytes.startswith(b"\x89PNG\r\n\x1a\n"), f"Invalid PNG header for {png_path}"
            w, h = struct.unpack_from(">II", png_bytes, 16)
            assert (w, h) == (256, 256), f"Unexpected LOD dimensions: {(w, h)}"

        print(
            "SELF-TEST PASS: VoxelMap v4 (22 planes / 1,441,792 B, canonical ZIP order, ASCII key without cave_air, "
            "Rule R3 underwater glass anti-X-ray verified, L2..L4 256x256 PNGs + region_manifest.json OK)"
        )
    return 0


def main(argv: Optional[List[str]] = None) -> int:
    parser = argparse.ArgumentParser(description="Bake read-only VoxelMap v4 surface tiles and L2..L4 LODs from .mca regions.")
    parser.add_argument("--region-dir", type=Path, help="Path to world/region directory containing r.*.*.mca")
    parser.add_argument("--out-dir", type=Path, help="Output directory for regions/, lod/, and region_manifest.json")
    parser.add_argument("--world-name", default="world2", help="World name label stored in region_manifest.json")
    parser.add_argument("--max-mca", type=int, default=0, help="Optional limit on number of .mca files processed (0 = all)")
    parser.add_argument("--workers", type=int, default=1, help="Number of worker processes for parallel .mca baking")
    parser.add_argument("--all-lods", action="store_true", help="Emit L0..L4 instead of default bootstrap L2..L4")
    parser.add_argument("--self-test", action="store_true", help="Run built-in format & Rule R3 anti-X-ray self-test")
    args = parser.parse_args(argv)

    if args.self_test:
        return run_self_test()
    if not args.region_dir or not args.out_dir:
        parser.error("--region-dir and --out-dir are required unless --self-test is passed.")
    if not args.region_dir.is_dir():
        print(f"ERROR: region-dir does not exist: {args.region_dir}", file=sys.stderr)
        return 2

    manifest = bake_world(
        args.region_dir,
        args.out_dir,
        world_name=args.world_name,
        max_mca=args.max_mca,
        write_all_lods=args.all_lods,
        workers=args.workers,
    )
    print(
        f"Baked {manifest['region_count']} VoxelMap v4 regions and {manifest['lod_count']} LOD PNGs "
        f"(manifest_hash={manifest['manifest_hash'][:12]}) -> {args.out_dir}"
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
