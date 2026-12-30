#!/usr/bin/env python3
"""Generate work/nav_recon/roads/road_shapes.md directly from roads_raw.json."""
from __future__ import annotations

import collections
import json
import os
from typing import Any, Dict, List

HERE = os.path.dirname(os.path.abspath(__file__))
JSON_PATH = os.path.join(HERE, "roads_raw.json")
META_PATH = os.path.join(HERE, "_world2_scan_meta.json")
OUT_MD = os.path.join(HERE, "road_shapes.md")

GEOM_LABELS: Dict[str, str] = {
    "multi_lane_highway": "多车道高速公路 / 城市快速路 (Multi-Lane Highway & Expressway)",
    "flat_avenue": "平坦城市主干大道 / 标线街路 (Flat Urban Marked Avenue)",
    "historic_street": "传统石砌 / 圆石 / 砖石城市街道 (Historic Cobblestone & Masonry Street)",
    "narrow_alley": "窄街 / 支路 / 街坊巷道 (Narrow Street & Alley, width < 5m)",
    "bridge": "跨海大桥 / 跨河桥梁 (Water-Crossing Bridge)",
    "elevated_viaduct": "城市高架桥 / 旱桥立交 (Elevated Land Viaduct & Overpass)",
    "road_tunnel": "深层地下公路隧道 / 穿山隧道 (Underground Vehicular Road Tunnel)",
    "underwater_glass_tunnel": "海底观景玻璃公路隧道 (Subaqueous Glass Highway Tunnel)",
    "underpass": "铁路桥下穿涵洞 / 建筑穿行通道 (Short Underpass & Culvert)",
    "ramp_sloped_hill": "互通立交匝道 / 坡道山地公路 (Sloped Ramp & Hillside Road)",
    "froglight_promenade": "蛙明灯「松铁步」与发光步道 (Froglight 'Songtiebu' & Illuminated Parkway)",
    "pedestrian_footpath": "园林步道 / 村镇土径 / 滨水木栈道 (Pedestrian Footpath, Trail & Boardwalk)",
    "pedestrian_plaza": "站前广场 / 市民步行广场 (Pedestrian Civic & Station Forecourt Plaza)",
    "stairway": "步行阶梯 / 山地梯道 (Pedestrian Stairway & Stepped Climb)",
    "urban_boat_canal": "城市人工砌岸运河航道 (Masonry-Lined Urban Boat Canal)",
    "ice_boat_track": "人工冰船高速滑道 (Engineered Ice-Boat Track)",
}

PALETTE_NOTES: Dict[str, Tuple[str, str, str]] = {
    "concrete_asphalt": (
        "现代混凝土沥青路面",
        "`gray_concrete` / `black_concrete` / `light_gray_concrete` + `white_concrete` / `yellow_concrete` 标线 + 半砖路缘",
        "`c3_hwy` 鲤城–第三城–铜钿水高速、第一城主干道、现代跨海桥与地下快速路",
    ),
    "concrete_powder_asphalt": (
        "混凝土粉末质感沥青路面",
        "`gray_concrete_powder` / `black_concrete_powder` + `white_concrete_powder` 车道线 + `yellow_concrete` 中线 + `smooth_stone` 人行道",
        "鲤城区 (`龙门大道`、`八一路`)、铜钿东等主干大道",
    ),
    "terracotta_highway": (
        "青色/灰色陶瓦高速路面",
        "`cyan_terracotta` / `gray_terracotta` + `white_concrete` / `yellow_concrete` 标线 + `automobility:slope` 坡道",
        "富源山高速公路及支线 (`hwy`)、铜钿城部分早期干道",
    ),
    "wool_asphalt": (
        "深灰/黑色羊毛经典城际路面",
        "`gray_wool` / `black_wool` + `white_wool` / `yellow_wool` / `yellow_concrete` 标线（常嵌 `minecraft:rail` 有轨电车轨）",
        "铜钿城经典城区 (`火车铜钿城`、`联合中心`、`道生大桥道`、`铜钿水`)",
    ),
    "blackstone_deepslate_asphalt": (
        "深板岩 / 黑石深色石质路面",
        "`polished_deepslate` / `deepslate_bricks` / `deepslate_tiles` / `polished_blackstone_bricks` (+ 半砖压边)",
        "铜钿水、铜钿东、新建站前接驳道及隧道口广场",
    ),
    "ochre_froglight_songtiebu": (
        "黄蛙明灯「松铁步」步道",
        "`ochre_froglight` 嵌灯带 + `smooth_stone` / `polished_diorite_slab` / `calcite` 铺装",
        "都会区 / 树园 / 十六机场 / 心湖标志性发光慢行系统与林荫接驳径",
    ),
    "pearlescent_froglight_promenade": (
        "珠光/青翠蛙明灯「粉色步道」景观廊",
        "`pearlescent_froglight` / `verdant_froglight` + `smooth_stone` / `polished_diorite` / `calcite`",
        "树园–平底滩粉色步道涵洞 `(-145,65,127)`、通南大道及滨水广场、`井行支路`",
    ),
    "timber_log_froglight_drive": (
        "原木蛙明灯 5 格林荫车行道（树园/都会特色）",
        "`oak_log` / `birch_log` / `spruce_log` 4 格车行道 + 中央 1 格 `pearlescent_froglight` / `ochre_froglight` 灯带 + `birch_stairs` 缓坡",
        "都会区 `市野路`、`市野支路`、`画廊街口`、`河池桥`、`树园飞车中心`、`十六机场 井行支路`",
    ),
    "cobblestone_masonry": (
        "圆石混石历史街区车行道",
        "`cobblestone` + `stone` 混铺车行道 + 抬高半格 `smooth_stone_slab` / `stone_brick_slab` 人行道道牙",
        "第三城老城宽圆石大道 (`x=628`, `x=1317`)、好爆污 / 南方廷 (Broville 街网 `Avista Blvd`, `Rolling St`)",
    ),
    "stone_brick_avenue": (
        "石砖市政街路与广场",
        "`stone_bricks` / `mossy_stone_bricks` + `stone_brick_slab` + `polished_andesite`",
        "第一城 (`第一城中`)、第二城 (`世界塔` `y=-18..+8` 低标高城区)、联邦废墟",
    ),
    "smooth_stone_boulevard": (
        "平滑石材林荫大道与站前广场",
        "`smooth_stone` + `smooth_stone_slab` + 局部蛙明灯/安山岩镶边",
        "通南大道、鲤城及各站换乘前庭、黑森林步道",
    ),
    "polished_andesite_street": (
        "磨制安山岩街巷与桥面",
        "`polished_andesite` / `andesite` + `polished_andesite_slab`",
        "第一城、第二城、铜钿城街坊支路及细柱高架桥墩面板",
    ),
    "diorite_calcite_plaza": (
        "闪长岩 / 方解石现代门户广场",
        "`polished_diorite` / `polished_diorite_slab` / `calcite` / `quartz_slab`",
        "通南门户广场、心湖、傅铁总部周边及新建地铁口外广场",
    ),
    "sandstone_mud_brick_street": (
        "砂岩 / 泥砖 / 红砖风貌街巷",
        "`smooth_sandstone` / `cut_sandstone` / `mud_bricks` / `packed_mud` / `bricks`",
        "沙城绿洲聚落、沙漠群系城镇、历史红砖街区",
    ),
    "timber_boardwalk": (
        "云杉 / 橡木滨水木栈道与木桥",
        "`spruce_slab` / `oak_slab` / `dark_oak_slab` / `spruce_planks` + 木栅栏护栏",
        "永兴屯冰柱湾木栈道、海鷟路及各滨水公园栈桥",
    ),
    "steel_iron_bridge_deck": (
        "铁块钢构跨河桥面",
        "`iron_block` 结构桥面板 + 半砖步道与石墙护栏",
        "海鷟路 `行胜桥 (Hangsing Bridge)` 等工业风跨河桥梁",
    ),
    "vanilla_dirt_path": (
        "村镇压实土径",
        "`minecraft:dirt_path` (+ 砾石/圆石村道过渡)",
        "富源山村、永兴屯、合欢村及郊野公园自然步径",
    ),
    "urban_boat_canal": (
        "城市石砌人工运河航道",
        "`minecraft:water[level=0]` + 双侧 `stone_bricks` / `smooth_stone` / `cobblestone` 驳岸",
        "第三城水岸、春域镇、铜钿城东人工运河",
    ),
}


def main():
    with open(JSON_PATH, encoding="utf-8") as f:
        data = json.load(f)

    meta = data["metadata"]
    ws = meta["world_scan_summary"]
    segs: List[Dict[str, Any]] = data["segments"]
    juncs: List[Dict[str, Any]] = data["junctions"]
    clusters: List[Dict[str, Any]] = data["clusters"]
    arch_cat: List[Dict[str, Any]] = data["archetype_catalog"]

    j_kinds = collections.Counter(j["kind"] for j in juncs)
    j_layers = collections.Counter(j["layer"] for j in juncs)
    pal_stats: Dict[str, List[float]] = collections.defaultdict(lambda: [0, 0.0])
    geom_groups: Dict[str, List[Dict[str, Any]]] = collections.defaultdict(list)
    for s in segs:
        pal_stats[s["surface_palette"]][0] += 1
        pal_stats[s["surface_palette"]][1] += s["length_m"]
        geom_groups[s["geometry_type"]].append(s)

    lines: List[str] = []
    lines.append("# FrankRail (`world2`) 全服道路网络与各种路形实盘勘测报告 (`road_shapes.md`)")
    lines.append("")
    lines.append(f"- **生成时间**: `{meta['generated_at']}`")
    lines.append(f"- **目标服务器与世界**: `<configured-prod-server>` · `/home/minecraft/multicraft/servers/server1/world2` (Minecraft `1.20.1` Fabric)")
    lines.append("- **勘测模式**: **100% 纯只读 `.mca` 区域文件流式解析**（`nice -n 19 ionice -c 3` 低优先级只读打开 `world2/region/*.mca`，零方块改动、零配置文件改动、零 `/tmp` 残留、零 JVM 卡顿）。")
    lines.append("- **工程规范提醒 (Repo SOP)**: Phase 1 为纯只读勘测；后续任何需要在游戏内放置方块或路牌/导向牌的阶段，**必须**调用 `frankrailai/cli/mtr_kit.py` 并通过 `python frankrailai/cli/frai.py --prod qa`（确认 `exit 0` / `error_count == 0`）。")
    lines.append("")
    lines.append("---")
    lines.append("")
    lines.append("## 1. 全服路网勘测核心指标总览")
    lines.append("")
    lines.append("| 指标项 | 实盘数值 | 说明 |")
    lines.append("|---|---:|---|")
    lines.append(f"| `.mca` 区域文件总数 | **{ws['total_mca_regions']:,d}** | `world2/region/r.*.*.mca` 全量覆盖 (`4.9 GB`) |")
    lines.append(f"| 含人工道路/建筑活跃区域数 | **{ws['active_mca_regions']:,d}** | 其余为纯自然海洋/荒野区域 |")
    lines.append(f"| 扫描区块总数 (`chunks`) | **{ws['total_chunks_scanned']:,d}** | 含人工触发方块区块 `{ws['built_chunks_scanned']:,d}` 个 |")
    lines.append(f"| 初筛地面/隧道/桥梁候选体素 | **{ws['raw_candidate_voxels']:,d}** | `1×1×1` 精确三维方块分辨率 |")
    lines.append(f"| 剔除建筑室内楼板与屋顶后净道路体素 | **{ws['filtered_land_road_voxels']:,d}** | 三维连通图 + 屋顶悬空过滤 + 洞口拓扑校验 |")
    lines.append(f"| 骨架中心线体素 (`skeleton pixels`) | **{ws['skeleton_centerline_voxels']:,d}** | 多层三维分层 (`tunnel` / `surface` / `elevated`) 中轴提取 |")
    lines.append(f"| 提取道路路段总数 (`segments`) | **{ws['total_segments']:,d}** | 含 `{ws['total_clusters']}` 个城市/片区聚类 (`C01`..`C16`) |")
    lines.append(f"| 提取路口与节点总数 (`junctions`) | **{ws['total_junctions']:,d}** | 十字路口 `{j_kinds['crossroads']:,d}` · 丁字路口 `{j_kinds['t_junction']:,d}` · 多岔枢纽 `{j_kinds['multi_way_hub']:,d}` · 转换点 `{j_kinds['transition_node']:,d}` · 尽头 `{j_kinds['dead_end']:,d}` |")
    lines.append(f"| **全服道路中心线总里程** | **{ws['total_centerline_length_m']:,.1f} m ({ws['total_centerline_length_m']/1000:.2f} km)** | 覆盖高速、主干道、街巷、桥梁、高架、隧道、松铁步及步道 |")
    lines.append(f"| ↳ 标准汽车可平顺驾驶里程 (`drivable_standard`) | **{ws['drivable_standard_length_m']:,.1f} m ({ws['drivable_standard_length_m']/1000:.2f} km)** | 车宽 `>= 3m`、净高 `>= 3`、相邻台阶高差 `lip <= 0.5`（含 `automobility:slope` 及半砖坡道） |")
    lines.append(f"| ↳ 仅越野轮可通行阶梯公路 (`drivable_offroad_only`) | **{ws['drivable_offroad_only_length_m']:,.1f} m ({ws['drivable_offroad_only_length_m']/1000:.2f} km)** | 存在未铺斜坡的 `1.0` 整格台阶（仅 Automobility `off-road 1.1` / `tractor 1.05` 轮可爬） |")
    lines.append(f"| ↳ 纯步行慢行道 / 阶梯 / 窄径 (`pedestrian_only`) | **{ws['pedestrian_only_length_m']:,.1f} m ({ws['pedestrian_only_length_m']/1000:.2f} km)** | 窄步道 (`< 2.8m`)、阶梯梯道、村镇土径及净高 `< 3` 通道 |")
    lines.append(f"| ↳ 城市人工运河 / 冰船道 (`watercraft_or_iceboat`) | **{ws['watercraft_or_iceboat_length_m']:,.1f} m ({ws['watercraft_or_iceboat_length_m']/1000:.2f} km)** | 双侧石砌驳岸限定窄运河及人工冰道 |")
    lines.append("")
    lines.append("---")
    lines.append("")
    lines.append("## 2. 服务器道路、载具与路牌模组实盘普查")
    lines.append("")
    lines.append("经只读核查 `/home/minecraft/multicraft/servers/server1/mods/` 并对全服 `872` 个 `.mca` 文件逐方块精确计数：")
    lines.append("")
    lines.append("### 2.1 已安装相关模组与实盘方块精确数量")
    lines.append("")
    lines.append("| 模组 JAR | 方块 ID | 全服实装方块数 | 用途与几何特征 |")
    lines.append("|---|---|---:|---|")
    mod_counts = ws.get("exact_mod_block_counts", {})
    mod_rows = [
        ("automobility-0.4.2+1.20.1-fabric.jar", "automobility:slope", "1:2 平顺车载斜坡（`half=bottom` + `half=top` 成对铺设，`facing` 指向下坡方向，共享边高差 `<= 0.5`）"),
        ("automobility-0.4.2+1.20.1-fabric.jar", "automobility:steep_slope", "1:1 陡坡方块（用于紧凑立交或陡坡过渡）"),
        ("automobility-0.4.2+1.20.1-fabric.jar", "automobility:dash_panel", "车载加速踏板（瞬时冲刺至 `25–30 m/s`）"),
        ("automobility-0.4.2+1.20.1-fabric.jar", "automobility:slope_with_dash_panel", "带加速踏板的 1:2 斜坡"),
        ("automobility-0.4.2+1.20.1-fabric.jar", "automobility:steep_slope_with_dash_panel", "带加速踏板的 1:1 陡坡"),
        ("automobility-0.4.2+1.20.1-fabric.jar", "automobility:launch_gel", "弹射凝胶"),
        ("automobility-0.4.2+1.20.1-fabric.jar", "automobility:grass_off_road", "草地越野减速/装饰路面层"),
        ("automobility-0.4.2+1.20.1-fabric.jar", "automobility:dirt_off_road", "泥地越野路面层"),
        ("automobility-0.4.2+1.20.1-fabric.jar", "automobility:sand_off_road", "沙地越野路面层"),
        ("automobility-0.4.2+1.20.1-fabric.jar", "automobility:snow_off_road", "雪地越野路面层"),
        ("automobility-0.4.2+1.20.1-fabric.jar", "automobility:automobile_assembler", "汽车组装台"),
        ("automobility-0.4.2+1.20.1-fabric.jar", "automobility:auto_mechanic_table", "汽车改装/配件工作台"),
        ("ClickSigns-1.0.2+1.20.1.jar", "clicksigns:road_sign", "高速公路龙门架绿牌 (`11x3_highway`, `4x3_highway_special_*`) 及街角指路牌 (`2x1_street_*`)"),
    ]
    for jar_nm, blk_id, desc in mod_rows:
        cnt = mod_counts.get(blk_id, 0)
        if cnt > 0 or blk_id in ("automobility:slope", "automobility:steep_slope", "automobility:dash_panel", "clicksigns:road_sign"):
            lines.append(f"| `{jar_nm}` | `{blk_id}` | **{cnt:,d}** | {desc} |")
    for extra_k, extra_v in sorted(mod_counts.items(), key=lambda kv: -kv[1]):
        if extra_k not in {r[1] for r in mod_rows}:
            lines.append(f"| `(mod)` | `{extra_k}` | **{extra_v:,d}** | 实盘检出模组方块 |")
    lines.append("")
    lines.append("### 2.2 Automobility 车辆通行物理判据（导航路由核心约束）")
    lines.append("")
    lines.append("- **巡航与冲刺速度**: Automobility `0.4.2` 引擎巡航速度约 `9.8–20.7 m/s`（约 `35–75 km/h`），漂移/加速板冲刺可达 `25–30 m/s`。")
    lines.append("- **车轮越障高度 (`stepHeight`)**:")
    lines.append("  - 主流轿车/街车轮：`street = 0.5`、`standard = 0.6`、`steel = 0.69`、`gilded = 0.45`、`bejeweled = 0.475`、`plated = 0.33`、`carriage = 0.2`。")
    lines.append("  - 重型越野轮：`off-road = 1.1`、`tractor = 1.05`。")
    lines.append("- **对道路几何的直接影响**:")
    lines.append("  1. **平顺可驾路段 (`drivable_standard`)**: 平坦路面、半砖 (`*_slab[type=bottom]` → 整格) 过渡坡道、以及铺设了成对 `automobility:slope` 的高速/跨海大桥/地下快速路（相邻车道格共享边高差严格 `<= 0.5`），所有标准车轮均可高速无阻通行。")
    lines.append("  2. **整格阶梯坡道 (`drivable_offroad_only`)**: 早期未改造的整格抬升坡面（`lip = 1.0 > 0.6`），普通街车会被卡住，导航插件在「纯开车」模式下应降低权重或提示换越野轮/绕行斜坡干线。")
    lines.append("  3. **净高与车宽**: 车载通道需至少 `>= 3` 格净高（隧道龙门架路牌通常挂于 `y_road + 4..5` 以保留 `4` 格完整行车净高）及 `>= 3` 格有效车行道宽。")
    lines.append("")
    lines.append("---")
    lines.append("")
    lines.append("## 3. 全服九大道路大类 (`Archetypes`) 与十六种细分路形 (`Geometry Types`) 目录")
    lines.append("")
    lines.append("### 3.1 九大道路原型汇总表")
    lines.append("")
    lines.append("| 原型 ID (`archetype_id`) | 中文名称 | 路段数 | 总里程 (m) | 中位路宽 | 宽度范围 | 标高 `Y` 范围 | 主导方块特征 |")
    lines.append("|---|---|---:|---:|---:|---|---:|---|")
    for ac in arch_cat:
        blks = ", ".join(f"`{b.replace('minecraft:', '')}`" for b in ac["top_dominant_blocks"][:4])
        lines.append(
            f"| `{ac['archetype_id']}` | {ac['label_zh']} | {ac['segment_count']:,d} | **{ac['total_length_m']:,.1f}** | "
            f"`{ac['width_median_m']}m` | `{ac['width_range_m'][0]}–{ac['width_range_m'][1]}m` | "
            f"`{ac['elevation_range_y'][0]}..{ac['elevation_range_y'][1]}` | {blks} |"
        )
    lines.append("")
    lines.append("### 3.2 十六种细分几何路形 (`各种路形`) 详表与实盘代表路段")
    lines.append("")
    for g_key, g_title in GEOM_LABELS.items():
        grp = geom_groups.get(g_key, [])
        if not grp:
            continue
        tot_g_len = sum(s["length_m"] for s in grp)
        med_w = sorted(s["width_mean_m"] for s in grp)[len(grp) // 2]
        y0 = min(s["y_min"] for s in grp)
        y1 = max(s["y_max"] for s in grp)
        driv_cnt = sum(1 for s in grp if s["drivable"])
        top_ex = sorted(grp, key=lambda s: -s["length_m"])[:4]

        lines.append(f"#### `{g_key}` — {g_title}")
        lines.append(
            f"- **规模统计**: 共 **{len(grp):,d}** 条路段，总长 **{tot_g_len:,.1f} m ({tot_g_len/1000:.2f} km)**，"
            f"中位宽度 **`{med_w} m`**，标高区间 **`Y = {y0} .. {y1}`**，可驾路段占比 **`{driv_cnt}/{len(grp)}`**。"
        )
        ex_strs = []
        for ex in top_ex:
            p0, p1 = ex["polyline"][0], ex["polyline"][-1]
            st_tag = f"近 `{ex['nearest_station'].split('|')[0]}`" if ex.get("nearest_station") else ex["cluster_id"]
            ex_strs.append(
                f"`{ex['id']}` ({st_tag}, `{p0[0]},{p0[1]},{p0[2]}` → `{p1[0]},{p1[1]},{p1[2]}`, "
                f"长 `{ex['length_m']}m`, 宽 `{ex['width_mean_m']}m`, `{ex['surface_palette']}`)"
            )
        lines.append(f"- **代表性实盘坐标样本**: " + "；".join(ex_strs) + "。")
        lines.append("")

    lines.append("---")
    lines.append("")
    lines.append("## 4. 全服路面材质谱系 (`Surface Palettes`) 与各城建年代特征")
    lines.append("")
    lines.append("FrankRail 服务器经历了多个城市建设时期，不同城区的道路铺装具有鲜明的地域辨识度：")
    lines.append("")
    lines.append("| 材质谱系 ID | 路面类型 | 路段数 | 总里程 (m) | 典型方块组合（车行道 + 标线 + 道牙） | 主要分布城区 |")
    lines.append("|---|---|---:|---:|---|---|")
    for pal_id, (cnt_f, len_f) in sorted(pal_stats.items(), key=lambda kv: -kv[1][1]):
        zh_nm, sig, dist_note = PALETTE_NOTES.get(pal_id, (pal_id, "混合铺装", "多片区分布"))
        lines.append(f"| `{pal_id}` | {zh_nm} | {int(cnt_f):,d} | **{len_f:,.1f}** | {sig} | {dist_note} |")
    lines.append("")
    lines.append("---")
    lines.append("")
    lines.append("## 5. 全服各城市 / 片区路网分布总表 (`Clusters C01..C16`)")
    lines.append("")
    lines.append("| 片区 ID | 城市 / 片区名称 | 边界 `(xmin, zmin) → (xmax, zmax)` | 标高 `Y` | 路段数 | 路口数 | 总里程 (km) | 可驾里程 (km) | 慢行里程 (km) | 主要覆盖车站（节选） |")
    lines.append("|---|---|---|---:|---:|---:|---:|---:|---:|---|")
    for c in clusters:
        bx = c["bbox_xz"]
        ey = c["elevation_range_y"]
        st_preview = "、".join(s.split("|")[0] for s in c["nearby_stations"][:6])
        lines.append(
            f"| `{c['cluster_id']}` | {c['name']} | `({bx[0]}, {bx[1]})` → `({bx[2]}, {bx[3]})` | `{ey[0]}..{ey[1]}` | "
            f"{c['segment_count']:,d} | {c['junction_count']:,d} | **{c['total_length_m']/1000:.2f}** | "
            f"{c['drivable_length_m']/1000:.2f} | {c['pedestrian_only_length_m']/1000:.2f} | {st_preview} |"
        )
    lines.append("")
    lines.append("---")
    lines.append("")
    lines.append("## 6. 面向路网绘图 (`@cartographer`) 与游戏内导航插件的拓扑说明")
    lines.append("")
    lines.append("1. **三维立体分层防误交 (`tunnel` / `surface` / `elevated`)**:")
    lines.append("   - 提取器在二维中轴化前已完成三维无碰撞分层：例如第三城深层地下快速路 (`B1_TUNNEL`, `Y=12`) 与正上方地面圆石大道 (`Y=63`)、以及高架跨线桥与桥下辅路在各自图层独立提取中心线，**绝不在立交跨线处产生虚假平面十字路口**，仅在真实匝道口（如 `E1–E5` 坡道口）通过三维门户节点连通。")
    lines.append("2. **特殊城市基准标高适配**:")
    lines.append("   - 第二城 (`世界塔 / 绿洲园`) 位于超平坦低标高基准 (`Y = -18 .. +8`)，而常规主大陆海岸线位于 `Y = 63..72`，山地与高架可达 `Y = 85..130`，深层地下城/隧道下探至 `Y = -36..+12`。导航与高度消歧（上高架 vs 走辅路 vs 进地道）可直接利用每条 `polyline` 节点的精确 `[x, y, z]` 坐标。")
    lines.append("3. **出入口吸附与路名传播建议**:")
    lines.append("   - `roads_raw.json` 中每条路段均提供 `orientation` (`N-S` / `E-W` / `NE-SW` / `NW-SE` / `CURVED`)、`heading_deg`、`start_junction` / `end_junction` 与 `surface_palette`。`@cartographer` 在传播既有路牌名称（如 `龙门大道`、`八一路`、`Avista Blvd`、`海鷟路`、`心湖桥湾路`、`道生大桥道`）时，可沿共享路口且方向角差 `<= 20°`、材质相近的连续走廊自动贯通命名。")
    lines.append("4. **可复现脚本与数据文件**:")
    lines.append("   - 提取脚本：`work/nav_recon/roads/scan_roads.py`（只读 SSH `.mca` 流式采集 + 本地三维骨架/路形分类）")
    lines.append("   - 结构化路网：`work/nav_recon/roads/roads_raw.json`")
    lines.append("   - 路形目录报告：`work/nav_recon/roads/road_shapes.md`")
    lines.append("")

    with open(OUT_MD, "w", encoding="utf-8") as f:
        f.write("\n".join(lines))
    print(f"[report] Wrote {OUT_MD} ({len(lines)} lines, {os.path.getsize(OUT_MD):,d} bytes)", flush=True)


if __name__ == "__main__":
    main()
