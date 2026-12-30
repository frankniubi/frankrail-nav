#!/usr/bin/env python3
"""
FrankRail Phase 1 Road Network Fusion, Existing Sign Binding, Station Exit Snapping,
and Natural Understated Road Naming ("适配现有路名 + 适配各个出入口 + 自然取名不刻意").

Inputs (READ-ONLY):
  - work/nav_recon/roads/roads_raw.json
  - work/nav_recon/signs_transit/signs_raw.json
  - work/nav_recon/signs_transit/transit_exits.json

Outputs (exclusively in work/nav_recon/roadmap/):
  - road_network_named.json
  - road_naming_catalog.md

SOP Notice: Phase 1 is 100% READ-ONLY on the production server. Any future phase
that places in-game blocks or signs MUST use `frankrailai/cli/mtr_kit.py` and pass
`python frankrailai/cli/frai.py --prod qa` with `exit 0`.
"""

from __future__ import annotations

import heapq
import json
import math
import os
import re
import sys
from collections import Counter, defaultdict
from datetime import datetime, timezone
from typing import Any, Dict, List, Optional, Sequence, Set, Tuple

import numpy as np
from scipy.spatial import cKDTree

ROADS_PATH = "work/nav_recon/roads/roads_raw.json"
SIGNS_PATH = "work/nav_recon/signs_transit/signs_raw.json"
TRANSIT_PATH = "work/nav_recon/signs_transit/transit_exits.json"
LEEWOOWAE_LABELS_PATH = "work/nav_recon/signs_transit/leewoowae_all_labels.json"
OUT_DIR = "work/nav_recon/roadmap"
OUT_JSON = os.path.join(OUT_DIR, "road_network_named.json")
OUT_CATALOG = os.path.join(OUT_DIR, "road_naming_catalog.md")


# ---------------------------------------------------------------------------
# 1. Official Canonical Bilingual Road Names (NEVER alter official local names!)
# ---------------------------------------------------------------------------
CANONICAL_PAIRS: List[Tuple[str, str, List[str]]] = [
    # Li City & North-West (C01-C02)
    ("龙门大道", "LongMen Ave.", ["龙门大道", "longmen ave", "longmen ave.", "longmen ave. east", "龙门大道中", "龙门大道东侧", "龙门大道西侧", "龙门大道中段"]),
    ("八一路", "Bayi Rd.", ["八一路", "bayi rd", "bayi rd.", "nw bayi rd", "sw bayi rd", "se bayi rd", "bayi rd. (se)", "bayi rd. (w)", "bayi rd.(e)", "nw bayi rd villa apron", "se bayi rd plaza", "sw bayi rd plaza"]),
    ("七一路", "Qiyi Rd.", ["七一路"]),
    ("十一路", "Shiyi Rd.", ["十一路"]),
    ("六一路", "Liuyi Rd.", ["六一路", "liuyi rd", "liuyi rd."]),
    ("自由大道", "Free Ave", ["自由大道", "free ave", "free avenue"]),
    ("桐柏路", "Tongbai Rd", ["桐柏路", "tongbai rd", "tongbai road"]),
    ("月季路", "Yueji Rd", ["月季路"]),
    ("启德大道", "Qide Ave", ["启德大道"]),
    ("科学大道", "Science Ave", ["科学大道", "科学大道中"]),
    ("明理路", "MingLi Rd.", ["明理路", "mingli rd", "mingli rd."]),
    ("明德路", "MingDe Rd.", ["明德路"]),
    ("尊大路", "Zunda Rd.", ["尊大路", "zunda rd", "zunda rd."]),
    ("空港大道", "Konggang Ave.", ["空港大道", "konggang ave", "konggang ave."]),
    ("未来路", "Future Rd.", ["未来路"]),
    ("未来北路", "Future North Rd.", ["未来北路", "future north rd", "future north rd."]),
    ("未来南路", "Future South Rd.", ["未来南路"]),
    ("海天路", "Haetee Rd.", ["海天路", "haetee rd", "haetee rd."]),
    ("海港路", "Harbor Rd.", ["海港路"]),
    ("海角路", "Cape Rd.", ["海角路"]),
    ("城湾大道", "Urban Bay Ave.", ["城湾大道", "urban bay ave", "urban bay ave."]),
    ("滨海大道", "Coastal Ave.", ["滨海大道"]),
    ("府北道", "Civic North Rd.", ["府北道", "city goverment north rd.", "city government north rd."]),
    ("府西道", "Civic West Rd.", ["府西道"]),
    ("府中道", "Civic Central Rd.", ["府中道"]),
    ("府东道", "Civic East Rd.", ["府东道"]),
    ("江河大道", "River Ave.", ["江河大道"]),
    ("圆蛤路", "Yuanha Rd.", ["圆蛤路", "yuanha rd", "yuanha rd.", "yuanha street office", "yuanha street", "quahog rd."]),
    ("高山路", "Alpine Rd.", ["高山路"]),
    ("科技北路", "Tech North Rd.", ["科技北路"]),
    ("科技南路", "Tech South Rd.", ["科技南路"]),
    ("三全路", "Sanquan Rd.", ["三全路"]),
    ("零大街", "Zero St", ["零大街"]),
    ("绕城东道", "Roundcity East Ave", ["绕城东道", "roundcity e ave", "roundcity east ave"]),
    ("城南大道", "South RoundCity Ave", ["城南大道", "城南快速", "south roundcity ave", "roundcity ave", "south ave"]),
    ("鲤城大桥", "Li City Bridge", ["鲤城大桥"]),
    ("心驰桥", "Sintsi Jor", ["心驰桥", "sintsi jor", "xinchi bridge"]),
    ("金桥", "Golden Bridge", ["金桥", "jinqiao"]),
    ("水带桥", "Sidaar Jor", ["水带桥", "sidaar jor", "waterflow overpass", "shuidai bridge"]),
    ("自贸港广场", "Free Trade Port Plaza", ["free trade port ne plaza", "free trade port nw plaza", "free trade port south plaza"]),
    # Leewoowae State & Iven Airport (C03-C05)
    ("鲤湖快速路", "Leewoo Highway", ["鲤湖快速路", "leewoo highway", "leewoo hy.", "leewoo hwy", "鲤湖快速路17号", "17 leewoo highway"]),
    ("鲤湖湾环线快速", "Leewoowae Ring Road", ["鲤湖湾环线快速", "湖湾快速环线", "湖湾环线快速", "湖湾环线快线", "鲤湾快速环线", "鲤湖湾环路", "leewoowae rd", "leewoowae ring road", "leewoowae ring expressway", "liwan loop rd", "liwan loop rd."]),
    ("湖湾快速路", "Woowae Highway", ["湖湾快速路", "湖湾快速", "woowae hwy", "woowae highway"]),
    ("湖东路", "Hudong Rd", ["湖东路", "hudong rd"]),
    ("学泽路", "Xueze Road", ["学泽路", "xueze road", "xueze rd"]),
    ("鲤大南路", "Lidananlu", ["鲤大南路", "lidananlu"]),
    ("林间道", "Woodland Road", ["林间道", "woodland road", "woodland rd"]),
    ("州府路", "State Gov Rd.", ["州府路", "州府路北口", "state gov rd.", "state gov rd", "state gov rd north"]),
    ("州府广场", "State Gov Plaza", ["州府广场", "state gov plaza"]),
    ("北大道", "North Blvd", ["北大道", "北大道口", "north boulevard", "north blvd"]),
    ("东大道", "East Blvd", ["东大道", "东大道口", "east boulevard", "east blvd"]),
    ("西岸步道", "West Shore Walk", ["西岸步道", "west shore walk"]),
    ("南桥", "South Bridge", ["南桥", "south bridge"]),
    ("滨水栈桥", "Waterfront Boardwalk", ["滨水栈桥"]),
    ("府渠栈桥", "Gov Pond Footbridge", ["府渠栈桥", "gov pond footbridge"]),
    ("银玻大道", "Grand Transit Blvd", ["银玻大道", "地心中枢银玻大道", "grand transit boulevard"]),
    ("冰河拱桥", "Glacier Bridge", ["冰河拱桥", "glacier bridge"]),
    ("冰柱湾木栈", "Ice-Spikes Bay Walk", ["冰柱湾木栈"]),
    ("北湾冰钓栈桥", "Ice-Fishing Pier", ["北湾冰钓栈桥", "冰钓栈桥"]),
    ("东侧果园线", "Orchard Trail", ["东侧果园线", "orchard trail"]),
    ("大角屿东栈桥", "East Jetty Promenade", ["大角屿东栈桥", "east jetty promenade"]),
    ("大学南路", "South University Rd", ["大学南路", "south university rd", "s uni rd"]),
    ("环湖路", "Lakeshore Rd", ["环湖路", "环湖路(东)", "环湖路(西)", "lakeshore road", "lakeshore road (east)", "lakeshore road (west)", "lakeshore rd", "lakeshore rd e", "lakeshore rd w"]),
    ("湖畔步道", "Lakeside Walk", ["湖畔步道", "lakeside walk"]),
    ("鲤大路", "Liyv Univ. Ave", ["鲤大路", "liyv univ. avenue", "liyv univ. ave"]),
    ("菇涌桥", "Koo Chung Bridge", ["菇涌桥", "koo chung bridge"]),
    ("垦得桥", "Kentak Jea", ["垦得桥", "kentak jea"]),
    ("锡湾大桥", "Cikwae Daajor", ["锡湾大桥", "錫灣大橋", "cikwae daajor"]),
    ("南锡大桥", "Noesik Overpass", ["南锡大桥", "noesik overpass"]),
    ("树小湾桥", "Szisiowae Jor", ["树小湾桥", "樹小灣橋", "szisiowae jor", "north soosiowae bridge"]),
    ("下锡河桥", "Hoosikwoo Jor", ["下锡河桥", "hoosikwoo jor"]),
    ("井飞路桥", "Zinfee Rd Bridge", ["井飞路桥", "zinfee rd bridge"]),
    ("井行桥", "Zin Inn Overpass", ["井行桥", "zin inn overpass"]),
    ("机场铁路桥", "Port Rail Bridge", ["机场铁路桥", "port rail bridge"]),
    ("井行支路", "Zin Inn Branch", ["井行支路", "井行之路", "zin inn branch"]),
    ("井行路", "Zin In Rd", ["井行路", "zin in rd", "zin inn rd"]),
    ("井飞路", "Zinfee Rd", ["井飞路", "zinfee rd", "zin fee rd"]),
    ("机场前路", "Front Port Rd", ["机场前路", "front port rd", "front airport rd"]),
    ("机场前桥", "Front Port Bridge", ["机场前桥", "front port bridge"]),
    ("跨飞桥", "Cross-Flight Bridge", ["跨飞桥", "跨飞桥路", "korfee jor", "korfee jor rd"]),
    ("试验岛路", "Industrial Park Rd", ["试验岛路", "industrial park rd"]),
    ("钻流桥", "Zurleau Jeazau", ["钻流桥", "钻流桥座步", "zurleau jeazau", "zursat flow bridge"]),
    # Greater Politan / Doowei & Doyuesai (C06-C07)
    ("通南大道", "Tonlaan Ave", ["通南大道", "tonlaan ave", "tonlaan avenue"]),
    ("桃深潭道", "Dosendae Ave", ["桃深潭道", "dosendae ave", "dosendai ave", "桃深潭道172号"]),
    ("惠通大道", "Weitone Ave", ["惠通大道", "weitone ave"]),
    ("桃惠大道", "Tauwei Ave", ["桃惠大道", "tauwei ave"]),
    ("桃北大道", "Doyuesai Ave", ["桃北大道", "doyuesai ave"]),
    ("桃北大道辅路", "Doyuesai Branch", ["桃北大道辅路", "doyuesai branch"]),
    ("桃邨路", "Tautsuen Rd", ["桃邨路", "桃村路", "tautsuen rd"]),
    ("桃花坞路", "Wonderland Rd", ["桃花坞路", "wonderland rd"]),
    ("眷山湖路", "Jursai Woo Rd", ["眷山湖路", "jursai woo rd"]),
    ("崖望桥", "Fallview Bridge", ["崖望桥", "fallview bridge"]),
    ("鲤大东路", "Lida Donglu", ["鲤大东路", "lida donglu", "lida east rd"]),
    ("桃源第一城大隧道", "Grand Tunnel for Doyue Sai to City One", ["桃源第一城大隧道", "grand tunnel for doyue sai to city one"]),
    ("柱树大道", "Poletrunk Ave", ["柱树大道", "poletrunk ave"]),
    ("环树北道", "North Roundpolitan Ave", ["环树北道", "环树北路", "north roundpolitan ave", "n roundpolitan ave", "n roundpolitan av", "n roundpolitan rd"]),
    ("环树东路", "East Roundpolitan Ave", ["环树东路", "环树东道", "east roundpolitan ave", "e roundpolitan ave", "east roundpolitn ave"]),
    ("环树南路", "South Roundpolitan Rd", ["环树南路", "环树南道", "south roundpolitan rd"]),
    ("树园大道", "Treetrunk Ave", ["树园大道"]),
    ("中间道", "Middle Ave", ["中间道", "中道", "middle ave"]),
    ("树北南场路", "Szibot Noesoang Rd", ["树北南场路", "szibot noesoang rd"]),
    ("树流隧前路", "Front Trunkstream Rd", ["树流隧前路", "front trunkstream rd", "trunkstream rd"]),
    ("横桥树弄", "Wonjor Szi'lung", ["横桥树弄", "wonjor szi'lung"]),
    ("都会前道", "Frontpolitan Ave", ["都会前道", "frontpolitan ave"]),
    ("都会步", "Doowei Walk", ["都会步", "doowei walk"]),
    ("窟上河桥", "Kooson Haujea", ["窟上河桥", "kooson haujea"]),
    ("河池桥", "Hau Tsi Jeau", ["河池桥", "hau tsi jeau"]),
    ("后厄街", "Heu Ngok St", ["后厄街", "heu ngok st"]),
    ("后厄桥", "Backdoom Bridge", ["后厄桥", "backdoom bridge"]),
    ("美院地下街", "Gallery Arcade", ["美院地下街", "gallery arcade"]),
    ("北铁站路行隧", "Botitzai Rd Tunnel", ["北铁站路行隧", "botitzai rd tunnel"]),
    ("寰宇南路桥", "S Universe Rd Overpass", ["寰宇南路桥", "s universe rd overpass"]),
    ("寰宇西路", "West Universe Rd", ["寰宇西路", "west universe rd", "w universe rd"]),
    ("寰宇北路", "N Universe Rd", ["寰宇北路", "n universe rd"]),
    ("寰宇南路", "S Universe Rd", ["寰宇南路", "s universe rd"]),
    ("横断大道", "Wondurt Ave", ["横断大道", "wondurt ave"]),
    ("横断侧路", "Wondurt Branch", ["横断侧路", "wondurt branch"]),
    ("横桥路", "Wonjor Rd", ["横桥路", "wonjor rd"]),
    ("北铁站路", "Botitzai Rd", ["北铁站路", "botitzai rd", "botitzai rd east"]),
    ("水浸街", "Suicen St", ["水浸街", "suicen st", "suicen street"]),
    ("水浸谷站弄", "Station Lane", ["水浸谷站弄", "station lane"]),
    ("坑前路", "Kencie Rd", ["坑前路", "kencie rd"]),
    ("东流路", "Tungleau Rd", ["东流路", "tungleau rd"]),
    ("穿林路", "Cuelin Rd", ["穿林路", "cuelin rd"]),
    ("下丽道", "Downsion Ave", ["下丽道", "downsion ave"]),
    ("垦林路", "Kenlin Rd", ["垦林路", "kenlin rd"]),
    ("向林路", "Heung Lam Rd", ["向林路", "heung lam rd"]),
    ("桑田路", "Sondeer Rd", ["桑田路", "sondeer rd"]),
    ("丽乡山径", "Leeshiangsai Path", ["丽乡山径", "leeshiangsai path"]),
    ("乡山道", "Shiangsai Drv", ["乡山道", "shiangsai drv", "xiangshan ave"]),
    ("乡山支路", "Shiangsai Branch Drv", ["乡山支路", "shiangsai branch drv", "branch drv"]),
    ("玻璃大隧道", "Grand Tunnel", ["玻璃大隧道", "grand tunnel"]),
    ("松铁步", "Songtit Walk", ["松铁步", "songtit walk"]),
    ("柳园径", "Plainel Path", ["柳园径", "柳原径", "plainel path"]),
    ("花海路", "Sea Minnie Rd", ["花海路", "sea minnie rd"]),
    ("市野路", "Rural Drive", ["市野路", "rural drive"]),
    ("南飞路", "Noefee Rd", ["南飞路", "noefee rd"]),
    ("西南路", "Sinoe Rd", ["西南路", "sinoe rd"]),
    ("羊山南路", "Yonsai Noelau", ["羊山南路", "yonsai noelau", "yangshan south rd"]),
    ("祠村南弄", "Tsitsen Noelung", ["祠村南弄", "tsitsen noelung"]),
    ("买黄金路", "Malwong Ginlau", ["买黄金路", "malwong ginlau"]),
    ("试验岛路", "Industrial Park Rd", ["试验岛路", "industrial park rd"]),
    ("祠桃弄", "Tsitau Lung", ["祠桃弄", "tsitau lung"]),
    ("市野支路", "Rural Branch", ["市野支路", "rural branch", "rural branch drive"]),
    ("跨湖大桥", "Korwoo Doljor", ["跨湖大桥", "korwoo doljor", "cross-lake bridge"]),
    ("艇仔道", "Tingchai Ave", ["艇仔道", "tingchai ave", "tingzai ave"]),
    # City One & City Two (C07-C08)
    ("蜘蛛街", "Jejuha St", ["蜘蛛街", "jejuha st"]),
    ("双塔大道", "Sontart Ave", ["双塔大道", "sontart ave", "twin towers ave"]),
    ("塔北街", "Tartbot St", ["塔北街", "tartbot st"]),
    ("世纪大道", "Century Ave", ["世纪大道", "century ave", "century ave road"]),
    ("林荫大道", "Boulevard Ave", ["林荫大道"]),
    ("花锦街", "Fagen St", ["花锦街", "fagen st"]),
    ("铁锭街", "Iron Ingot St", ["铁锭街"]),
    ("恶灵大街", "Evilspirit St", ["恶灵大街", "evilspirit st", "ghast ave"]),
    ("寒渡东弄", "East Hoedual Ln", ["寒渡东弄", "east hoedual ln"]),
    ("教头桥", "Jordeu Jor", ["教头桥", "jordeu jor", "jiaotou bridge"]),
    ("陈头桥", "Chentou Bridge", ["陈头桥"]),
    ("断望桥", "Doolmon Jor", ["断望桥", "doolmon jor", "duanwang bridge"]),
    ("谷径", "Valley Walk", ["valley walk"]),
    ("中梃街", "Zungtin Street", ["中梃街", "中梃街127号", "第二城中梃街127号", "127 zungtin street", "127 zungtin st", "zungtin street", "zungtin st"]),
    ("运仓大道", "Woncon Rd", ["运仓大道", "woncon rd"]),
    ("东瀛街", "Tonyean St", ["东瀛街", "tonyean st"]),
    ("东户街", "Tonwoo St", ["东户街", "tonwoo st"]),
    ("大机路", "Dargee Rd", ["大机路", "dargee rd"]),
    ("城市大道", "City Urban Rd", ["城市大道", "city urban rd"]),
    ("北港路", "Botgun Road", ["北港路", "botgun road", "botgun rd"]),
    ("后城大道", "Heuczen Boulevard", ["后城大道", "后城大道南", "south heuczen boulevard", "heuczen boulevard"]),
    ("傅软克道", "Frank Avenue", ["傅软克道", "frank avenue"]),
    ("道简道", "Taoism Avenue", ["道简道", "taoism avenue", "taoism ave"]),
    ("东菇大街", "Tongo Daugar", ["东菇大街", "tongo daugar", "east mushroom ave"]),
    ("舶湾大桥", "Bowan Bridge", ["舶湾大桥"]),
    ("柠檬茶巡街", "Ninmonzoll Parade", ["柠檬茶巡街", "ninmonzoll parade", "lemon tea promenade"]),
    ("钟楼大道", "Clocktower Ave", ["clocktower ave", "clocktower ave west", "clocktower ave east", "clocktower ave north", "clocktower ave south", "clocktower ave ending"]),
    ("厂区大道", "Factory Blvd", ["factory blvd", "fac blvd"]),
    # City Three / Broville & Mid-North Corridor (C09-C12)
    ("古城快速路", "Middle Highway", ["古城快速路", "middle highway", "第三城地下快速路"]),
    ("北城快速路", "Northern Highway", ["北城快速路", "northern highway"]),
    ("东线高速", "East Highway", ["东线高速", "east hwy north", "east highway"]),
    ("海鷟路", "Hydro Rd", ["海鷟路", "hydro rd"]),
    ("行胜桥", "Hangsing Bridge", ["行胜桥", "hangsing bridge"]),
    ("坝防山步", "Castle Peak Walk", ["坝防山步", "castle peak walk"]),
    ("心湖桥湾路", "Sinwoo Flybridge Rd", ["心湖桥湾路", "sinwoo flybridge rd"]),
    ("心湖特大桥", "Sinwoo Flybridge", ["心湖特大桥", "sinwoo flybridge"]),
    ("心湖西径", "Sinwoo West Path", ["心湖西径", "sinwoo west path"]),
    ("阅心径", "Yorksim Path", ["阅心径", "yorksim path"]),
    ("广渠道", "Horizon Ave", ["广渠道", "horizon ave", "guangqu ave"]),
    ("光福后巷", "Gonfuk Hauhung", ["光福后巷", "gonfuk hauhung", "gonfuk back ln"]),
    ("光福大道", "Gonfuk Dado", ["光福大道", "gonfuk dado", "gonfuk ave"]),
    ("飞行大道", "Flight Ave", ["飞行大道", "north flight ave"]),
    ("阿维斯塔大道", "Avista Blvd", ["阿维斯塔大道", "avista blvd"]),
    ("罗林街", "Rolling St", ["罗林街", "rolling st", "rolling street"]),
    ("布罗街", "Bro St", ["布罗街", "bro st", "bro street"]),
    ("影业街", "Cine St", ["影业街", "cine st", "cine street"]),
    ("布罗拉吉奥大道", "Brolaggio Ave", ["布罗拉吉奥大道", "brolaggio ave"]),
    ("武防道", "Enforcement Way", ["武防道", "enforcement way"]),
    ("海湾大桥", "Bay Bridge", ["bay bridge"]),
    ("木栈大道", "Boardwalk Ave", ["boardwalk ave"]),
    ("市长路", "Mayor's Way", ["mayor's way"]),
    ("伦巴第街", "Lombard St", ["lombard st"]),
    ("眩晕大道", "Vertigo Blvd", ["vertigo blvd"]),
    ("杰克大道", "Jake Avenue", ["jake avenue"]),
    ("漫步巷", "Walkby Lane", ["walkby lane"]),
    ("史蒂夫街", "Steve Street", ["steve street"]),
    ("绿径", "Green Way", ["green way"]),
    ("排水道", "Drain Drive", ["drain drive"]),
    ("瓦尔登大道", "Walden Avenue", ["walden avenue"]),
    ("狮子路", "Lion's Road", ["lion's road"]),
    ("戴斯街", "Des Street", ["des street"]),
    ("高架快速路", "Overpass Highway", ["overpass highway"]),
    # Doondee City (C12-C14)
    ("铜钿水大道", "Doondee Water Ave", ["铜钿水大道", "doondee water ave", "doondee ave"]),
    ("道生大桥道", "Dawson Overpass Ave", ["道生大桥道", "铜钿城道生大桥道", "道生大桥道1372号", "道生大桥", "overpass ave", "dawson overpass ave", "south dawson overpass"]),
    ("灰地大道", "Ashfield Ave", ["灰地大道", "ashfield ave", "ashfield ave east", "ashfield ave nw", "ashfield ave ne", "ashfield ave sw", "ashfield ave se"]),
    ("灰地东大道", "Ashfield East Ave", ["灰地东大道", "ashfield east ave", "ashfield east ave n", "ashfield east ave s", "ashfield east ave e", "ashfield east ave w", "ashfield east ave north", "ashfield east ave south", "ashfield east ave ne", "ashfield east ave nw", "ashfield east ave se", "ashfield east ave sw"]),
    ("灰地南滨路", "Ashfield South Waterfront Rd", ["灰地南滨路"]),
    ("灰地桥", "Ashfield Bridge", ["ashfield bridge"]),
    ("公园大道", "Park Avenue", ["公园大道", "park avenue", "park ave"]),
    ("林屯大街", "Clinton Ave", ["林屯大街", "clinton ave"]),
    ("河静北街", "Haugin North St", ["河静北街", "haugin north st"]),
    ("市场街", "Market Street", ["市场街", "market street", "market st"]),
    ("庭街", "Hall St", ["庭街", "hall st", "hall street"]),
    ("桥街", "Bridge St", ["桥街", "bridge st", "bridge street", "bridge street west"]),
    ("弥敦道", "Nathan Road", ["弥敦道", "nathan road", "nathan rd"]),
    ("灯彩街", "Colorlight St", ["灯彩街", "colorlight st"]),
    ("春域大道", "Springfield Ave", ["春域大道", "springfield ave", "springfield ave se", "springfield ave nw"]),
    ("东西高架", "Horizon Highway", ["东西高架", "东西高架东", "horizon highway", "east horizon highway"]),
    ("滨空大道", "Airfront Ave", ["airfront ave", "airfront ave."]),
    ("空港街", "Airport St", ["airport st", "ational airport st", "international airport st"]),
    ("寒斜大道", "Hanxia Ave", ["hanxia ave", "寒斜大道"]),
    ("城铁道", "City Rail Rd", ["city rail rd"]),
    ("碧坪机场支路", "GIA Branch", ["gia branch"]),
    ("温特兰桥", "Wentland Bridge", ["wentland bridge"]),
    ("富兰克林桥", "Franklin Bridge", ["franklin bridge"]),
    ("第一街", "First St", ["first st", "first st.", "on first st."]),
    ("老兵大道", "Veteran Blvd", ["veteran blvd", "veteran blvd."]),
    ("福特大道", "Ford Blvd", ["ford blvd", "ford boulevard"]),
    ("鹰街", "Eagle Street", ["eagle street"]),
    ("海滨大道", "Beach Ave", ["beach ave", "beach ave."]),
    ("阿卢大道", "Arloo Ave", ["arloo ave", "arloo ave!"]),
    ("世界西路", "World Way W", ["world way w"]),
    ("海洋街", "Oceanic St", ["oceainic st", "oceanic st"]),
    ("水岸步径", "Water Walk", ["water walk"]),
    ("第五大道", "5th Ave", ["5th ave", "5th ave.", "5th ave. shops"]),
    ("商业大道", "Commercial Drive", ["commercial drive"]),
    ("密歇根大道", "Michigan Ave", ["michigan ave"]),
    ("河滨街", "River St", ["river st", "river st."]),
    ("塔桥", "Tower Bridge", ["tower bridge"]),
    ("西冬青大道", "W Holly Ave", ["w holly ave"]),
    ("第十四街", "14th Street", ["14th street"]),
    ("第二十一街", "21st Street", ["21st street"]),
    ("光年商业街", "Guangnian Commercial St", ["光年商业街"]),
    ("西南废墟林道", "SW Ruin Path", ["西南废墟林道", "sw ruin path"]),
    ("西城南线高速", "West-South Expressway", ["西城南线高速"]),
    # Additional verified bilingual pairings for previously empty-EN existing roads
    ("广场大道", "Plaza Walkway", ["广场大道", "plaza walkway"]),
    ("一大街", "1st Ave", ["一大街"]),
    ("二大街", "2nd Ave", ["二大街"]),
    ("三大街", "3rd Ave", ["三大街"]),
    ("第六大街", "Sixth St.", ["第六大街", "sixth st", "sixth st."]),
    ("原生铁道", "Raw Rails", ["原生铁道", "raw rails"]),
    ("北路", "North Road", ["北路", "north road"]),
    ("东岸林道", "East Bank Trail", ["东岸林道", "east bank trail"]),
    ("天街", "Tianjie", ["天街", "tianjie"]),
    ("东隧道", "East Underpass", ["东隧道", "east underpass"]),
    ("古南桥", "Koonoe Jor", ["古南桥", "koonoe jor"]),
    ("圣堡南北穿梭步", "Holy Fort Walk", ["圣堡南北穿梭步"]),
    ("城府西道", "Civic West Ave", ["城府西道"]),
    ("南→云轨天桥", "Joint Hall Skybridge", ["南→云轨天桥", "joint hall skybridge"]),
    ("繁荣路", "Fanrong Rd", ["繁荣路"]),
    ("桃惠道", "Tauwei Ave", ["桃惠道"]),
    ("北大街", "North St", ["北大街"]),
    ("唐人街", "China Town", ["唐人街", "china town"]),
    ("洞天南路", "Dontee Noelau", ["洞天南路", "dontee noelau"]),
    ("光年商业街", "Lightyear St", ["光年商业街", "lightyear st"]),
]

ALIAS_TO_CANON: Dict[str, Tuple[str, str]] = {}
for _zh, _en, _aliases in CANONICAL_PAIRS:
    ALIAS_TO_CANON[_zh.lower()] = (_zh, _en)
    ALIAS_TO_CANON[_en.lower()] = (_zh, _en)
    for _a in _aliases:
        ALIAS_TO_CANON[_a.lower().strip()] = (_zh, _en)

NOISE_EXACT = {
    "wwwwww", "eeeeeeee", "30", "40", "60", "80", "100", "120",
    "next exit", "exit", "alert!", "turn right", "turn left",
    "goodbye!", "see u again~", "to urban", "to urban area",
    "免费临时停车", "请规范停放", "禁止随意变道", "禁止随意变道!",
    "注意右转", "注意左转", "市区方向", "往市区方向", "往市区",
    "you're half way", "the better way", "the beaten path", "order that way",
    "plat 1 direct walk", "step-free path", "出口漫步", "靠右侧道路",
    "经大堂西门步", "检修步", "云帆步", "the road", "the bridge",
    "side walk", "private drive", "west road", "south road", "north road", "east road",
    "北侧路", "exit e4 east blvd", "exit e3 north blvd",
    "0.50 dr", "$0.50 dr. kents", "dr. kents", "bruh street", "bruh street,",
    "1072 cuck st", "cuck st", "2级高速", "铁路", "机场铁路", "进入超长隧道",
    "特大桥高速", "城际高速", "海峡特大桥", "高空观景天桥", "八百里",
    "步行桥", "北侧步桥", "悬空天桥", "熔岩玻璃天桥", "天坑冠顶玻璃天桥", "天坑高空玻璃天桥",
    "river bridge", "caldera bridge",
    "square", "east square", "west square", "east plaza",
    "y2 步径", "y1 步径", "东岸步道", "home st", "home st.",
    "ashfield central plaza e", "ashfield east park plaza se", "springfield plaza west",
    "north snow-forest plaza & park", "matmark plaza", "ne ruin terrace",
    "p.i.- dr.draco", "p.i. dr.draco", "dr.draco", "street journal",
    "side walk park", "hall st. tower", "walk to",
    "地下隧道", "underground tunnel", "raindeep st", "raindeep st.",
    "fallcave st", "fallcave st.", "coalfull st", "coalfull st.", "iven cave st", "iven cave st.", "plainel st", "plainel st.",
    "terminal st", "terminal st.", "上海弄堂", "shanghai lane",
    "ave", "rd", "st", "blvd", "hwy", "dr", "ln", "road", "street", "avenue", "bridge", "tunnel", "walk", "path", "drive",
}

NOISE_PREFIXES = (
    "往", "to ", "next exit", "exit:", "exit：", "本出口", "下一出口",
    "欢迎", "welcome", "距离", "distance", "注意", "禁止", "免费",
    "方向", "前方", "请", "经", "line ", "metro ", "ferry ", "进入", "$", "步行至", "可前往", "p.i.",
)

ROAD_SUFFIX_ZH = (
    "高速", "快速路", "快速", "大道", "大街", "大路", "干道", "环路", "环线",
    "南路", "北路", "东路", "西路", "中路", "支路", "辅路", "正街", "横街",
    "路", "街", "道", "巷", "弄", "里", "胡同", "桥", "大桥", "特大桥",
    "高架", "隧道", "通道", "步", "步道", "栈道", "径", "栈桥",
)
ROAD_SUFFIX_EN_RE = re.compile(
    r"\b(ave\.?|avenue|rd\.?|road|st\.?|street|blvd\.?|boulevard|hwy\.?|highway|hy\.?|"
    r"pkwy\.?|parkway|dr\.?|drive|ln\.?|lane|way|walk|path|bridge|flybridge|overpass|"
    r"branch|alley|terrace|causeway|viaduct|tunnel|expressway)\b",
    re.I,
)


def clean_road_token(raw: str) -> Optional[str]:
    if not raw:
        return None
    s = raw.strip()
    s = re.sub(r"^(?:\[BACK\]|\[FRONT\])\s*", "", s, flags=re.I)
    s = re.sub(r"^[←→↑↓↖↗↘↙◀▶▲▼·•\-\s,;!~]+|[←→↑↓↖↗↘↙◀▶▲▼·•\-\s,;!~]+$", "", s)
    s = re.sub(r"^(on|at|near|via)\s+", "", s, flags=re.I)
    s = re.sub(r"\s+", " ", s).strip()
    if not s or len(s) < 2 or len(s) > 40:
        return None
    low = s.lower()
    if low in NOISE_EXACT or low.rstrip(".") in NOISE_EXACT:
        return None
    for p in NOISE_PREFIXES:
        if low.startswith(p):
            return None
    if re.fullmatch(r"[\d\s\.,\-+mMkK/]+", s):
        return None
    s2 = re.sub(r"^\d+\s+", "", s).strip()
    s2 = re.sub(r"\d+\s*号.*$", "", s2).strip()
    s2 = re.sub(r"^(第一城|第二城|第三城|铜钿城|鲤城都会区|都会区通南辖地|都会区)", "", s2).strip()
    s2 = re.sub(r"\s+(office|shops|shop|plaza|apron)\b.*$", "", s2, flags=re.I).strip()
    s2 = s2.strip(",;!")
    if not s2 or len(s2) < 2:
        return None
    low2 = s2.lower()
    if low2 in NOISE_EXACT or low2.rstrip(".") in NOISE_EXACT:
        return None
    if low2 in ALIAS_TO_CANON or low2.rstrip(".") in ALIAS_TO_CANON:
        return s2
    has_zh = any("\u4e00" <= ch <= "\u9fff" for ch in s2)
    if has_zh:
        if any(s2.endswith(suf) for suf in ROAD_SUFFIX_ZH):
            if any(bad in s2 for bad in ("方向", "入口", "出口", "站台", "换乘", "电梯", "免费", "禁止", "欢迎", "铁界", "直达", "铁路", "进入", "步径", "车厂")):
                return None
            return s2
        return None
    else:
        if ROAD_SUFFIX_EN_RE.search(s2):
            if any(bad in low2 for bad in ("exit", "next", "welcome", "alert", "station", "plat", "metro", "ferry", "line ", "to ", "cuck", "bruh", "kents")):
                return None
            return s2
        return None


def canonicalize_pair(zh: Optional[str], en: Optional[str]) -> Tuple[str, str]:
    for tok in (zh, en):
        if not tok:
            continue
        k = tok.lower().strip()
        if k in ALIAS_TO_CANON:
            return ALIAS_TO_CANON[k]
        if k.rstrip(".") in ALIAS_TO_CANON:
            return ALIAS_TO_CANON[k.rstrip(".")]
    cz = (zh or "").strip()
    ce = (en or "").strip()
    if cz and not ce and not any("\u4e00" <= ch <= "\u9fff" for ch in cz):
        ce, cz = cz, ""
    return cz, ce


# ---------------------------------------------------------------------------
# 2. Existing Road Sign Evidence Builder
# ---------------------------------------------------------------------------
def build_existing_sign_evidence(
    signs_data: Dict[str, Any],
    transit_data: Dict[str, Any],
) -> List[Dict[str, Any]]:
    evidence: List[Dict[str, Any]] = []

    # Step 2a: Extract from signs_raw.json (category == 'road_sign' plus hanging signs naming Doowei roads/bridges)
    xz_ys: Dict[Tuple[int, int, str], List[int]] = defaultdict(list)
    road_signs = [
        s for s in signs_data.get("signs", [])
        if s.get("category") == "road_sign"
        or (
            s.get("block_id") in ("minecraft:birch_hanging_sign", "minecraft:oak_hanging_sign", "minecraft:dark_oak_hanging_sign")
            and any(k in (s.get("decoded_text") or "") for k in ("环树东路", "环树北路", "后厄桥", "柳园径", "河池桥", "窟上河桥", "美院地下街"))
        )
        or (
            s.get("block_id", "").startswith("mtr:railway_sign")
            and "free_text" in (s.get("decoded_text") or "")
            and any(k in (s.get("decoded_text") or "") for k in ("市野路", "市野支路", "Rural Drive", "Rural Branch", "桃源第一城大隧道", "Grand Tunnel for Doyue Sai to City One"))
        )
        or (
            any(k in (s.get("decoded_text") or "") for k in ("玻璃大隧道", "Grand Tunnel"))
            and s.get("block_id", "").startswith("minecraft:")
        )
    ]
    for s in road_signs:
        xz_ys[(s["x"], s["z"], s.get("decoded_text", ""))].append(s["y"])

    for s in road_signs:
        ys = xz_ys[(s["x"], s["z"], s.get("decoded_text", ""))]
        if len(ys) >= 3 and (max(ys) - min(ys)) > 12:
            continue

        lines = s.get("lines") or []
        if not lines and s.get("decoded_text"):
            lines = [p.strip() for p in re.split(r"[\n/|¦]+", s["decoded_text"]) if p.strip()]

        is_cs = s.get("block_id") == "clicksigns:road_sign"
        joined_low = " ".join(lines).lower()
        is_directional = any(k in joined_low for k in ("next exit", "下一出口", "方向", "往 ", "<-- 往", "--> 往", "往北站", "往桃花坞", "to urban", "to doh", "to east", "to leewoo", "往 鲤城市区"))
        is_bus_stop = any(k in joined_low for k in ("y1 ", "y2 ", "y1路", "y2路", "公交", "-> 湖湾快速路", "→ woowae"))

        zh_hits: List[str] = []
        en_hits: List[str] = []
        for ln in lines:
            for p in [x.strip() for x in re.split(r"[|¦/·•]+", ln) if x.strip()]:
                tok = clean_road_token(p)
                if not tok:
                    continue
                if any("\u4e00" <= ch <= "\u9fff" for ch in tok):
                    if tok not in zh_hits:
                        zh_hits.append(tok)
                else:
                    if tok not in en_hits:
                        en_hits.append(tok)

        if not zh_hits and not en_hits:
            continue

        pairs: List[Tuple[str, str]] = []
        if zh_hits and en_hits:
            for i in range(max(len(zh_hits), len(en_hits))):
                c_zh, c_en = canonicalize_pair(zh_hits[min(i, len(zh_hits) - 1)], en_hits[min(i, len(en_hits) - 1)])
                if (c_zh, c_en) not in pairs:
                    pairs.append((c_zh, c_en))
        else:
            for tok in zh_hits + en_hits:
                c_zh, c_en = canonicalize_pair(tok, None)
                if (c_zh, c_en) not in pairs:
                    pairs.append((c_zh, c_en))

        dir_mult = 0.15 if ("往 鲤城市区" in joined_low) else (0.35 if is_directional else 1.0)
        base_w = (10.0 if is_cs else 7.0) * dir_mult
        for c_zh, c_en in pairs:
            if not c_zh and not c_en:
                continue
            evidence.append({
                "name_zh": c_zh,
                "name_en": c_en,
                "x": int(s["x"]),
                "y": int(s["y"]),
                "z": int(s["z"]),
                "block_id": s["block_id"],
                "source": "clicksigns" if is_cs else "vanilla_sign",
                "is_directional": is_directional,
                "drivable_only": is_bus_stop,
                "weight": base_w,
                "raw_text": (s.get("decoded_text") or "")[:120],
            })

    # Step 2b: Ingest Leewoowae deep sign & overhead MTR/JSBlock gantry audit (`leewoowae_all_labels.json`)
    if os.path.exists(LEEWOOWAE_LABELS_PATH):
        with open(LEEWOOWAE_LABELS_PATH, encoding="utf-8") as lf:
            lw_data = json.load(lf)
        # 2b-1: Overhead MTR free_text gantries, jsblock PIDs gantries, and double-sided birch_hanging_sign bridges
        GANTRY_KWS = (
            "学泽路", "鲤大南路", "大学南路", "林间道", "菇涌桥", "垦得桥", "锡湾大桥", "錫灣大橋",
            "南锡大桥", "树小湾桥", "樹小灣橋", "后厄桥", "湖湾环线快速", "湖湾环线快线", "湖湾快速环线",
            "鲤湾快速环线", "湖东路", "环湖路", "鲤大路", "垦林路", "向林路", "桑田路", "井行支路",
            "城湾大道", "城南快速", "城南大道", "银玻大道", "西岸步道", "南桥", "滨水栈桥", "府渠栈桥",
            "大角屿东栈桥", "冰柱湾木栈", "北湾冰钓栈桥", "东侧果园线", "西南路", "寰宇西路", "柳园径",
            "xueze road", "lidananlu", "woodland road", "koo chung bridge", "kentak jea", "cikwae daajor",
            "noesik overpass", "szisiowae jor", "backdoom bridge", "liwan loop rd",
        )
        seen_lw_ev = set()
        for obj in lw_data.get("all_non_blank_text_objects", []):
            if obj.get("is_building_interior_room_label"):
                continue
            src_t = obj.get("source_type", "")
            bid = obj.get("block_id", "")
            txt = (obj.get("decoded_text") or "").strip()
            if not txt:
                continue
            tl = txt.lower()
            if not any(k in tl or k in txt for k in GANTRY_KWS):
                continue
            if src_t not in ("mtr_railway_sign", "jsblock_pids", "vanilla_sign", "clicksigns_road_sign", "mtr_station_exit"):
                continue
            if "y1 " in tl or "y2 " in tl or "y1路" in txt or "y2路" in txt or "公交" in txt:
                continue
            # Clean MTR slot wrapper like `Slots[...] | ...`
            clean_txt = re.sub(r"Slots\[[^\]]*\]\s*\|\s*", "", txt)
            clean_txt = re.sub(r"Exit\s+[A-Z0-9]+\s*\(([^)]+)\)", r"\1", clean_txt)
            # Extract all canonical road hits in clean_txt
            found_pairs: List[Tuple[str, str]] = []
            for seg_piece in re.split(r"[|¦/\n·•,，]+", clean_txt):
                seg_piece = seg_piece.strip()
                if not seg_piece:
                    continue
                # Split bilingual concatenated forms like "鲤大南路Lidananlu 垦林路 Kenlin Rd"
                for sub_tok in re.findall(r"[\u4e00-\u9fff()（）]+|[A-Za-z][A-Za-z0-9\.\'\-\s]{2,30}", seg_piece):
                    sub_tok = sub_tok.strip()
                    # Strip leading directional prefixes like "出口 D1" / "往"
                    if sub_tok.startswith(("往", "出口", "入口", "终点", "途径", "前方", "欢迎", "离开", "区(州)界")):
                        continue
                    # Also check exact substring canonical matches (e.g. "湖湾环线快速入口" -> "湖湾环线快速")
                    sub_clean = re.sub(r"(入口|北口|南口|东口|西口|北|南)$", "", sub_tok) if any(k in sub_tok for k in ("环线快速", "环线快线", "快速环线", "州府路")) else sub_tok
                    tok = clean_road_token(sub_clean) or clean_road_token(sub_tok)
                    if not tok:
                        continue
                    cz, ce_ = canonicalize_pair(tok, None)
                    if (cz or ce_) and (cz, ce_) not in found_pairs:
                        found_pairs.append((cz, ce_))
            is_gantry = src_t in ("mtr_railway_sign", "jsblock_pids", "clicksigns_road_sign")
            for cz, ce_ in found_pairs:
                ek = (int(obj["x"]), int(obj["y"]), int(obj["z"]), cz)
                if ek in seen_lw_ev:
                    continue
                seen_lw_ev.add(ek)
                # Slightly downweight "往..." directional signs like (-3695,-1457) 龙门大道 | 往 鲤城市区
                w = 10.5 if src_t == "clicksigns_road_sign" else (9.5 if is_gantry else 7.5)
                if "往 鲤城市区" in txt or "下一出口" in txt or "next exit" in tl:
                    if cz not in ("鲤湖湾环线快速", "鲤湖快速路", "湖东路", "城南大道"):
                        w *= 0.25
                evidence.append({
                    "name_zh": cz,
                    "name_en": ce_,
                    "x": int(obj["x"]),
                    "y": int(obj["y"]),
                    "z": int(obj["z"]),
                    "block_id": bid,
                    "source": "clicksigns" if src_t == "clicksigns_road_sign" else ("mtr_gantry" if is_gantry else "vanilla_sign"),
                    "is_directional": False,
                    "drivable_only": cz in ("鲤湖湾环线快速", "城南大道", "鲤湖快速路", "湖东路", "湖湾快速路"),
                    "weight": w,
                    "raw_text": txt[:120],
                })

    # Official MTR stations named after roads/bridges & MTR Station.exits official road destinations
    for st in transit_data.get("stations", []):
        st_zh = (st.get("name_zh") or "").strip()
        st_en = (st.get("name_en") or "").strip()
        cent = st.get("centroid") or {}

        st_zh_trim = re.sub(r"(中|东|西|南|北)$", "", st_zh) if st_zh.endswith(("大道中", "大道南", "大道北", "大道东", "大道西")) else st_zh
        st_tok_zh = clean_road_token(st_zh_trim)
        st_tok_en = clean_road_token(st_en)
        if (st_tok_zh or st_tok_en) and "x" in cent and "z" in cent:
            c_zh, c_en = canonicalize_pair(st_tok_zh, st_tok_en)
            if c_zh or c_en:
                evidence.append({
                    "name_zh": c_zh,
                    "name_en": c_en,
                    "x": int(round(cent["x"])),
                    "y": int(round(cent.get("est_surface_y", cent.get("y", 64)))),
                    "z": int(round(cent["z"])),
                    "block_id": "mtr:station",
                    "source": "mtr_station_name",
                    "is_directional": False,
                    "weight": 5.5,
                    "raw_text": f"MTR Station: {st.get('name', '')}",
                })

        for ex in st.get("exits", []):
            if ex.get("exit_kind") == "notice_or_platform_guide":
                continue
            if ex.get("x") is None or ex.get("z") is None:
                continue
            dz = ex.get("destination_zh") or ""
            de = ex.get("destination_en") or ""
            z_hits, e_hits = [], []
            for p in re.split(r"[·•/,、\s]+", dz):
                p_clean = re.sub(r"(东侧|西侧|南侧|北侧|南口|北口|东口|西口|中段|西|东|南|北)$", "", p) if any(k in p for k in ("大道", "桥湾路")) else p
                tok = clean_road_token(p_clean) or clean_road_token(p)
                if tok and tok not in z_hits:
                    z_hits.append(tok)
            for p in re.split(r"[·•/,]+", de):
                tok = clean_road_token(p)
                if tok and tok not in e_hits:
                    e_hits.append(tok)
            if not z_hits and not e_hits:
                continue
            for i in range(max(len(z_hits), len(e_hits))):
                zt = z_hits[min(i, len(z_hits) - 1)] if z_hits else None
                et = e_hits[min(i, len(e_hits) - 1)] if e_hits else None
                c_zh, c_en = canonicalize_pair(zt, et)
                if c_zh or c_en:
                    evidence.append({
                        "name_zh": c_zh,
                        "name_en": c_en,
                        "x": int(ex["x"]),
                        "y": int(ex.get("y", 64)),
                        "z": int(ex["z"]),
                        "block_id": ex.get("coord_source", "mtr:station_exit"),
                        "source": "mtr_exit_official",
                        "is_directional": False,
                        "weight": 6.5,
                        "raw_text": f"{st_zh} {ex.get('code')}: {dz}|{de}"[:120],
                    })

    # Harmonize bilingual halves observed across co-located signs
    en_to_zh: Dict[str, Counter] = defaultdict(Counter)
    zh_to_en: Dict[str, Counter] = defaultdict(Counter)
    for ev in evidence:
        if ev["name_zh"] and ev["name_en"]:
            en_to_zh[ev["name_en"].lower()][ev["name_zh"]] += 1
            zh_to_en[ev["name_zh"]][ev["name_en"]] += 1
    for ev in evidence:
        if ev["name_zh"] and not ev["name_en"] and ev["name_zh"] in zh_to_en:
            ev["name_en"] = zh_to_en[ev["name_zh"]].most_common(1)[0][0]
        elif ev["name_en"] and not ev["name_zh"] and ev["name_en"].lower() in en_to_zh:
            ev["name_zh"] = en_to_zh[ev["name_en"].lower()].most_common(1)[0][0]

    return evidence


# ---------------------------------------------------------------------------
# 3. Collinear Corridor Merging (33,050 segments -> Continuous Corridors)
# ---------------------------------------------------------------------------
def _end_tangent(seg: Dict[str, Any], at_start: bool) -> Tuple[float, float]:
    pts = seg["polyline"]
    if len(pts) < 2:
        return (1.0, 0.0)
    if at_start:
        p0 = pts[0]
        p1 = pts[min(len(pts) - 1, 3)]
        for p in pts[1:]:
            if math.hypot(p[0] - p0[0], p[2] - p0[2]) >= 8.0:
                p1 = p
                break
        dx, dz = p1[0] - p0[0], p1[2] - p0[2]
    else:
        p0 = pts[-1]
        p1 = pts[max(0, len(pts) - 4)]
        for p in reversed(pts[:-1]):
            if math.hypot(p[0] - p0[0], p[2] - p0[2]) >= 8.0:
                p1 = p
                break
        dx, dz = p1[0] - p0[0], p1[2] - p0[2]
    L = math.hypot(dx, dz)
    return (dx / L, dz / L) if L > 1e-6 else (1.0, 0.0)


def _hierarchy_group(arch: str) -> str:
    if arch in ("automobility_highway", "bridge_viaduct", "road_tunnel_underpass", "ramp_sloped_hill"):
        return "arterial_or_struct"
    if arch in ("urban_marked_avenue", "historic_masonry_street"):
        return "urban_road"
    if arch in ("froglight_promenade", "pedestrian_footpath_plaza"):
        return "pedestrian"
    return "canal"


def _can_chain(seg_a: Dict[str, Any], seg_b: Dict[str, Any], ang: float) -> bool:
    ha = _hierarchy_group(seg_a["archetype"])
    hb = _hierarchy_group(seg_b["archetype"])
    if seg_a["cluster_id"] != seg_b["cluster_id"]:
        if not (ha in ("arterial_or_struct", "urban_road") and hb in ("arterial_or_struct", "urban_road")):
            return False
    if ha != hb:
        if {ha, hb} == {"arterial_or_struct", "urban_road"}:
            # Allow seamless transitions (e.g. avenue <-> bridge/tunnel/highway) when nearly collinear
            wa, wb = seg_a["width_mean_m"], seg_b["width_mean_m"]
            if max(wa, wb) / max(min(wa, wb), 1.0) > (4.0 if ang <= 18.0 else 2.6):
                return False
        else:
            return False
    return True


def _precompute_seg_signs_and_boundaries(
    segments: List[Dict[str, Any]],
    evidence: List[Dict[str, Any]],
) -> Tuple[Dict[str, str], Optional[cKDTree]]:
    """
    Pre-bind high-confidence direct signs onto raw segments and locate physical
    road-name transition boundaries (`|---` / `---|` or co-located distinct street
    plaques within 12m, e.g. 买黄金路 vs 柱树大道 at (28,71,32)) so collinear
    corridor merging NEVER merges two differently named streets across a real sign boundary!
    """
    pts: List[List[float]] = []
    pt_sid: List[str] = []
    for s in segments:
        poly = s.get("polyline") or []
        if not poly:
            continue
        p0 = poly[0]
        pts.append([float(p0[0]), float(p0[1]) * 1.6, float(p0[2])])
        pt_sid.append(s["id"])
        for a, b in zip(poly, poly[1:]):
            seg_d = math.hypot(b[0] - a[0], b[2] - a[2])
            steps = max(1, int(math.ceil(seg_d / 6.0)))
            for k in range(1, steps + 1):
                t = k / steps
                pts.append([
                    a[0] + (b[0] - a[0]) * t,
                    (a[1] + (b[1] - a[1]) * t) * 1.6,
                    a[2] + (b[2] - a[2]) * t,
                ])
                pt_sid.append(s["id"])

    if not pts:
        return {}, None
    tree = cKDTree(np.array(pts, dtype=np.float64))

    seg_votes: Dict[str, Counter] = defaultdict(Counter)
    direct_evs = [
        ev for ev in evidence
        if ev["name_zh"] and not ev.get("is_directional") and ev["source"] in ("vanilla_sign", "clicksigns", "mtr_gantry")
    ]
    boundary_pts: List[List[float]] = []
    # 1) Explicit `|---` or `---|` road-end/transition markers on signs
    for ev in direct_evs:
        rt = ev.get("raw_text") or ""
        if "|---" in rt or "---|" in rt or "¦---" in rt or "---¦" in rt:
            boundary_pts.append([float(ev["x"]), float(ev["z"])])
    # 2) Co-located signs with DIFFERENT road names within <= 10m (e.g. (28,71,32) & (28,72,32))
    if direct_evs:
        ev_xz = np.array([[ev["x"], ev["z"]] for ev in direct_evs], dtype=np.float64)
        ev_tree = cKDTree(ev_xz)
        for i, k in ev_tree.query_pairs(r=10.0):
            if direct_evs[i]["name_zh"] != direct_evs[k]["name_zh"] and abs(direct_evs[i]["y"] - direct_evs[k]["y"]) <= 8:
                boundary_pts.append([
                    0.5 * (direct_evs[i]["x"] + direct_evs[k]["x"]),
                    0.5 * (direct_evs[i]["z"] + direct_evs[k]["z"]),
                ])

    for ev in direct_evs:
        q = np.array([ev["x"], ev["y"] * 1.6, ev["z"]], dtype=np.float64)
        idxs = tree.query_ball_point(q, r=20.0)
        if not idxs:
            continue
        best_d: Dict[str, float] = {}
        for ii in idxs:
            sid = pt_sid[ii]
            d = math.hypot(pts[ii][0] - q[0], pts[ii][2] - q[2])
            if sid not in best_d or d < best_d[sid]:
                best_d[sid] = d
        for sid, d in best_d.items():
            seg_votes[sid][ev["name_zh"]] += ev["weight"] / (1.0 + d / 6.0)

    seg_name: Dict[str, str] = {}
    for sid, vc in seg_votes.items():
        top = vc.most_common(2)
        if top[0][1] >= 3.5 and (len(top) == 1 or top[0][1] >= top[1][1] * 1.45):
            seg_name[sid] = top[0][0]

    bnd_tree = cKDTree(np.array(boundary_pts, dtype=np.float64)) if boundary_pts else None
    return seg_name, bnd_tree


def merge_into_corridors(
    segments: List[Dict[str, Any]],
    junctions: List[Dict[str, Any]],
    evidence: Optional[List[Dict[str, Any]]] = None,
) -> Tuple[List[Dict[str, Any]], Dict[str, str]]:
    seg_by_id = {s["id"]: s for s in segments}
    junc_by_id = {j["id"]: j for j in junctions}
    seg_sign_name, bnd_tree = _precompute_seg_signs_and_boundaries(segments, evidence or [])
    paired_end: Dict[Tuple[str, bool], Tuple[str, bool]] = {}

    for j in junctions:
        jid = j["id"]
        inc_ids = j.get("connected_segments") or []
        if len(inc_ids) < 2:
            continue
        at_name_boundary = False
        if bnd_tree is not None:
            bd, _ = bnd_tree.query([float(j["x"]), float(j["z"])])
            if bd <= 12.0:
                at_name_boundary = True
        ends: List[Tuple[str, bool, Tuple[float, float]]] = []
        for sid in inc_ids:
            seg = seg_by_id.get(sid)
            if not seg:
                continue
            if seg["start_junction"] == jid:
                ends.append((sid, True, _end_tangent(seg, True)))
            if seg["end_junction"] == jid and seg["start_junction"] != seg["end_junction"]:
                ends.append((sid, False, _end_tangent(seg, False)))
        if len(ends) < 2:
            continue

        deg = len(ends)
        max_angle = 55.0 if deg == 2 else 32.0
        cand_pairs: List[Tuple[float, int, int]] = []
        for i in range(len(ends)):
            for k in range(i + 1, len(ends)):
                s1, _, v1 = ends[i]
                s2, _, v2 = ends[k]
                if s1 == s2:
                    continue
                n1, n2 = seg_sign_name.get(s1), seg_sign_name.get(s2)
                if n1 and n2 and n1 != n2:
                    continue
                if at_name_boundary and ((n1 and n2 and n1 != n2) or (deg >= 3 and (n1 != n2))):
                    continue
                dot = max(-1.0, min(1.0, -(v1[0] * v2[0] + v1[1] * v2[1])))
                ang = math.degrees(math.acos(dot))
                if ang > max_angle:
                    continue
                seg1, seg2 = seg_by_id[s1], seg_by_id[s2]
                if not _can_chain(seg1, seg2, ang):
                    continue
                w_ratio = abs(math.log((seg1["width_mean_m"] + 1.0) / (seg2["width_mean_m"] + 1.0)))
                pal_pen = 0.0 if seg1["surface_palette"] == seg2["surface_palette"] else 3.5
                arch_pen = 0.0 if seg1["archetype"] == seg2["archetype"] else 4.0
                score = ang + 6.0 * w_ratio + pal_pen + arch_pen
                cand_pairs.append((score, i, k))

        cand_pairs.sort(key=lambda x: x[0])
        used: Set[int] = set()
        for _, i, k in cand_pairs:
            if i in used or k in used:
                continue
            used.add(i)
            used.add(k)
            e1 = (ends[i][0], ends[i][1])
            e2 = (ends[k][0], ends[k][1])
            paired_end[e1] = e2
            paired_end[e2] = e1

    visited: Set[str] = set()
    corridors: List[Dict[str, Any]] = []
    seg_to_corr: Dict[str, str] = {}

    def walk_chain(start_sid: str) -> List[Tuple[str, bool]]:
        cur = start_sid
        cur_forward = True
        seen_local = {cur}
        while True:
            entry_end = (cur, True if cur_forward else False)
            nxt = paired_end.get(entry_end)
            if not nxt or nxt[0] in seen_local:
                break
            seen_local.add(nxt[0])
            cur = nxt[0]
            cur_forward = not nxt[1]

        chain: List[Tuple[str, bool]] = [(cur, cur_forward)]
        seen_fwd = {cur}
        while True:
            exit_end = (cur, False if cur_forward else True)
            nxt = paired_end.get(exit_end)
            if not nxt or nxt[0] in seen_fwd:
                break
            seen_fwd.add(nxt[0])
            cur = nxt[0]
            cur_forward = nxt[1]
            chain.append((cur, cur_forward))
        return chain

    for seg in sorted(segments, key=lambda s: (-s["length_m"], s["id"])):
        sid = seg["id"]
        if sid in visited:
            continue
        chain = walk_chain(sid)
        for c_sid, _ in chain:
            visited.add(c_sid)

        cid = f"RD{len(corridors) + 1:05d}"
        ordered_sids = [c_sid for c_sid, _ in chain]
        for c_sid in ordered_sids:
            seg_to_corr[c_sid] = cid

        poly: List[List[int]] = []
        total_len = 0.0
        w_sum = 0.0
        w_max = 0.0
        y_min, y_max = 9999, -9999
        arch_len: Counter = Counter()
        geom_len: Counter = Counter()
        pal_len: Counter = Counter()
        cl_len: Counter = Counter()
        pass_len: Counter = Counter()
        juncs_touched: List[str] = []
        juncs_seen: Set[str] = set()
        has_markings = has_slope = has_tram = False

        for c_sid, fwd in chain:
            s = seg_by_id[c_sid]
            pts = s["polyline"] if fwd else list(reversed(s["polyline"]))
            if poly and pts and poly[-1] == pts[0]:
                poly.extend(pts[1:])
            else:
                poly.extend(pts)
            L = float(s["length_m"])
            total_len += L
            w_sum += float(s["width_mean_m"]) * L
            w_max = max(w_max, float(s["width_max_m"]))
            y_min = min(y_min, int(s["y_min"]))
            y_max = max(y_max, int(s["y_max"]))
            arch_len[s["archetype"]] += L
            geom_len[s["geometry_type"]] += L
            pal_len[s["surface_palette"]] += L
            cl_len[s["cluster_id"]] += L
            pass_len[s["passability"]] += L
            has_markings = has_markings or bool(s.get("has_lane_markings"))
            has_slope = has_slope or bool(s.get("has_automobility_slope"))
            has_tram = has_tram or bool(s.get("has_tram_rail"))
            for jid in (s["start_junction"], s["end_junction"]):
                if jid not in juncs_seen:
                    juncs_seen.add(jid)
                    juncs_touched.append(jid)

        xs = [p[0] for p in poly]
        ys = [p[1] for p in poly]
        zs = [p[2] for p in poly]
        dom_arch = arch_len.most_common(1)[0][0]
        dom_geom = geom_len.most_common(1)[0][0]
        dom_pal = pal_len.most_common(1)[0][0]
        dom_cl = cl_len.most_common(1)[0][0]
        dom_pass = pass_len.most_common(1)[0][0]

        dx = poly[-1][0] - poly[0][0]
        dz = poly[-1][2] - poly[0][2]
        chord = math.hypot(dx, dz)
        if chord < 8.0 or (total_len > 2.2 * max(chord, 1.0) and total_len > 120.0):
            orient = "CURVED_OR_RING"
            heading = 0.0
        else:
            ang = math.degrees(math.atan2(dz, dx)) % 180.0
            heading = round(ang, 1)
            if ang < 22.5 or ang >= 157.5:
                orient = "E-W"
            elif 67.5 <= ang < 112.5:
                orient = "N-S"
            elif 22.5 <= ang < 67.5:
                orient = "NW-SE"
            else:
                orient = "NE-SW"

        intersections = [jid for jid in juncs_touched if junc_by_id.get(jid, {}).get("degree", 0) >= 3]
        corridors.append({
            "road_id": cid,
            "cluster_id": dom_cl,
            "clusters_spanned": [c for c, _ in cl_len.most_common()],
            "segment_ids": ordered_sids,
            "segment_count": len(ordered_sids),
            "archetype": dom_arch,
            "geometry_type": dom_geom,
            "surface_palette": dom_pal,
            "passability": dom_pass,
            "drivable": dom_pass in ("drivable_standard", "drivable_offroad_only"),
            "has_lane_markings": has_markings,
            "has_automobility_slope": has_slope,
            "has_tram_rail": has_tram,
            "length_m": round(total_len, 1),
            "width_mean_m": round(w_sum / max(total_len, 1e-6), 1),
            "width_max_m": round(w_max, 1),
            "y_min": y_min,
            "y_max": y_max,
            "y_mean": round(sum(ys) / max(len(ys), 1), 1),
            "bbox": [min(xs), y_min, min(zs), max(xs), y_max, max(zs)],
            "orientation": orient,
            "heading_deg": heading,
            "junction_ids": juncs_touched,
            "intersection_count": len(intersections),
            "polyline": poly,
            "name_status": "UNNAMED",
            "name_origin": "UNNAMED",
            "name_zh": "",
            "name_en": "",
            "display_name": "",
            "naming_basis": "",
            "sign_evidence": [],
            "connected_exits": [],
        })

    return corridors, seg_to_corr


# ---------------------------------------------------------------------------
# 4. Bind Existing Signs & Propagate Along Continuous Corridors (up to 8 hops)
# ---------------------------------------------------------------------------
def bind_signs_and_propagate(
    corridors: List[Dict[str, Any]],
    junctions: List[Dict[str, Any]],
    seg_to_corr: Dict[str, str],
    evidence: List[Dict[str, Any]],
) -> None:
    sample_pts: List[List[float]] = []
    sample_cidx: List[int] = []
    Y_SCALE = 1.6

    for cidx, corr in enumerate(corridors):
        pts = corr["polyline"]
        if not pts:
            continue
        prev = pts[0]
        sample_pts.append([float(prev[0]), float(prev[1]) * Y_SCALE, float(prev[2])])
        sample_cidx.append(cidx)
        for p in pts[1:]:
            seg_d = math.hypot(p[0] - prev[0], p[2] - prev[2])
            steps = max(1, int(math.ceil(seg_d / 6.0)))
            for k in range(1, steps + 1):
                t = k / steps
                sample_pts.append([
                    prev[0] + (p[0] - prev[0]) * t,
                    (prev[1] + (p[1] - prev[1]) * t) * Y_SCALE,
                    prev[2] + (p[2] - prev[2]) * t,
                ])
                sample_cidx.append(cidx)
            prev = p

    pts_arr = np.array(sample_pts, dtype=np.float64)
    cidx_arr = np.array(sample_cidx, dtype=np.int32)
    tree = cKDTree(pts_arr)

    votes: Dict[int, Dict[Tuple[str, str], List[Any]]] = defaultdict(dict)
    for ev in evidence:
        q = np.array([ev["x"], ev["y"] * Y_SCALE, ev["z"]], dtype=np.float64)
        radius = 48.0 if ev["source"] == "clicksigns" else (34.0 if ev["source"] == "vanilla_sign" else 40.0)
        idxs = tree.query_ball_point(q, r=radius)
        if not idxs:
            continue
        best_d_by_c: Dict[int, float] = {}
        for ii in idxs:
            ci = int(cidx_arr[ii])
            dx = pts_arr[ii, 0] - q[0]
            dy = (pts_arr[ii, 1] - q[1]) / Y_SCALE
            dz = pts_arr[ii, 2] - q[2]
            d3 = math.sqrt(dx * dx + dz * dz + (1.5 * dy) ** 2)
            if ci not in best_d_by_c or d3 < best_d_by_c[ci]:
                best_d_by_c[ci] = d3

        ranked = []
        for ci, d3 in best_d_by_c.items():
            c = corridors[ci]
            if ev.get("drivable_only") and not c["drivable"] and c["width_mean_m"] < 4.5:
                continue
            bonus = 1.0
            if ev["source"] == "clicksigns":
                if c["archetype"] in ("automobility_highway", "bridge_viaduct", "road_tunnel_underpass", "ramp_sloped_hill"):
                    bonus = 1.65
                elif not c["drivable"]:
                    bonus = 0.25
            elif ev["source"] == "mtr_gantry":
                if c["archetype"] in ("automobility_highway", "bridge_viaduct", "road_tunnel_underpass", "ramp_sloped_hill", "urban_marked_avenue"):
                    bonus = 1.45
                elif c["archetype"] == "froglight_promenade":
                    bonus = 1.15
            elif ev["source"] in ("vanilla_sign", "mtr_exit_official"):
                if c["length_m"] >= 60.0:
                    bonus = 1.25
            # Elevation guard: ONLY prevent surface road/exit signs (Y in 60..76) from jumping UP onto
            # high elevated expressways (y_min >= 79); allow underground concourse exits (Y < 58) to bind surface streets!
            dy_c = min(abs(ev["y"] - c["y_min"]), abs(ev["y"] - c["y_max"]))
            if c["y_min"] <= ev["y"] <= c["y_max"]:
                dy_c = 0.0
            if ev["y"] >= 60 and c["y_min"] >= 79 and dy_c > 7.5 and ev["source"] in ("mtr_exit_official", "mtr_gantry", "vanilla_sign"):
                if ev["name_zh"] not in ("鲤湖湾环线快速", "城南大道", "鲤湖快速路", "城湾大道"):
                    bonus *= 0.15
            len_bonus = min(1.6, 0.7 + math.log10(max(c["length_m"], 5.0)) * 0.35)
            score = ev["weight"] * bonus * len_bonus / (1.0 + d3 / 10.0)
            ranked.append((score, d3, ci))
        if not ranked:
            continue
        ranked.sort(reverse=True)
        top_score = ranked[0][0]
        for rank_i, (sc, d3, ci) in enumerate(ranked[:2]):
            if rank_i > 0 and sc < top_score * 0.78:
                continue
            nk = (ev["name_zh"], ev["name_en"])
            if nk not in votes[ci]:
                votes[ci][nk] = [0.0, []]
            votes[ci][nk][0] += sc
            votes[ci][nk][1].append({
                "x": ev["x"], "y": ev["y"], "z": ev["z"],
                "block_id": ev["block_id"],
                "source": ev["source"],
                "dist_m": round(d3, 1),
                "raw_text": ev["raw_text"],
            })

    for ci, cmap in votes.items():
        best_key, best_val = max(cmap.items(), key=lambda kv: kv[1][0])
        if best_val[0] >= 2.2:
            c = corridors[ci]
            nz, ne = best_key
            uniq_evs = []
            seen_xyz = set()
            for e in sorted(best_val[1], key=lambda x: (0 if x["source"] == "clicksigns" else 1, x["dist_m"])):
                k = (e["x"], e["y"], e["z"])
                if k not in seen_xyz:
                    seen_xyz.add(k)
                    uniq_evs.append(e)
            c["name_status"] = "EXISTING"
            c["name_origin"] = "DIRECT_SIGN"
            c["name_zh"] = nz
            c["name_en"] = ne
            c["display_name"] = f"{nz} ({ne})" if (nz and ne) else (nz or ne)
            c["sign_evidence"] = uniq_evs[:12]
            top_e = uniq_evs[0]
            c["naming_basis"] = f"实景路牌/官方站口绑定 ({len(uniq_evs)} 处依据，如 {top_e['block_id']} @ ({top_e['x']},{top_e['y']},{top_e['z']}))"

    # Step 4b: Sparse-Sign Trunk Continuity Engine (bridge gaps across bridges/tunnels/viaducts/ramps/twin carriageways)
    corr_by_id = {c["road_id"]: c for c in corridors}
    junc_corrs: Dict[str, Set[str]] = defaultdict(set)
    for j in junctions:
        for sid in j.get("connected_segments", []):
            cid = seg_to_corr.get(sid)
            if cid:
                junc_corrs[j["id"]].add(cid)

    _bridge_sparse_sign_trunks(corridors, corr_by_id, junc_corrs, evidence)

    # Step 4c: Multi-hop propagation along collinear continuous corridors (up to 8 hops)
    for _hop in range(8):
        updates: List[Tuple[str, Dict[str, Any]]] = []
        for c in corridors:
            if c["name_status"] != "UNNAMED" or c["length_m"] < 18.0:
                continue
            cand_votes: Counter = Counter()
            cand_src: Dict[Tuple[str, str], Dict[str, Any]] = {}
            for jid in c["junction_ids"]:
                for ncid in junc_corrs.get(jid, ()):
                    if ncid == c["road_id"]:
                        continue
                    nc = corr_by_id[ncid]
                    if nc["name_status"] != "EXISTING":
                        continue
                    ha, hb = _hierarchy_group(c["archetype"]), _hierarchy_group(nc["archetype"])
                    if ha != hb and {ha, hb} != {"arterial_or_struct", "urban_road"}:
                        continue
                    w_lim = 3.8 if (ha == "arterial_or_struct" and hb == "arterial_or_struct") else 2.4
                    if max(c["width_mean_m"], nc["width_mean_m"]) / max(min(c["width_mean_m"], nc["width_mean_m"]), 1.0) > w_lim:
                        continue
                    if c["orientation"] != "CURVED_OR_RING" and nc["orientation"] != "CURVED_OR_RING":
                        diff = abs(c["heading_deg"] - nc["heading_deg"])
                        diff = min(diff, 180.0 - diff)
                        if diff > (30.0 if ha == "arterial_or_struct" else 22.0):
                            continue
                    nk = (nc["name_zh"], nc["name_en"])
                    cand_votes[nk] += nc["length_m"]
                    cand_src[nk] = nc
            if cand_votes:
                nk, _ = cand_votes.most_common(1)[0]
                updates.append((c["road_id"], cand_src[nk]))
        if not updates:
            break
        for cid, src in updates:
            c = corr_by_id[cid]
            c["name_status"] = "EXISTING"
            c["name_origin"] = "CORRIDOR_PROPAGATED"
            c["name_zh"] = src["name_zh"]
            c["name_en"] = src["name_en"]
            c["display_name"] = src["display_name"]
            c["sign_evidence"] = src["sign_evidence"][:4]
            c["naming_basis"] = f"沿同向连续走廊自 {src['road_id']} ({src['display_name']}) 顺延贯通"

    # Step 4d: Universal Tunnel & Underpass Name Inheritance from EXISTING parent roads
    # ("不要给一部分隧道另外取名了，直接沿用原来的名字即可")
    n_tun_ex = _inherit_tunnel_names(corridors, corr_by_id, junc_corrs, allowed_statuses=("EXISTING",))
    print(f"    Tunnel/underpass inheritance (from EXISTING roads): {n_tun_ex} corridors inherited parent road names")


def _is_tunnel_or_underpass(c: Dict[str, Any]) -> bool:
    return (
        c.get("geometry_type") in ("road_tunnel", "underpass", "underwater_glass_tunnel")
        or c.get("archetype") == "road_tunnel_underpass"
    )


def _compute_corridor_components(
    corridors: List[Dict[str, Any]],
    junc_corrs: Dict[str, Set[str]],
) -> Tuple[Dict[str, int], Dict[str, float]]:
    """Compute connected-component edge counts and total length (m) for each corridor."""
    adj: Dict[str, Set[str]] = defaultdict(set)
    for cids in junc_corrs.values():
        cl = list(cids)
        for i in range(len(cl)):
            for j in range(i + 1, len(cl)):
                adj[cl[i]].add(cl[j])
                adj[cl[j]].add(cl[i])
    corr_by_id = {c["road_id"]: c for c in corridors}
    comp_edges: Dict[str, int] = {}
    comp_len: Dict[str, float] = {}
    visited: Set[str] = set()
    for c in corridors:
        cid0 = c["road_id"]
        if cid0 in visited:
            continue
        q = [cid0]
        visited.add(cid0)
        members = []
        tot_seg = 0
        tot_len = 0.0
        while q:
            u = q.pop()
            members.append(u)
            cu = corr_by_id.get(u)
            if cu is not None:
                tot_seg += max(1, len(cu.get("segment_ids") or ()))
                tot_len += float(cu.get("length_m") or 0.0)
            for nb in adj.get(u, ()):
                if nb not in visited:
                    visited.add(nb)
                    q.append(nb)
        for m in members:
            comp_edges[m] = tot_seg
            comp_len[m] = tot_len
    return comp_edges, comp_len


def _inherit_tunnel_names(
    corridors: List[Dict[str, Any]],
    corr_by_id: Dict[str, Dict[str, Any]],
    junc_corrs: Dict[str, Set[str]],
    allowed_statuses: Tuple[str, ...] = ("EXISTING",),
) -> int:
    """
    Universal Tunnel & Underpass Name-Inheritance Rule (server-wide C01..C16):
    Whenever an unsigned road_tunnel / underpass / underwater_glass_tunnel continues
    or meets a named road at either portal (via junction OR portal proximity <= 55m
    with matching elevation), inherit that parent road's exact name instead of
    inventing a separate `[拟·XX隧道 / XX下穿道]` name!
    """
    comp_edges, _ = _compute_corridor_components(corridors, junc_corrs)
    total_inherited = 0
    for _pass in range(3):
        # Build dense 6m-interpolated KD-tree of all eligible named parent roads
        parent_pts: List[List[float]] = []
        parent_cids: List[str] = []
        Y_W = 2.0
        for p in corridors:
            if p["name_status"] not in allowed_statuses or not p["name_zh"]:
                continue
            if p.get("name_origin") == "RAIL_VIADUCT_EXCLUDED":
                continue
            poly = p.get("polyline") or []
            if not poly:
                continue
            prev = poly[0]
            parent_pts.append([float(prev[0]), float(prev[1]) * Y_W, float(prev[2])])
            parent_cids.append(p["road_id"])
            for pt in poly[1:]:
                sd = math.hypot(pt[0] - prev[0], pt[2] - prev[2])
                steps = max(1, int(math.ceil(sd / 6.0)))
                for k in range(1, steps + 1):
                    t = k / steps
                    parent_pts.append([
                        prev[0] + (pt[0] - prev[0]) * t,
                        (prev[1] + (pt[1] - prev[1]) * t) * Y_W,
                        prev[2] + (pt[2] - prev[2]) * t,
                    ])
                    parent_cids.append(p["road_id"])
                prev = pt
        if not parent_pts:
            break
        pt_arr = np.array(parent_pts, dtype=np.float64)
        p_tree = cKDTree(pt_arr)

        updates: List[Tuple[str, Dict[str, Any]]] = []
        for c in corridors:
            if c["name_status"] != "UNNAMED" or not _is_tunnel_or_underpass(c):
                continue
            if c.get("name_origin") == "RAIL_VIADUCT_EXCLUDED":
                continue
            poly = c.get("polyline") or []
            if len(poly) < 2:
                continue

            cand_scores: Dict[str, float] = defaultdict(float)
            cand_obj: Dict[str, Dict[str, Any]] = {}

            # 1) Direct junction neighbors (highest trust!)
            for jid in c["junction_ids"]:
                for ncid in junc_corrs.get(jid, ()):
                    if ncid == c["road_id"]:
                        continue
                    nc = corr_by_id[ncid]
                    if nc["name_status"] not in allowed_statuses or not nc["name_zh"]:
                        continue
                    # Strongly prefer non-tunnel surface/bridge/highway parents & EXISTING status
                    st_mult = 2.0 if nc["name_status"] == "EXISTING" else 1.0
                    nt_mult = 1.4 if not _is_tunnel_or_underpass(nc) else 0.9
                    hd_mult = 1.0
                    if c["orientation"] != "CURVED_OR_RING" and nc["orientation"] != "CURVED_OR_RING":
                        hd = abs(c["heading_deg"] - nc["heading_deg"])
                        hd = min(hd, 180.0 - hd)
                        hd_mult = 1.35 if hd <= 28.0 else (0.95 if hd <= 55.0 else 0.65)
                    sc = 120.0 * st_mult * nt_mult * hd_mult * min(1.5, 0.8 + math.log10(max(nc["length_m"], 10.0)) * 0.25)
                    cand_scores[ncid] += sc
                    cand_obj[ncid] = nc

            # 2) Portal proximity continuation at BOTH ends (p0 and p1)
            # Covers portal/ramp transitions where covered tunnel voxels didn't share a junction vertex
            p0, p1 = poly[0], poly[-1]
            t0_out = (-_end_tangent(c, True)[0], -_end_tangent(c, True)[1])
            t1_out = (-_end_tangent(c, False)[0], -_end_tangent(c, False)[1])
            search_r = 55.0 if c["length_m"] >= 45.0 else 42.0
            for ep, tout in ((p0, t0_out), (p1, t1_out)):
                q = np.array([float(ep[0]), float(ep[1]) * Y_W, float(ep[2])], dtype=np.float64)
                idxs = p_tree.query_ball_point(q, r=search_r)
                if not idxs:
                    continue
                best_d_by_p: Dict[str, Tuple[float, float, float]] = {}  # pid -> (d2, dy, dot_align)
                for ii in idxs:
                    pid = parent_cids[ii]
                    if pid == c["road_id"]:
                        continue
                    dx = pt_arr[ii, 0] - q[0]
                    dy = abs((pt_arr[ii, 1] - q[1]) / Y_W)
                    dz = pt_arr[ii, 2] - q[2]
                    # Layer 2 (#239): never paste surface EXISTING street names across |dy| > 8 onto isolated underground stubs
                    if dy > 16.0 or (comp_edges.get(c["road_id"], 1) <= 10 and dy > 8.0):
                        continue
                    d2 = math.hypot(dx, dz)
                    if d2 > search_r:
                        continue
                    dot_a = (dx * tout[0] + dz * tout[1]) / max(d2, 1.0) if d2 >= 3.0 else 1.0
                    eff = d2 + 1.8 * dy
                    if pid not in best_d_by_p or eff < best_d_by_p[pid][0] + 1.8 * best_d_by_p[pid][1]:
                        best_d_by_p[pid] = (d2, dy, dot_a)
                for pid, (d2, dy, dot_a) in best_d_by_p.items():
                    nc = corr_by_id[pid]
                    # For long tunnels (> 180m) with a > 25m gap, require roughly compatible direction or close portal
                    if c["length_m"] > 180.0 and d2 > 28.0 and dot_a < -0.15:
                        continue
                    st_mult = 2.0 if nc["name_status"] == "EXISTING" else 1.0
                    nt_mult = 1.45 if not _is_tunnel_or_underpass(nc) else 0.75
                    align_mult = 1.25 if dot_a >= 0.35 else (1.0 if dot_a >= -0.15 else 0.65)
                    sc = 60.0 * st_mult * nt_mult * align_mult / (1.0 + (d2 + 1.6 * dy) / 10.0)
                    cand_scores[pid] += sc
                    cand_obj[pid] = nc

            if not cand_scores:
                continue
            # Aggregate by canonical road name so two segments of the same road reinforce each other
            name_scores: Dict[Tuple[str, str], float] = defaultdict(float)
            name_best_parent: Dict[Tuple[str, str], Tuple[float, Dict[str, Any]]] = {}
            for pid, sc in cand_scores.items():
                nc = cand_obj[pid]
                nk = (nc["name_zh"], nc["name_en"])
                name_scores[nk] += sc
                if nk not in name_best_parent or sc > name_best_parent[nk][0]:
                    name_best_parent[nk] = (sc, nc)
            best_nk, best_sc = max(name_scores.items(), key=lambda kv: kv[1])
            if best_sc >= 22.0:
                updates.append((c["road_id"], name_best_parent[best_nk][1]))

        if not updates:
            break
        for cid, parent in updates:
            c = corr_by_id[cid]
            c["name_status"] = parent["name_status"]
            c["name_origin"] = "TUNNEL_INHERITED"
            c["name_zh"] = parent["name_zh"]
            c["name_en"] = parent["name_en"]
            c["display_name"] = parent["display_name"]
            if parent.get("sign_evidence"):
                c["sign_evidence"] = parent["sign_evidence"][:4]
            c["naming_basis"] = f"沿用衔接道路 {parent['road_id']} ({parent['display_name']}) 原路名（隧道/下穿段不另取名）"
            total_inherited += 1
    return total_inherited


def _bridge_sparse_sign_trunks(
    corridors: List[Dict[str, Any]],
    corr_by_id: Dict[str, Dict[str, Any]],
    junc_corrs: Dict[str, Set[str]],
    evidence: List[Dict[str, Any]],
) -> None:
    """
    Bridge continuous highway/arterial trunks between sparse physical signs across
    bridge/tunnel/viaduct/interchange geometry gaps and parallel twin carriageways.
    Crucially fixes Governor-style sparse signage in Leewoowae State (where signs
    only appear at key interchanges/portals miles apart!).
    """
    TRUNK_ARCHS = {
        "automobility_highway", "bridge_viaduct", "road_tunnel_underpass",
        "ramp_sloped_hill", "urban_marked_avenue",
    }

    # Focus trunk proximity graph on drivable/structural corridors >= 20m (plus froglight >= 80m for Xueze/Univ S)
    trunk_ids: List[str] = []
    trunk_set: Set[str] = set()
    for c in corridors:
        if c["length_m"] < 20.0:
            continue
        # Exclude narrow Y>=86 Z=-764 rail viaduct artifacts from road trunk graph
        b = c["bbox"]
        cz_mid = (b[2] + b[5]) / 2.0
        if -3400 <= (b[0] + b[3]) / 2.0 <= -2100 and abs(cz_mid + 764.0) <= 10.0 and c["y_min"] >= 85 and c["width_mean_m"] <= 4.5:
            continue
        if c["archetype"] in TRUNK_ARCHS or (c["archetype"] == "froglight_promenade" and c["length_m"] >= 80.0):
            trunk_ids.append(c["road_id"])
            trunk_set.add(c["road_id"])

    # Precompute corridor endpoints & outward tangents
    end_pts: List[List[float]] = []
    end_meta: List[Tuple[str, bool, float, float, float, float]] = []  # (cid, is_start, x, y, z, tx, tz)
    ep_info: Dict[str, Tuple[Tuple[float, float, float], Tuple[float, float, float]]] = {}
    for cid in trunk_ids:
        c = corr_by_id[cid]
        pts = c["polyline"]
        if len(pts) < 2:
            continue
        p0, p1 = pts[0], pts[-1]
        # Tangent pointing OUTWARD from endpoint
        t0_in = _end_tangent(c, True)
        t1_in = _end_tangent(c, False)
        ep_info[cid] = ((p0[0], p0[1], p0[2]), (p1[0], p1[1], p1[2]))
        end_pts.append([p0[0], p0[2]])
        end_meta.append((cid, True, float(p0[0]), float(p0[1]), float(p0[2]), -t0_in[0], -t0_in[1]))
        end_pts.append([p1[0], p1[2]])
        end_meta.append((cid, False, float(p1[0]), float(p1[1]), float(p1[2]), -t1_in[0], -t1_in[1]))

    # Build adjacency graph: adj[cid] = dict(nbr_cid -> edge_cost)
    adj: Dict[str, Dict[str, float]] = defaultdict(dict)

    def add_edge(u: str, v: str, cost: float) -> None:
        if u == v:
            return
        if v not in adj[u] or cost < adj[u][v]:
            adj[u][v] = cost
            adj[v][u] = cost

    # Edge Type 1: Direct junction connections (relaxed width/angle across arterial transitions!)
    for jid, cids in junc_corrs.items():
        tcids = [cid for cid in cids if cid in trunk_set]
        for i in range(len(tcids)):
            for k in range(i + 1, len(tcids)):
                u, v = tcids[i], tcids[k]
                cu, cv = corr_by_id[u], corr_by_id[v]
                if max(cu["width_mean_m"], cv["width_mean_m"]) / max(min(cu["width_mean_m"], cv["width_mean_m"]), 1.0) > 6.0:
                    continue
                add_edge(u, v, 12.0 + 0.15 * min(cu["length_m"], cv["length_m"]))

    # Edge Type 2: Portal / bridge abutment / interchange gap edges (<= 145m)
    if end_pts:
        ep_arr = np.array(end_pts, dtype=np.float64)
        ep_tree = cKDTree(ep_arr)
        pairs = ep_tree.query_pairs(r=145.0)
        for i, k in pairs:
            cid1, _, x1, y1, z1, tx1, tz1 = end_meta[i]
            cid2, _, x2, y2, z2, tx2, tz2 = end_meta[k]
            if cid1 == cid2:
                continue
            if abs(y1 - y2) > 20.0:
                continue
            dx, dz = x2 - x1, z2 - z1
            dist = math.hypot(dx, dz)
            if dist < 1e-3:
                add_edge(cid1, cid2, 8.0)
                continue
            ux, uz = dx / dist, dz / dist
            # Check smooth continuation: outward tangents roughly point toward the gap
            d1 = tx1 * ux + tz1 * uz
            d2 = -(tx2 * ux + tz2 * uz)
            if dist <= 40.0 or (d1 >= 0.25 and d2 >= 0.25) or (dist <= 95.0 and (d1 + d2) >= 0.55):
                c1, c2 = corr_by_id[cid1], corr_by_id[cid2]
                if c1["archetype"] == "froglight_promenade" and c2["archetype"] != "froglight_promenade" and dist > 55.0:
                    continue
                pen = (1.5 - 0.5 * (d1 + d2)) * 45.0
                add_edge(cid1, cid2, dist + max(0.0, pen))

    # Edge Type 3: Parallel twin carriageways (e.g., RD00069 & RD00085 on 城南大道)
    long_trunks = [cid for cid in trunk_ids if corr_by_id[cid]["length_m"] >= 200.0 and corr_by_id[cid]["orientation"] != "CURVED_OR_RING"]
    for i in range(len(long_trunks)):
        c1 = corr_by_id[long_trunks[i]]
        b1 = c1["bbox"]
        for k in range(i + 1, len(long_trunks)):
            c2 = corr_by_id[long_trunks[k]]
            b2 = c2["bbox"]
            if b1[3] + 50 < b2[0] or b2[3] + 50 < b1[0] or b1[5] + 50 < b2[2] or b2[5] + 50 < b1[2]:
                continue
            hd = abs(c1["heading_deg"] - c2["heading_deg"])
            if min(hd, 180.0 - hd) > 15.0:
                continue
            if abs(c1["y_mean"] - c2["y_mean"]) > 12.0:
                continue
            # Check midpoint-to-segment distance <= 45m
            m1 = c1["polyline"][len(c1["polyline"]) // 2]
            md = min(math.hypot(m1[0] - p[0], m1[2] - p[2]) for p in c2["polyline"][::3])
            if md <= 45.0:
                add_edge(c1["road_id"], c2["road_id"], 20.0 + md)

    def _dijkstra_path(src: str, dst: str, allowed_pred, max_cost: float = 2800.0) -> Optional[List[str]]:
        pq = [(0.0, src)]
        dist_map = {src: 0.0}
        prev_map: Dict[str, str] = {}
        while pq:
            d, u = heapq.heappop(pq)
            if d > dist_map.get(u, 1e18) or d > max_cost:
                continue
            if u == dst:
                path = [u]
                while u in prev_map:
                    u = prev_map[u]
                    path.append(u)
                return list(reversed(path))
            for v, w in adj.get(u, {}).items():
                if v != dst and not allowed_pred(corr_by_id[v]):
                    continue
                nd = d + w + 0.35 * corr_by_id[v]["length_m"]
                if nd < dist_map.get(v, 1e18) and nd <= max_cost:
                    dist_map[v] = nd
                    prev_map[v] = u
                    heapq.heappush(pq, (nd, v))
        return None

    def _nearest_trunk_to_xyz(x: float, y: float, z: float, pred=None, max_r: float = 160.0) -> Optional[str]:
        best_cid, best_d = None, 1e18
        for cid in trunk_ids:
            c = corr_by_id[cid]
            if pred and not pred(c):
                continue
            b = c["bbox"]
            if x < b[0] - max_r or x > b[3] + max_r or z < b[2] - max_r or z > b[5] + max_r:
                continue
            for p in c["polyline"][::2]:
                d = math.hypot(p[0] - x, p[2] - z) + 1.5 * abs(p[1] - y)
                if d < best_d:
                    best_d = d
                    best_cid = cid
        return best_cid if best_d <= max_r else None

    def _apply_trunk_bridge(cid: str, nz: str, ne: str, basis: str, ev_list: List[Dict[str, Any]], overwrite_if_in: Optional[Set[str]] = None) -> None:
        c = corr_by_id[cid]
        if c["name_status"] == "EXISTING":
            if not overwrite_if_in or c["name_zh"] not in overwrite_if_in:
                return
        c["name_status"] = "EXISTING"
        c["name_origin"] = "TRUNK_BRIDGED"
        c["name_zh"] = nz
        c["name_en"] = ne
        c["display_name"] = f"{nz} ({ne})" if (nz and ne) else (nz or ne)
        if not c["sign_evidence"]:
            c["sign_evidence"] = ev_list[:6]
        c["naming_basis"] = basis

    # Build quick evidence lookup by canonical zh name
    ev_by_zh: Dict[str, List[Dict[str, Any]]] = defaultdict(list)
    for ev in evidence:
        if ev["name_zh"]:
            ev_by_zh[ev["name_zh"]].append({
                "x": ev["x"], "y": ev["y"], "z": ev["z"],
                "block_id": ev["block_id"], "source": ev["source"],
                "dist_m": 0.0, "raw_text": ev["raw_text"],
            })

    # Pass 4b-1: Verified Governor Sparse-Sign Expressway & Arterial Continuity in Leewoowae State
    # Uses exact physical sign anchor coordinates discovered by deep scan (`leewoowae_all_labels.json`)
    # and traces real continuous paths along the extracted road graph (ZERO hallucinated spans!).
    def _is_expressway_ring_corr(c: Dict[str, Any]) -> bool:
        b = c["bbox"]
        return (
            -2400 <= (b[0] + b[3]) / 2.0 <= -150
            and -2550 <= (b[2] + b[5]) / 2.0 <= -120
            and c["archetype"] in TRUNK_ARCHS
            and c["y_max"] >= 70
        )

    def _bridge_waypoints(
        nz: str, ne: str, waypoints: List[Tuple[float, float, float]],
        pred, overwrite_names: Optional[Set[str]] = None, max_step_cost: float = 2800.0,
        basis_note: str = "",
    ) -> int:
        cids: List[str] = []
        for wx, wy, wz in waypoints:
            cid = _nearest_trunk_to_xyz(wx, wy, wz, pred=pred, max_r=170.0)
            if cid and (not cids or cids[-1] != cid):
                cids.append(cid)
        bridged = 0
        evs = ev_by_zh.get(nz, [])
        for a, b in zip(cids, cids[1:]):
            path = _dijkstra_path(a, b, allowed_pred=pred, max_cost=max_step_cost)
            if not path:
                continue
            for cid in path:
                before = (corr_by_id[cid]["name_status"], corr_by_id[cid]["name_zh"])
                _apply_trunk_bridge(
                    cid, nz, ne,
                    basis_note or f"稀疏路牌干线贯通（{nz} 实景路牌锚点连续路径）",
                    evs, overwrite_if_in=overwrite_names,
                )
                if (corr_by_id[cid]["name_status"], corr_by_id[cid]["name_zh"]) != before:
                    bridged += 1
        return bridged

    # 1) 鲤湖湾环线快速 (closed 6-node ring around Leewoo Bay!)
    ring_wps = [
        (-2185, 85, -1500),  # 平安立交
        (-1952, 80, -2475),  # 水坑岔北高架
        (-1915, 80, -2516),  # 水坑岔东北弯高架
        (-1609, 75, -2235),  # 瓶鸽溶洞西
        (-1150, 75, -2215),  # 富源山穿山隧道
        (-740, 82, -2090),   # 北山 60km/h 出口
        (-759, 86, -2015),   # 富源山南坡
        (-695, 78, -1948),   # 东北联络段
        (-476, 96, -1930),   # 东北 120km/h 实牌
        (-188, 85, -1690),   # 桃源山州界门 湖湾快速环线 北
        (-507, 86, -1171),   # 大学南高架段 (鲤湾快速环线)
        (-868, 76, -789),    # 豫园立交 / 学泽路口
        (-1015, 74, -617),   # 东南坡道段
        (-1245, 76, -311),   # 小河湾高速段
        (-1247, 89, -165),   # 南立交 Leewoowae Ring Road
        (-1859, 78, -314),   # 西南穿山隧道
        (-2073, 80, -579),   # 西南跨湾桥
        (-2165, 80, -768),   # 闭环回接平安立交西干线
    ]
    b_ring = _bridge_waypoints(
        "鲤湖湾环线快速", "Leewoowae Ring Road", ring_wps,
        pred=_is_expressway_ring_corr,
        overwrite_names={"大学南路", "鲤湖快速路"},
        max_step_cost=2200.0,
        basis_note="稀疏路牌干线贯通（连接平安立交、北山60/120km/h段、桃源山口、大学南、豫园立交、南立交 6 处实牌的闭合快速环线）",
    )

    # 2) 城南大道 / 城南快速 (twin carriageways from Li City border -3659,-1438 straight into 平安立交 -2354,-1443!)
    def _is_chengnan(c: Dict[str, Any]) -> bool:
        b = c["bbox"]
        return -3880 <= (b[0] + b[3]) / 2.0 <= -2150 and -1520 <= (b[2] + b[5]) / 2.0 <= -1380 and c["archetype"] in TRUNK_ARCHS

    b_cn = _bridge_waypoints(
        "城南大道", "South RoundCity Ave",
        [(-3788, 71, -1453), (-3166, 70, -1433), (-2354, 79, -1443), (-3107, 70, -1461), (-3788, 71, -1453)],
        pred=_is_chengnan,
        overwrite_names={"龙门大道"},
        max_step_cost=2600.0,
        basis_note="稀疏路牌干线贯通（由西侧城南快速 (-3659,71,-1438) 跨双幅高架直抵平安立交 (-2354,79,-1443) 城南大道实牌）",
    )

    # 3) 鲤湖快速路 (大角屿 -1594,-735 -> 鲤鱼岸 -1645,-433 -> 绿洞隧道 -> 南立交 -1281,-159 -> 州界隧道 -1157,25 -> 十六机场西 -1000,23 -> T2 -804,-5)
    def _is_leewoo_hwy(c: Dict[str, Any]) -> bool:
        b = c["bbox"]
        return -1720 <= (b[0] + b[3]) / 2.0 <= -780 and -870 <= (b[2] + b[5]) / 2.0 <= 60 and c["archetype"] in TRUNK_ARCHS and c["name_zh"] != "鲤湖湾环线快速"

    b_lh = _bridge_waypoints(
        "鲤湖快速路", "Leewoo Highway",
        [(-1633, 71, -852), (-1594, 79, -735), (-1645, 81, -433), (-1660, 83, -340), (-1651, 83, -153), (-1281, 89, -159), (-1154, 82, 26), (-1000, 82, 23), (-868, 82, 24)],
        pred=_is_leewoo_hwy,
        overwrite_names={"井行支路"},
        max_step_cost=1900.0,
        basis_note="稀疏路牌干线贯通（由大角屿 (-1594,79,-735) 经鲤鱼岸、南立交 (-1281,89,-159) 与州界隧道 (-1157,88,27) 贯通至十六机场西/T2）",
    )

    # 4) 湖东路 (South Interchange -1257,-175 '途径: 豫园火车站 | 终点：鲤鱼大学 | 湖东路' -> 豫园 -> 水窟 -> 环湖路/鲤大!)
    def _is_hudong(c: Dict[str, Any]) -> bool:
        b = c["bbox"]
        return -1270 <= (b[0] + b[3]) / 2.0 <= -940 and -1450 <= (b[2] + b[5]) / 2.0 <= -170 and c["archetype"] in TRUNK_ARCHS and c["name_zh"] not in ("鲤湖湾环线快速", "鲤湖快速路")

    b_hd = _bridge_waypoints(
        "湖东路", "Hudong Rd",
        [(-1235, 76, -210), (-1169, 77, -528), (-1102, 70, -823), (-1020, 75, -1156), (-962, 72, -1424)],
        pred=_is_hudong,
        max_step_cost=1600.0,
        basis_note="稀疏路牌干线贯通（依南立交实牌 (-1257,89,-175)「途径:豫园火车站·终点:鲤鱼大学·湖东路」沿东岸走廊贯通）",
    )

    # 5) 城湾大道 (NW-SE 16m boulevard through 椅子圈 -2398,-2613 into 水坑岔 -1961,-2468)
    def _is_urban_bay(c: Dict[str, Any]) -> bool:
        b = c["bbox"]
        return -2550 <= (b[0] + b[3]) / 2.0 <= -1940 and -2760 <= (b[2] + b[5]) / 2.0 <= -2440 and c["archetype"] in TRUNK_ARCHS and c["width_mean_m"] >= 10.0

    b_ub = _bridge_waypoints(
        "城湾大道", "Urban Bay Ave.",
        [(-2495, 70, -2749), (-2372, 72, -2664), (-2233, 73, -2591), (-2052, 75, -2478)],
        pred=_is_urban_bay,
        max_step_cost=1500.0,
        basis_note="稀疏路牌干线贯通（由椅子圈站官方站口 (-2398,20,-2613) 城湾大道沿连续大道贯通至水坑岔立交）",
    )

    # 6) 学泽路 (豫园环线入口 -931,-880 -> 学泽湖 -629,-492)
    def _is_xueze(c: Dict[str, Any]) -> bool:
        b = c["bbox"]
        return -1020 <= (b[0] + b[3]) / 2.0 <= -600 and -930 <= (b[2] + b[5]) / 2.0 <= -470 and c["name_zh"] not in ("鲤湖湾环线快速", "湖东路")

    b_xz = _bridge_waypoints(
        "学泽路", "Xueze Road",
        [(-931, 74, -880), (-689, 70, -788), (-629, 74, -492)],
        pred=_is_xueze,
        max_step_cost=1400.0,
        basis_note="稀疏路牌干线贯通（连接豫园 (-931,74,-880) 与学泽湖 (-629,74,-492) 两端实景龙门架牌）",
    )

    # 7) 州府路 (State Gov north -1463,-2089 -> State Gov -1438,-1906 -> RD01149 lake tunnel -> Bin'oeden)
    def _is_stategov(c: Dict[str, Any]) -> bool:
        b = c["bbox"]
        return -1630 <= (b[0] + b[3]) / 2.0 <= -1400 and -2160 <= (b[2] + b[5]) / 2.0 <= -1710 and c["archetype"] in TRUNK_ARCHS

    b_sg = _bridge_waypoints(
        "州府路", "State Gov Rd.",
        [(-1463, 67, -2089), (-1438, 66, -1906), (-1438, 58, -1781)],
        pred=_is_stategov,
        max_step_cost=900.0,
        basis_note="稀疏路牌干线贯通（由鲤湖湾州政 (-1463,67,-2089) 经州政府 (-1438,66,-1906) 沿湖底通道贯通至平安屯）",
    )

    # 8) 鲤大东路 (Lida Donglu: full east-west arterial from 鲤鱼大学 X=-639 across 鲤湖湾环线快速 interchange
    #    and Y=79 viaduct to X=181 fork, BOTH upper ramp to (291,107,-1686) AND Y=79 tunnel to (474,80,-1660)!)
    def _is_lida_east_main(c: Dict[str, Any]) -> bool:
        b = c["bbox"]
        cx = (b[0] + b[3]) / 2.0
        cz = (b[2] + b[5]) / 2.0
        span_x = b[3] - b[0]
        span_z = b[5] - b[2]
        # Exclude north-south 鲤湖湾环线快速 deck/ramps and north hillside 桃邨路 (Z<=-1662, X>295)
        if span_z > span_x * 1.15:
            return False
        if cx > 295 and cz <= -1662:
            return False
        return (
            -650 <= cx <= 478
            and -1700 <= cz <= -1642
            and c["archetype"] in TRUNK_ARCHS
        )

    b_ld = _bridge_waypoints(
        "鲤大东路", "Lida Donglu",
        [(-400, 72, -1690), (-205, 79, -1688), (110, 79, -1654), (230, 79, -1651), (340, 79, -1652), (440, 80, -1655)],
        pred=_is_lida_east_main,
        overwrite_names={"鲤湖湾环线快速", "桃深潭道", "桃邨路"},
        max_step_cost=1400.0,
        basis_note="实景路牌贯通（由鲤鱼大学东侧经鲤湖湾环线快速立交、高架与穿山隧道衔接 (177,87,-1654)、(291,107,-1686) 与 (470,85,-1659) 鲤大东路 Lida Donglu 实牌）",
    )
    # Restore north hillside 桃邨路 segments (X=295..470, Z<=-1662) if direct sign pulled them to 鲤大东路
    for c in corridors:
        b = c["bbox"]
        cx, cz = (b[0] + b[3]) / 2.0, (b[2] + b[5]) / 2.0
        if 300 <= cx <= 468 and -1675 <= cz <= -1662 and c["name_zh"] == "鲤大东路" and c["y_max"] >= 80:
            c["name_zh"] = "桃邨路"
            c["name_en"] = "Tautsuen Rd"
            c["display_name"] = "桃邨路 (Tautsuen Rd)"
            c["naming_basis"] = "实景路牌 (379,93,-1665) 桃邨路 Tautsuen Rd（北侧山坡道，与下穿隧道鲤大东路分幅）"

    # 9) 桃源第一城大隧道 (Grand Tunnel for Doyue Sai to City One: 桃北大道 X=779 -> 第一城西 X=1251)
    def _is_doyuesai_c1_tunnel(c: Dict[str, Any]) -> bool:
        b = c["bbox"]
        cx = (b[0] + b[3]) / 2.0
        cz = (b[2] + b[5]) / 2.0
        return (
            770 <= cx <= 1258
            and -1655 <= cz <= -1605
            and c["archetype"] == "road_tunnel_underpass"
        )

    b_dc1 = _bridge_waypoints(
        "桃源第一城大隧道", "Grand Tunnel for Doyue Sai to City One",
        [(830, 52, -1622), (930, 35, -1615), (1020, 29, -1618), (1160, 5, -1644), (1245, -15, -1645)],
        pred=_is_doyuesai_c1_tunnel,
        overwrite_names={"桃北大道", "钟楼大道"},
        max_step_cost=1200.0,
        basis_note="实景龙门架牌贯通（(1252,-10,-1642) 桃源第一城大隧道 Grand Tunnel for Doyue Sai to City One 连接桃北大道与第一城西）",
    )

    # Pass 4b-2: Generic same-name sparse-sign bridging across any remaining multi-sign trunks (server-wide!)
    seeds_by_name: Dict[Tuple[str, str], List[str]] = defaultdict(list)
    for cid in trunk_ids:
        c = corr_by_id[cid]
        if c["name_status"] == "EXISTING" and c["name_origin"] == "DIRECT_SIGN" and c["name_zh"]:
            seeds_by_name[(c["name_zh"], c["name_en"])].append(cid)

    b_gen = 0
    for (nz, ne), s_cids in seeds_by_name.items():
        if len(s_cids) < 2:
            continue
        evs = ev_by_zh.get(nz, [])
        for i in range(len(s_cids)):
            ca = corr_by_id[s_cids[i]]
            ba = ca["bbox"]
            xa, za = (ba[0] + ba[3]) / 2.0, (ba[2] + ba[5]) / 2.0
            for k in range(i + 1, len(s_cids)):
                cb = corr_by_id[s_cids[k]]
                bb = cb["bbox"]
                xb, zb = (bb[0] + bb[3]) / 2.0, (bb[2] + bb[5]) / 2.0
                sdist = math.hypot(xa - xb, za - zb)
                if sdist < 60.0 or sdist > 1400.0:
                    continue
                path = _dijkstra_path(
                    s_cids[i], s_cids[k],
                    allowed_pred=lambda c, ym=0.5*(ca["y_mean"]+cb["y_mean"]): (
                        c["name_status"] == "UNNAMED"
                        and c["archetype"] in TRUNK_ARCHS
                        and abs(c["y_mean"] - ym) <= 8.5
                    ),
                    max_cost=sdist * 1.45 + 220.0,
                )
                if path and len(path) <= 8:
                    for cid in path[1:-1]:
                        if corr_by_id[cid]["name_status"] == "UNNAMED":
                            _apply_trunk_bridge(
                                cid, nz, ne,
                                f"稀疏路牌干线贯通（连接同路名实牌段 {s_cids[i]} 与 {s_cids[k]}）",
                                evs,
                            )
                            b_gen += 1

    print(
        f"    Sparse-sign trunk bridging: 环线快速={b_ring}, 城南大道={b_cn}, 鲤湖快速路={b_lh}, "
        f"湖东路={b_hd}, 城湾大道={b_ub}, 学泽路={b_xz}, 州府路={b_sg}, 通用={b_gen}"
    )


# ---------------------------------------------------------------------------
# 5. Snap All Physical Station Exits to Nearest Walkable/Drivable Road Node
# ---------------------------------------------------------------------------
def snap_station_exits(
    corridors: List[Dict[str, Any]],
    segments: List[Dict[str, Any]],
    seg_to_corr: Dict[str, str],
    transit_data: Dict[str, Any],
    junctions: Optional[List[Dict[str, Any]]] = None,
) -> List[Dict[str, Any]]:
    verts_3d: List[List[float]] = []
    verts_raw: List[Tuple[int, int, int, str, str]] = []
    Y_W = 1.5

    junc_corrs_s: Dict[str, Set[str]] = defaultdict(set)
    for j in (junctions or []):
        for sid in j.get("connected_segments", []):
            cid = seg_to_corr.get(sid)
            if cid:
                junc_corrs_s[j["id"]].add(cid)
    comp_edges_s, _ = _compute_corridor_components(corridors, junc_corrs_s)

    for seg in segments:
        if seg.get("passability") == "watercraft_or_iceboat":
            continue
        sid = seg["id"]
        ps = seg["passability"]
        for p in seg["polyline"]:
            verts_3d.append([p[0], p[1] * Y_W, p[2]])
            verts_raw.append((int(p[0]), int(p[1]), int(p[2]), sid, ps))

    v_arr = np.array(verts_3d, dtype=np.float64)
    tree_3d = cKDTree(v_arr)
    tree_2d = cKDTree(v_arr[:, [0, 2]])

    corr_by_id = {c["road_id"]: c for c in corridors}
    snapped_exits: List[Dict[str, Any]] = []

    for st in transit_data.get("stations", []):
        st_id = st["station_id"]
        st_zh = st.get("name_zh") or st.get("name", "")
        st_en = st.get("name_en") or ""
        modes = st.get("active_transport_modes") or st.get("transport_modes") or []
        fare = (st.get("fare_control") or {}).get("mode", "unknown") if isinstance(st.get("fare_control"), dict) else str(st.get("fare_control", "unknown"))

        for ex in st.get("exits", []):
            if ex.get("exit_kind") == "notice_or_platform_guide":
                continue
            if ex.get("x") is None or ex.get("z") is None:
                continue
            ex_x = int(ex["x"])
            ex_y = int(ex.get("y", (st.get("centroid") or {}).get("est_surface_y", 64)))
            ex_z = int(ex["z"])

            # Layer 2 (#239): reject snaps with |snap_dy| > 6 or d2 > 45 onto elevated_viaduct / isolated (comp<=15) segments;
            # prefer connected SURFACE corridors!
            k_q = min(24, len(verts_raw))
            _, idxs3 = tree_3d.query([ex_x, ex_y * Y_W, ex_z], k=k_q)
            if np.ndim(idxs3) == 0:
                idxs3 = [int(idxs3)]
            best_pick = None
            best_score = 1e18
            for ii in idxs3:
                cx_v, cy_v, cz_v, sid_v, ps_v = verts_raw[int(ii)]
                cid_v = seg_to_corr[sid_v]
                cobj_v = corr_by_id[cid_v]
                d2_v = math.hypot(cx_v - ex_x, cz_v - ex_z)
                dy_v = cy_v - ex_y
                is_iso_or_elev = (comp_edges_s.get(cid_v, 1) <= 15) or (cobj_v.get("geometry_type") == "elevated_viaduct")
                if is_iso_or_elev and (abs(dy_v) > 6 or d2_v > 45.0):
                    continue
                is_surf_conn = (comp_edges_s.get(cid_v, 1) > 15) and (cobj_v.get("geometry_type") not in ("elevated_viaduct", "road_tunnel", "underpass"))
                sc_v = d2_v + abs(dy_v) * 1.6 + (0.0 if is_surf_conn else (18.0 if not is_iso_or_elev else 55.0))
                if sc_v < best_score:
                    best_score = sc_v
                    best_pick = (cx_v, cy_v, cz_v, sid_v, ps_v, d2_v, dy_v)

            if best_pick is None:
                _, idx2 = tree_2d.query([ex_x, ex_z], k=min(16, len(verts_raw)))
                if np.ndim(idx2) == 0:
                    idx2 = [int(idx2)]
                for ii in idx2:
                    cx_v, cy_v, cz_v, sid_v, ps_v = verts_raw[int(ii)]
                    cid_v = seg_to_corr[sid_v]
                    d2_v = math.hypot(cx_v - ex_x, cz_v - ex_z)
                    dy_v = cy_v - ex_y
                    sc_v = d2_v + abs(dy_v) * 0.8 + (0.0 if comp_edges_s.get(cid_v, 1) > 15 else 60.0)
                    if sc_v < best_score:
                        best_score = sc_v
                        best_pick = (cx_v, cy_v, cz_v, sid_v, ps_v, d2_v, dy_v)

            rx, ry, rz, sid, ps, d2, dy = best_pick
            d3 = math.sqrt(d2 * d2 + dy * dy)
            cid = seg_to_corr[sid]
            cobj = corr_by_id[cid]
            is_iso_or_elev_final = (comp_edges_s.get(cid, 1) <= 15) or (cobj.get("geometry_type") == "elevated_viaduct")
            rec = {
                "station_id": st_id,
                "station_name_zh": st_zh,
                "station_name_en": st_en,
                "station_modes": modes,
                "fare_control": fare,
                "exit_code": ex.get("code", "MAIN"),
                "exit_kind": ex.get("exit_kind", "street_exit"),
                "destination_zh": ex.get("destination_zh", ""),
                "destination_en": ex.get("destination_en", ""),
                "exit_xyz": [ex_x, ex_y, ex_z],
                "snapped_node_xyz": [rx, ry, rz],
                "snapped_segment_id": sid,
                "snapped_road_id": cid,
                "snap_dist_2d_m": round(d2, 1),
                "snap_dy": int(dy),
                "snap_dist_3d_m": round(d3, 1),
                "snapped_passability": ps,
                "snapped_road_status": "",
                "snapped_road_name_zh": "",
                "snapped_road_name_en": "",
            }
            snapped_exits.append(rec)
            # Only bind exit naming evidence if snap passes Layer 2 hygiene (never pollute isolated roofs/viaducts!)
            if not (is_iso_or_elev_final and (abs(dy) > 6 or d2 > 45.0)):
                cobj["connected_exits"].append({
                    "station_name_zh": st_zh,
                    "station_name_en": st_en,
                    "exit_code": rec["exit_code"],
                    "exit_xyz": rec["exit_xyz"],
                    "snap_dist_2d_m": rec["snap_dist_2d_m"],
                    "snap_dy": rec["snap_dy"],
                })

    return snapped_exits


# ---------------------------------------------------------------------------
# 6. Natural, Understated, Locally Grounded Road Naming ("不要刻意")
# ---------------------------------------------------------------------------
# Official English romanization dictionary for FrankRail places (NEVER alter!)
OFFICIAL_PLACE_EN: Dict[str, str] = {
    "鲤城": "Li City", "鲤城机场": "Li City Airport", "铁堂": "Frank Rail Pavilions",
    "斗星": "Tosin Park", "斗星公园": "Tosin Park", "别墅区": "Villahood",
    "广场前地": "Front Square", "特洛伊": "Troy Arena", "沙城": "Desert Town",
    "冲扇": "Chung Sin", "鼓浪屿": "Kulangsu", "航天湾": "Ongteewai",
    "航天湾北": "Ongteewai North", "南方廷": "Axon Suite", "好爆污": "Harbourwood",
    "海鷟": "Hydro", "心湖": "Sinwoo", "岩山原": "Yeasai Plain",
    "飞行游场": "Fee'in Ground", "光福": "Gonfuk", "梅友机场": "Meiyou Airport", "梅友": "Meiyou",
    "大祭": "Grand Shrine", "鲤城空港": "Li City Airport", "城墟": "Ruins", "军站": "Garrison",
    "体育馆": "Stadium", "艇仔": "Tingzai", "独狩海滩": "Duksoo Beach", "獨狩海灘": "Duksoo Beach",
    "联邦废墟": "Commonwealth", "洋兴": "Yonsin", "远人村": "Yuenin Village", "右岸上": "Upper Right Bank",
    "北极大平层": "North Pole Loft", "北回归": "Tropic North", "贮山殿": "Zhushan Hall", "海狱": "Sea Prison",
    "龙盘湖": "Loongpan Lake", "隆福雪场": "Lonfook Ski", "八百里": "Botbarlee", "五蔗礁": "Cane Islet",
    "灰地东园": "Ashfield East Park", "春域体育场": "Springfield Stadium", "鹰点": "Eagle Point",
    "北馨": "Botsin", "岩形礁": "Lavaland", "红河谷": "Red River Valley",
    "第三城": "City Three", "第二城": "City Two", "第一城": "City One",
    "世界塔": "World Temple", "平安屯": "Bin'oeden", "鲤湖湾": "Leewoowae",
    "州政府": "State Gov", "永兴": "Yongshin", "永兴屯": "Yongshincun",
    "水库瀑": "Szikaupoo", "天穹": "Sky-Oculus", "晶簇": "Geode",
    "百米天坑": "Chasm", "冰原": "Icefield", "大角屿": "Doh Gok",
    "富源山": "Fuyuanshan", "鲤大": "Liyv Univ", "豫园": "Yuyuan",
    "西鲤": "West Liyv", "十六机场": "Iven Airport", "钻石湾": "Zursat Wae",
    "钻石山": "Zursat Sai", "树园": "Treetrunk", "都会中心": "Politan Center",
    "平底滩": "Bingdeetai", "通南": "Tonlaan", "南中心": "South Center",
    "海宫": "Ocean Palace", "黑森林": "Heht Senlin", "联邦废墟": "Commonwealth",
    "桃源山": "Doyue Sai", "古洞": "Kwu Tung", "铜钿水": "Doondee Water",
    "铜钿城": "Doondee", "铜钿灰地": "Doondee Ashfield", "灰地": "Ashfield",
    "道生": "Dawson", "册那河": "Cena River", "碧坪机场": "Greenfield Airport",
    "碧坪": "Greenfield", "长段公园": "Long Term Park", "春域": "Springfield",
    "林屯": "Clinton", "瑞昌": "Richmond", "初两公园": "Tsoliang Park",
    "南澳长滩": "Laan'ao Beach", "骏园": "Junyuan", "联合中心": "Union Center",
    "北海": "Beihai", "自贸港": "Free Trade Port", "龙门寨": "LongMen Village",
    "三岛山": "Sandaoshan", "苹芜": "Pingwu", "四方水": "Sifangshui",
    "绿茵公园": "Greenfield Park", "张家庄": "Zhangjiazhuang", "南山": "Nanshan",
    "东山": "Dongshan", "畅春园": "Changchun Garden", "圆蛤镇": "Quahog",
    "恒通": "Hengtong", "太阳堡": "Sun Fort", "山麓": "Foothill",
    "润州": "Runzhou", "南瓜湖": "Pumpkin Lake", "星落洲": "Sinlot Isle",
    "惠谷": "Weisai Valley", "北角": "North Point", "花墩": "Huadun",
    "圣怡文堡": "St. Iven Fort", "粉墅": "Pink Villa", "东城": "East City",
    "北境": "North Border", "若水": "Ruoshui", "迪克岛": "Dike Island",
    "冒险村": "Adventure Village", "市政": "Civic Center", "艺术馆": "Art Museum",
    "白石": "Whitestone", "新高地": "High Tech Park", "泥味泾": "Riverwoods",
    "南方工业": "South Industrial", "大北部公园": "North Park",
    "科学": "Science", "科学大道中": "Science Central", "乡关": "Xiangguan",
    "沉海": "Chenhai", "取静": "Qujing", "长兴屯": "Changxingtun", "长兴": "Changshin",
    "铜钿东": "Doondee East", "灰地西": "Ashfield West", "别墅西": "Villahood West",
    "别墅东": "Villahood East", "册那河东": "Cena River East", "空港": "Airport",
    "航站": "Terminal", "东环": "East Horizon", "北湾": "North Bay", "滨海": "Coastal",
    "城东": "East City", "真圆社": "Zhenyuanshe", "旷野": "Kuangye", "滴星": "Dixing",
    "水坑岔": "Shuikengcha", "瓶鸽溶洞": "Pingge Cave", "小河湾": "Xiaohewan",
    "绿洞": "Green Cave", "潮湾": "Chaowan", "恐龙汀": "Konglongting",
    "向林观": "Xianglinguan", "水窟": "Watercave", "公花园": "Public Garden",
    "协和广场": "Concord Plaza", "猫探湖": "Maotan Lake", "东南工业": "SE Industrial",
    "绕丁乡": "Raoding", "靖海": "Jinghai", "大王基": "Dawangji", "河谷": "River Valley",
    "岛码头": "Island Pier", "北冻天堑": "Beidong Chasm", "油坊": "Youfang",
    "船岸": "Boatshore", "暗城": "Dark City", "城中村": "Urban Village",
    "麦麦广场": "Maimai Plaza", "果牧交易所": "Guomu Exchange", "十二": "Shier",
    "南苑": "Nanyuan", "西树": "West Tree", "中城立交": "Midtown Interchange",
    "福堡": "Fubao", "升井广场": "Shengjing Plaza", "资深": "Zishen", "祈灵": "Qilin",
    "城厢": "Chengxiang", "北客": "North Passenger", "曼塔洛商厦": "Mantalo Mall",
    "长段": "Long Term", "长滩": "Long Beach", "长滩埠口": "Long Beach Port",
    "大北部": "North Park", "桃林谷": "Peach Grove", "东沼": "Dongzhao", "西沼": "Xizhao",
    "海岸村": "Haiancun", "平野": "Pingye", "九山岗": "Jiushangang", "保税区": "Free Trade Zone",
    "航头": "Hangtou", "徐家汇": "Zikawei", "光谷": "Light Valley", "市民之家": "Civic Center",
    "橄榄球场": "Rugby Field", "天街": "Tianjie", "聂庄": "Niezhuang", "天涯": "Tianya",
    "沙毁": "Shahui", "漠海": "Mohai", "木目鱼湾": "Mumuyu Bay", "恶魔岛": "Deviland",
    "白洋湾": "Baiyang Bay", "双松商场": "Twin Pines Mall", "布朗普顿": "Brompton",
    "奇巧嫩街": "Qiqiaonen", "樘顾国立博物馆": "Tanggu Museum", "小火煲饭": "Xiaohuo",
    "十六空港": "Iven Airport", "十六机场南": "Iven South", "十六机场西": "Iven West",
    "井村": "Jingcun", "四爆田": "Sibaotian", "钻居": "Zuanju", "市府西": "Civic West",
    "湾南": "Waenoe", "鲤鱼岸": "Liyv Coast", "平安岛": "Bin'oe Island", "平安岛西": "Bin'oe West",
    "平安岛东": "Bin'oe East", "合欢村": "Hehuan Village", "合迎村": "Heying Village",
    "火山口": "Crater", "椅子圈": "Yiziquan", "热带草原": "Savanna", "河口": "Estuary",
    "展望": "Zhanwang", "穿林": "Chuanlin", "丽乡山": "Leeshiangsai", "丽乡山阴": "North Leeshiangsai",
    "蘑菇山": "Mushroom Hill", "淞泽": "Songze", "洞天": "Dongtian", "三望庭": "Sanwangting",
    "泥马头": "Nimatau", "池灵": "Chiling", "雅齐莱格湖": "Yazileger", "下暗海": "Lower Darksea",
    "上暗海": "Upper Darksea", "惠山阴": "North Weishan", "刘子坝": "Leozbar", "垦望": "Kenmone",
    "怡文窟": "Iven Cave", "煤兴": "Meixing", "来财洞": "Laicai Cave", "树园码头": "Treetrunk Pier",
    "大三角隧道": "Triangle Tunnel", "红霞": "Hongxia", "桃花坞": "Peach Haven", "桃深潭": "Dosendae",
    "巨墙": "Great Wall", "极原西": "Polar West", "反思谷": "Fansi Valley", "右岸": "Right Bank",
    "南城": "South City", "东滨": "East Shore", "圣堡": "St. Fort", "奥体中心": "Olympic Center",
    "群星花园": "Star Garden", "龙线": "Dragon Line", "漂椰街": "Piaoye", "史蒂夫广场": "Steve Plaza",
    "理桥购物中心": "Liqiao Mall", "城市眼": "City Eye", "牛人道": "Niuren",
    "搁浅": "Stranded", "电鱼池": "Dianyuchi", "三金屯": "Sanjintun", "第三城军": "C3 Garrison",
    "梅友交运": "Meiyou Transit", "驴龟": "Lvgui", "洋兴": "Yonsin",
    "新界体育场": "New Territory Stadium", "航站楼": "Terminal",
    "航站楼1": "Terminal 1", "航站楼2": "Terminal 2", "航站楼3": "Terminal 3",
    "角斗场东": "Troy Arena East", "鲤湖湾州政": "Leewoowae Admin",
    "城中": "Li City Central", "军营": "Garrison", "第三城东": "City Three East",
    "深坑360": "Senken 360", "科技馆": "Science Museum", "圣堡北": "North Holykingdom",
}

TRAD_TO_SIMP = str.maketrans({
    "鐵": "铁", "鄉": "乡", "關": "关", "暢": "畅", "園": "园", "獨": "独", "灘": "滩",
    "銅": "铜", "鈿": "钿", "廣": "广", "國": "国", "際": "际", "東": "东", "門": "门",
    "車": "车", "場": "场", "區": "区", "樓": "楼", "館": "馆", "廳": "厅", "點": "点",
    "廠": "厂", "灣": "湾", "島": "岛", "橋": "桥", "環": "环", "衛": "卫", "龍": "龙",
    "雲": "云", "飛": "飞", "陽": "阳", "興": "兴", "開": "开", "華": "华", "萬": "万",
    "濱": "滨", "體": "体", "奧": "奥", "術": "术", "線": "线", "號": "号", "臺": "台",
    "寶": "宝", "魚": "鱼", "鳳": "凤", "學": "学", "嶺": "岭", "頭": "头", "長": "长",
    "馬": "马", "風": "风", "麗": "丽", "樂": "乐", "豐": "丰", "匯": "汇", "愛": "爱",
    "實": "实", "舊": "旧", "邊": "边", "進": "进", "運": "运", "連": "连", "雙": "双",
    "電": "电", "機": "机", "醫": "医", "會": "会", "業": "业", "產": "产", "經": "经",
    "濟": "济", "貿": "贸", "陰": "阴", "峽": "峡", "嶼": "屿", "鎮": "镇", "莊": "庄",
    "歡": "欢", "營": "营", "樂": "乐", "觀": "观", "藍": "蓝", "綠": "绿", "紅": "红",
    "黃": "黄", "銀": "银", "錦": "锦", "瀾": "澜", "築": "筑", "義": "义", "禮": "礼",
})

# Hand-curated understated civic names for major unnamed arterials/corridors
# Matched by (cluster_id or None, bbox proximity / centroid box, archetype filter, orient filter)
CURATED_ARTERIALS: List[Dict[str, Any]] = [
    # Li City Airport & Beihai (C02 / C16)
    {"box": [-6000, -8700, -2300, -8450], "min_len": 800, "zh": "鲤城机场北快线", "en": "Li City Airport North Express", "basis": "贯穿鲤城国际机场北侧与北海片区的东西向干线快速路"},
    {"box": [-6200, -8950, -3400, -8850], "min_len": 800, "zh": "鲤城机场北滨大道", "en": "Li City Airport North Shore Ave", "basis": "沿鲤城机场2号航站楼北岸延伸的东西向滨水大道"},
    {"box": [-6050, -7300, -2100, -7000], "min_len": 800, "zh": "北海滨海路", "en": "Beihai Coastal Rd", "basis": "连接鲤城机场1号航站楼、北海站 A1/B1/C1 与若水片区的东西向海滨通道"},
    {"box": [-5400, -8120, -4820, -7700], "min_len": 300, "zh": "鲤城机场航站楼高架", "en": "Li City Airport Terminal Viaduct", "basis": "服务鲤城机场2号航站楼与机场铁路站的高架出发/到达通道"},
    {"box": [-4220, -8150, -4080, -7620], "min_len": 300, "zh": "鲤城机场东联络道", "en": "Li City Airport East Connector Ave", "basis": "连接鲤城机场2号卫星厅的南北向机场联络大道"},
    # Li City Core (C01)
    {"box": [-4260, -6320, -3700, -6260], "min_len": 250, "zh": "苹芜大道", "en": "Pingwu Ave", "basis": "贯穿苹芜站 A1/C1 的东西向主干大道"},
    {"box": [-3400, -5920, -2750, -5850], "min_len": 160, "zh": "三岛山大道", "en": "Sandaoshan Ave", "basis": "连接三岛山站 A1/B1/C1 与旷野站的东西向主干道"},
    {"box": [-3580, -3760, -3100, -3700], "min_len": 250, "zh": "绿茵北大道", "en": "Greenfield Park North Ave", "basis": "沿绿茵公园北侧延伸的东西向城市干道"},
    {"box": [-3420, -4160, -3270, -3850], "min_len": 180, "zh": "畅春园东路", "en": "Changchun Garden East Rd", "basis": "连接畅春园与铁堂站 D1 的南北向主干路"},
    {"box": [-2840, -3980, -2750, -3630], "min_len": 180, "zh": "四方水大道", "en": "Sifangshui Ave", "basis": "贯穿四方水站 A1/B1 的南北向城市大道"},
    {"box": [-2710, -4220, -2380, -4150], "min_len": 180, "zh": "南山北路", "en": "Nanshan North Rd", "basis": "连接南山站 C1 的东西向干道"},
    # Yongshincun & Leewoowae Undercity (genuinely standalone local streets ONLY — ZERO fake highway trunk names!)
    {"box": [-3050, -1080, -2910, -960], "min_len": 80, "zh": "永兴北原街", "en": "Yongshincun North Market St", "basis": "贯穿永兴屯北原市集与永兴屯站 A1/B1 的独立地方主街"},
    {"box": [-2580, -960, -2500, -890], "min_len": 60, "zh": "天穹环路", "en": "Sky-Oculus Ring Rd", "basis": "环绕鲤湖地心城天穹广场及天穹站 A1/B1/C1 的独立环形街路"},
    # Iven Airport & Doowei (C05-C06)
    {"box": [-1150, -140, -1010, -10], "min_len": 120, "zh": "十六机场西步道", "en": "West Iven Airport Walk", "basis": "连接十六机场 T3 与十六机场西站 A0 的发光步行道"},
    {"box": [-870, -175, -775, -120], "min_len": 80, "zh": "空港北桥", "en": "Airport North Bridge", "basis": "连接十六机场空港 E4 与十六机场铁路站的跨线公路桥"},
    {"box": [575, -375, 655, -250], "min_len": 120, "zh": "南瓜湖环路", "en": "Pumpkin Lake Ring Rd", "basis": "环绕南瓜湖站 B 口片区的滨湖街路"},
    # Doowei / Shuyuan Politan local streets, bridges & promenades (X in [-340,500], Z in [-550,290])
    {"box": [-140, 120, -80, 136], "min_len": 30, "zh": "钻山粉步桥", "en": "Zursat Sai Pink Walk Bridge", "basis": "树园南—平底滩方向跨越河道的珠光蛙明灯粉色步道桥"},
    {"box": [-92, -200, -42, -182], "min_len": 30, "zh": "树园西步桥", "en": "West Treetrunk Footbridge", "basis": "树园都会西侧跨越水面的珠光蛙明灯步行桥"},
    {"box": [-28, -106, 15, -84], "min_len": 30, "zh": "后厄北桥", "en": "Backdoom North Bridge", "basis": "连接后厄岸与树园都会南侧的磨制安山岩跨河桥"},
    {"box": [-28, -120, -14, -75], "min_len": 30, "zh": "财邸西巷", "en": "Caidi West Ln", "basis": "沿财邸西侧南北延伸的石砌街巷"},
    {"box": [318, -474, 364, -434], "min_len": 35, "zh": "水浸东桥", "en": "Suicen East Bridge", "basis": "水浸街东侧跨越河道的宽幅广场桥"},
    {"box": [365, -476, 400, -436], "min_len": 30, "zh": "祠村南桥", "en": "Tsitsen South Bridge", "basis": "祠村南弄沿线的石砌广场跨河桥"},
    {"box": [198, -552, 248, -540], "min_len": 30, "zh": "松铁西步", "en": "Songtit West Walk", "basis": "松铁步西延段黄蛙明灯发光步道"},
    {"box": [300, -294, 336, -252], "min_len": 30, "zh": "水浸谷广场路", "en": "Suicen Valley Plaza Rd", "basis": "惠通大道与中间道交汇处的水浸谷蛙明灯广场通道"},
    {"box": [400, -80, 468, -64], "min_len": 45, "zh": "镜湖南坡道", "en": "Mirror Tarn South Hill Rd", "basis": "通南半岛镜湖水榭南侧的安山岩坡道"},
    {"box": [472, -32, 488, 8], "min_len": 25, "zh": "通南湾桥", "en": "Tonlaan Bay Bridge", "basis": "连接通南门户广场与北湾的跨湾引桥通道"},
    {"box": [324, 114, 368, 126], "min_len": 25, "zh": "平底南步道", "en": "Bingdeetai South Walk", "basis": "平底滩南侧的黄蛙明灯慢行步道"},
    {"box": [-330, 16, -298, 42], "min_len": 25, "zh": "钻湾石阶径", "en": "Zursat Bay Steps", "basis": "钻石湾东侧衔接井行路的砂岩石阶步道"},
    {"box": [460, 10, 488, 36], "min_len": 28, "zh": "通南云馆巷", "en": "Tonlaan Cloud Wing Ln", "basis": "通南门户广场与湾岸云馆间的步行廊道"},
    # Kulangsu, Desert Town, Chung Sin & C3 Corridor (C09-C12)
    {"box": [-2560, -5180, -2060, -4970], "min_len": 180, "zh": "东山跨海高架", "en": "Dongshan Bay Viaduct", "basis": "连接鲤城东北、东山站与鲤城大桥的跨海高架引桥"},
    {"box": [-2700, -4430, -2480, -4040], "min_len": 250, "zh": "南山盘山公路", "en": "Nanshan Mountain Rd", "basis": "连接南山站与天涯站的山地坡道公路"},
    {"box": [-1525, -4950, -1450, -4860], "min_len": 70, "zh": "沙城绿洲街", "en": "Desert Town Oasis St", "basis": "贯穿沙城聚落并串联沙城站 A1/B1/C1 的砂岩主街"},
    {"box": [-655, -4700, -600, -4620], "min_len": 40, "zh": "鼓浪屿南岸桥", "en": "Kulangsu South Bridge", "basis": "连接鼓浪屿站 A2 南岸沙滩与 B3 的跨水桥"},
    {"box": [2020, -5260, 2195, -5205], "min_len": 90, "zh": "梅友机场联络道", "en": "Meiyou Airport Connector Rd", "basis": "衔接梅友机场与梅友机场交运站的机场坡道联络路"},
    {"box": [2350, -5145, 2465, -5060], "min_len": 80, "zh": "光福前街", "en": "Gonfuk Front St", "basis": "服务第三城光福站 C1 的历史砖石街路"},
    {"box": [4115, -4030, 4185, -3875], "min_len": 100, "zh": "飞行游场东通道", "en": "Fee'in Ground East Tunnel", "basis": "沿飞行游场航空宫殿东侧南北贯通的地下通道"},
    {"box": [4100, -7760, 4530, -6860], "min_len": 500, "zh": "铜钿水南线公路", "en": "Doondee Water South Rd", "basis": "连接东线走廊与铜钿水南侧水厂片区的南北干路"},
    # Doondee City (C13-C14)
    {"box": [4930, -8240, 5630, -8120], "min_len": 350, "zh": "铜钿城站前大道", "en": "Doondee Station Ave", "basis": "贯穿火车铜钿城站 E4 南侧的宽幅东西主干大道"},
    {"box": [5400, -8550, 5750, -8480], "min_len": 200, "zh": "铜钿中路", "en": "Doondee Central Ave", "basis": "连接铜钿城地铁站 R1/R2/R4 的东西向主干道"},
    {"box": [3930, -9730, 4390, -9670], "min_len": 250, "zh": "灰地西大道", "en": "Ashfield West Ave", "basis": "服务灰地西站的东西向城市干道"},
    {"box": [7280, -9890, 7740, -9720], "min_len": 250, "zh": "灰地滨水大道", "en": "Ashfield Waterfront Ave", "basis": "连接灰地水前站 C1/D1 的东西向滨水主干道"},
    {"box": [6280, -9580, 6630, -9520], "min_len": 200, "zh": "林屯中大道", "en": "Clinton Central Ave", "basis": "服务林屯站 C1/D1 的东西向城市干道"},
    {"box": [7130, -9390, 7200, -9060], "min_len": 180, "zh": "市政中隧道", "en": "Civic Central Tunnel", "basis": "下穿铜钿城中心市政区的南北向地下公路隧道"},
    {"box": [9260, -8130, 9340, -7630], "min_len": 250, "zh": "瑞昌大道", "en": "Richmond Ave", "basis": "贯穿瑞昌站 B1/D1 的南北向主干大道"},
    {"box": [8680, -7700, 9020, -7630], "min_len": 200, "zh": "初两公园大道", "en": "Tsoliang Park Ave", "basis": "沿初两公园站 C1 北侧延伸的东西向宽幅大道"},
    {"box": [11180, -8300, 11410, -7790], "min_len": 250, "zh": "册那河畔大道", "en": "Cena Riverbank Ave", "basis": "沿册那河畔站南北向延伸的滨河主干大道"},
    {"box": [11440, -8450, 11760, -8110], "min_len": 250, "zh": "册那河东大道", "en": "Cena River East Ave", "basis": "贯穿册那河东站片区的西北—东南主干道"},
    {"box": [11070, -7550, 11180, -7230], "min_len": 200, "zh": "南澳长滩大道", "en": "Laan'ao Beach Ave", "basis": "连接南澳长滩站的南北向海滨干道"},
    {"box": [11250, -8860, 11340, -8520], "min_len": 200, "zh": "骏园东大道", "en": "Junyuan East Ave", "basis": "服务骏园东站的南北向城市干道"},
    {"box": [10480, -10790, 10620, -10600], "min_len": 150, "zh": "碧坪机场北隧道", "en": "Greenfield Airport North Tunnel", "basis": "连接碧坪国际机场 E2 口的地下航站楼进场隧道"},
    # South Commonwealth / Blackforest (C15)
    {"box": [-600, 3400, -210, 3810], "min_len": 180, "zh": "联邦废墟主街", "en": "Commonwealth Main St", "basis": "贯穿联邦废墟历史街区的石砌主干街道"},
]


def _clean_station_root(st_zh: str, st_en: str) -> Tuple[str, str]:
    """Extract a clean, simplified, understated local place root from a station name."""
    z = (st_zh or "").strip().translate(TRAD_TO_SIMP)
    if z.startswith("鲤城机场"):
        return "空港", "Airport"
    if z.startswith("碧坪国际机场") or z.startswith("碧坪机场"):
        return "碧坪", "Greenfield"
    if z.startswith("十六机场"):
        return "十六空港", "Iven Airport"
    if z.startswith("东西高架"):
        return "东环", "East Horizon"
    if z.startswith("道生大桥"):
        return "道生", "Dawson"
    if z.startswith("长段公园"):
        return "长段", "Long Term"
    if z.startswith("大北部公园"):
        return "大北部", "North Park"
    if z.startswith("科学大道"):
        return "科学", "Science"
    if z in ("城中车站", "城中站"):
        return "城中", "Li City Central"
    if z == "第三城军":
        return "第三城东", "City Three East"
    if z.startswith("火车"):
        z = z[2:].strip()
    if z in ("鲤城大桥", "心驰桥", "水带桥", "教头桥", "陈头桥", "断望桥", "行胜桥", "金桥"):
        return "", ""
    z = re.sub(r"(火车站|高铁站|地铁站|轻铁中心|车站|交运|枢纽|站台|站|出入口|铁路|公交|航站楼\d*|卫星厅\d*|国际机场|机场)$", "", z)
    z = re.sub(r"·.*$", "", z).strip()
    if z == "军":
        return "军营", "Garrison"
    if z == "别墅区西":
        z = "别墅西"
    if z == "别墅区东":
        z = "别墅东"
    if not z or z in ("测试", "Test", "车厂", "编组站", "西北车厂", "西南车厂", "鲤城大", "国际", "南北") or len(z) > 5:
        return "", ""
    # Offensive stem blocklist (#239)
    if "尼格" in z or "nigga" in (st_en or "").lower():
        return "", ""
    if any(z.endswith(s) for s in ("大道中", "大道南", "大道北", "大道东", "大道西", "快速路", "大道", "大街", "公路", "高速", "高架", "大桥", "路", "街", "道", "桥", "巷", "弄", "步")):
        z = re.sub(r"(大道[中东西南北]|快速路|大道|大街|公路|高速|高架|大桥|路|街|道|桥|巷|弄|步)$", "", z).strip()
    if len(z) < 2 or z.endswith("大"):
        return "", ""

    en = OFFICIAL_PLACE_EN.get(z, "")
    if not en:
        e_raw = re.sub(r"[·•|¦].*$", "", (st_en or "")).strip()
        e_raw = re.sub(r"\([^)]*\)", "", e_raw)
        e_raw = re.sub(r"\b(Station|Stn\.?|Railway|Airport|Terminal\s*\d*|Depot|Hub|Parkway|Ave\.?|Avenue|Rd\.?|Road|St\.?|Street|Blvd\.?|Boulevard|Highway|Hwy\.?|Bridge|Walk|Path|Lane|Ln\.?|Intl\.?)\b", "", e_raw, flags=re.I)
        e_raw = re.sub(r"[\.,;]+", " ", e_raw)
        e_raw = re.sub(r"\s+", " ", e_raw).strip(" ·-/,")
        if "heart lake" in e_raw.lower():
            e_raw = re.sub(r"heart\s*lake", "Sinwoo", e_raw, flags=re.I)
        en = e_raw if (e_raw and len(e_raw) <= 22 and not any("\u4e00" <= ch <= "\u9fff" for ch in e_raw)) else z
    return z, en


COMPASS_CHARS = set("东西南北")


def _has_compass(s: str) -> bool:
    return any(ch in COMPASS_CHARS for ch in s)


def _is_natural_road_name(rz: str, mz: str, sz_v: str) -> bool:
    """Strictly reject doubled, contradictory, robotic, or unidiomatic Chinese road names."""
    cand = f"{rz}{mz}{sz_v}"
    if "侧" in cand:
        return False
    for bad in (
        "横大道", "环大道", "横快速", "环快速", "横高架", "环高架", "环联络", "横联络",
        "环步梯", "横步梯", "横隧道", "环隧道", "横大桥", "横桥", "环桥", "环大桥",
        "横坡道", "环坡道", "横步道", "环步道", "横木栈", "环木栈", "横下穿", "环下穿",
        "站前桥", "站前大桥", "站前隧道", "站前水底隧道", "站前高架", "站前步梯",
        "站前快速", "站前联络", "站前下穿", "站前木栈", "大高架", "大大道",
        "外快速", "内快速", "前快速", "后快速", "新快速", "正快速", "老快速",
        "外高架", "内高架", "老高架", "正高架", "里高架", "支高架", "正大道", "里大道",
        "里快速", "里隧道", "里大桥", "里桥", "老隧道", "正隧道", "新隧道",
        "前大道", "后大道", "中大道", "新大道", "外大道", "内大道", "老大道",
        "上大道", "下大道", "口大道", "园大道", "联大道", "支大道",
        "中快速", "支快速", "联快速", "上快速", "下快速", "口快速", "园快速", "滨快速",
        "前高架", "后高架", "新高架", "中高架", "下高架", "上高架", "园高架", "口高架", "联高架",
    ):
        if bad in cand:
            return False
    # NEVER add any compass modifier when root already contains ANY compass char (东西南北)
    if mz and _has_compass(rz) and _has_compass(mz):
        return False
    # Reject repeating chars or adjacent char collisions
    if mz:
        if mz in rz or rz[-1] == mz[0] or mz[-1] == sz_v[0]:
            return False
    else:
        if rz[-1] == sz_v[0]:
            return False
    if sz_v[0] in rz and sz_v in ("环路", "外环路", "高架", "大桥", "桥", "隧道", "通道", "快线", "广场路"):
        return False
    if len(cand) > 9:
        return False
    return True


def _suffix_for_road(c: Dict[str, Any]) -> Tuple[str, str]:
    geom = c["geometry_type"]
    arch = c["archetype"]
    w = c["width_mean_m"]
    L = c["length_m"]
    pal = c["surface_palette"]

    if geom == "bridge":
        return ("大桥", "Bridge") if (L >= 180 or w >= 12) else ("桥", "Bridge")
    if geom == "elevated_viaduct":
        return ("高架", "Viaduct")
    if geom == "underwater_glass_tunnel":
        return ("水底隧道", "Subaqueous Tunnel")
    if geom == "road_tunnel":
        return ("隧道", "Tunnel")
    if geom == "underpass":
        return ("下穿道", "Underpass")
    if geom == "ramp_sloped_hill":
        return ("联络道", "Connector Rd") if w >= 9 else ("坡道", "Hill Rd")
    if geom == "urban_boat_canal":
        return ("运河航道", "Canal")
    if arch == "froglight_promenade" or geom == "froglight_promenade":
        return ("步道", "Walk")
    if geom == "pedestrian_plaza":
        return ("广场路", "Plaza Rd")
    if geom == "stairway":
        return ("步梯径", "Steps")
    if geom == "pedestrian_footpath":
        return ("木栈道", "Boardwalk") if pal == "timber_boardwalk" else ("步道", "Path")
    if arch == "automobility_highway" or geom == "multi_lane_highway":
        return ("快速路", "Expressway") if (L >= 450 and w >= 14) else ("大道", "Ave")
    if geom == "narrow_alley":
        return ("巷", "Ln")
    if arch == "historic_masonry_street" or geom == "historic_street":
        return ("街", "St") if w <= 11 else ("大街", "Ave")
    if w >= 15 and L >= 220:
        return ("大道", "Ave")
    return ("路", "Rd")


def _compass_modifier(dx: float, dz: float, orient: str, has_exit: bool) -> List[Tuple[str, str]]:
    """Return ordered list of natural understated modifiers (ZERO '侧' suffixes!)."""
    mods: List[Tuple[str, str]] = [("", "")]
    if has_exit:
        mods.append(("站前", "Station "))
    if abs(dx) >= abs(dz):
        if dx > 25:
            mods.append(("东", "East "))
        elif dx < -25:
            mods.append(("西", "West "))
    else:
        if dz < -25:
            mods.append(("北", "North "))
        elif dz > 25:
            mods.append(("南", "South "))
    if orient == "CURVED_OR_RING":
        mods.append(("环", "Ring "))
    elif orient == "E-W":
        mods.append(("横", "Cross "))
    elif orient == "N-S":
        mods.append(("中", "Central "))
    for extra in [
        ("北", "North "), ("南", "South "), ("东", "East "), ("西", "West "),
        ("中", "Central "), ("前", "Front "), ("后", "Back "), ("新", "New "),
        ("外", "Outer "), ("内", "Inner "), ("下", "Lower "), ("上", "Upper "),
        ("滨", "Waterfront "), ("正", "Main "), ("老", "Old "), ("里", "Inner "),
        ("支", "Branch "), ("园", "Park "), ("口", "Gate "), ("联", "Link "),
    ]:
        if extra not in mods:
            mods.append(extra)
    return mods


def assign_natural_proposed_names(
    corridors: List[Dict[str, Any]],
    transit_data: Dict[str, Any],
    clusters: List[Dict[str, Any]],
    junctions: Optional[List[Dict[str, Any]]] = None,
    seg_to_corr: Optional[Dict[str, str]] = None,
) -> None:
    """
    Assign natural, understated, locally grounded names (`name_status: "PROPOSED"`)
    to all significant unnamed roads, and tag tiny unimportant stubs as `MINOR_UNLISTED`.
    """
    # Build station KD-tree for local geographic anchoring
    stn_pts: List[List[float]] = []
    stn_meta: List[Tuple[str, str, float, float]] = []
    for st in transit_data.get("stations", []):
        c = st.get("centroid") or {}
        if "x" not in c or "z" not in c:
            continue
        rz, re_ = _clean_station_root(st.get("name_zh") or "", st.get("name_en") or "")
        if not rz:
            continue
        stn_pts.append([float(c["x"]), float(c["z"])])
        stn_meta.append((rz, re_, float(c["x"]), float(c["z"])))
    stn_tree = cKDTree(np.array(stn_pts, dtype=np.float64))

    cl_fallback_root = {
        "C01_licity_core": ("鲤城", "Li City"),
        "C02_licity_airport_beihai_ftz": ("北海", "Beihai"),
        "C03_yongxincun_leewoowae_undercity": ("永兴", "Yongshin"),
        "C04_leewoowae_binoeden_fuyuanshan": ("鲤湖湾", "Leewoowae"),
        "C05_iven_airport_diamond_bay": ("十六空港", "Iven Airport"),
        "C06_doowei_shuyuan_tonlaan": ("都会", "Doowei"),
        "C07_doyuesai_city1": ("第一城", "City One"),
        "C08_city2_world_tower_greenland": ("第二城", "City Two"),
        "C09_kulangsu_desert_chungsin": ("鼓浪湾", "Kulangsu Bay"),
        "C10_third_city_broville": ("第三城", "City Three"),
        "C11_sinwoo_hydro_yeasai_feein": ("心湖东", "Sinwoo East"),
        "C12_c3_east_highway_lavaland": ("东湾", "East Bay"),
        "C13_doondee_west_union": ("铜钿西", "Doondee West"),
        "C14_doondee_east_dawson_gia": ("铜钿东", "Doondee East"),
        "C15_south_commonwealth_blackforest": ("黑森林", "Heht Senlin"),
        "C16_outer_islands": ("北湾", "North Bay"),
    }

    # Track already-used names per cluster (including EXISTING names) so we never collide
    used_by_cl: Dict[str, Set[str]] = defaultdict(set)
    for c in corridors:
        if c["name_status"] == "EXISTING" and c["name_zh"]:
            used_by_cl[c["cluster_id"]].add(c["name_zh"])

    # Step 6a: Apply curated arterial names first
    curated_used: Set[str] = set()
    for c in sorted(corridors, key=lambda x: (-x["length_m"], x["road_id"])):
        if c["name_status"] != "UNNAMED":
            continue
        bb = c["bbox"]
        cx, cz = (bb[0] + bb[3]) / 2.0, (bb[2] + bb[5]) / 2.0
        for rule in CURATED_ARTERIALS:
            if rule["zh"] in curated_used:
                continue
            bx0, bz0, bx1, bz1 = rule["box"]
            if bx0 <= cx <= bx1 and bz0 <= cz <= bz1 and c["length_m"] >= rule["min_len"]:
                c["name_status"] = "PROPOSED"
                c["name_origin"] = "PROPOSED_LOCAL"
                c["name_zh"] = rule["zh"]
                c["name_en"] = rule["en"]
                c["display_name"] = f"{rule['zh']} ({rule['en']})"
                c["naming_basis"] = rule["basis"]
                used_by_cl[c["cluster_id"]].add(rule["zh"])
                curated_used.add(rule["zh"])
                break

    # Precompute corridor connected-component sizes for Layer 2 Guard N1 (#239)
    junc_corrs_pre: Dict[str, Set[str]] = defaultdict(set)
    if junctions and seg_to_corr:
        for j in junctions:
            for sid in j.get("connected_segments", []):
                cid_j = seg_to_corr.get(sid)
                if cid_j:
                    junc_corrs_pre[j["id"]].add(cid_j)
    comp_edges_map, comp_len_map = _compute_corridor_components(corridors, junc_corrs_pre)

    # Step 6b: Determine which remaining UNNAMED non-tunnel corridors are significant & deserve natural names
    # Unsigned tunnels/underpasses are deferred to Step 6c so they inherit newly named PROPOSED parent roads first!
    by_cl_unnamed: Dict[str, List[Dict[str, Any]]] = defaultdict(list)
    deferred_tunnels: List[Dict[str, Any]] = []
    for c in corridors:
        if c["name_status"] == "UNNAMED":
            if _is_tunnel_or_underpass(c):
                deferred_tunnels.append(c)
            else:
                by_cl_unnamed[c["cluster_id"]].append(c)

    to_name: List[Dict[str, Any]] = []
    for cid, arr in by_cl_unnamed.items():
        # Rank within cluster by importance
        arr.sort(key=lambda c: (
            -(1 if c["connected_exits"] else 0),
            -(2.0 if c["archetype"] in ("automobility_highway", "bridge_viaduct", "road_tunnel_underpass") else 1.0) * c["length_m"] * (1.0 + 0.04 * c["width_mean_m"]),
        ))
        # Cap total proposed names in super-dense Doondee/LiCity grids to genuinely major corridors
        # while ALWAYS naming 100% of exit-bearing roads and major arterials/bridges/tunnels!
        max_non_exit_per_cl = 55 if cid in ("C13_doondee_west_union", "C14_doondee_east_dawson_gia", "C01_licity_core") else 35
        non_exit_cnt = 0
        for c in arr:
            bb = c["bbox"]
            cx, cz = (bb[0] + bb[3]) / 2.0, (bb[2] + bb[5]) / 2.0
            # Guard Leewoowae State (excluding Li City): NEVER invent [拟·...] names on
            # highway ramps, unmarked expressway segments/viaducts/tunnels, or Z=-764 rail viaducts!
            in_leewoowae_core = (
                -3480 <= cx <= -150
                and -2750 <= cz <= 150
                and not (cx < -2780 and cz < -2350)
                and not (cx >= -340 and cz >= -550)  # preserve Doowei 800m curated local bridges/tunnels
            )
            if in_leewoowae_core:
                if abs(cz + 764.0) <= 12.0 and c["y_min"] >= 84 and c["width_mean_m"] <= 4.5:
                    c["name_status"] = "MINOR_UNLISTED"
                    c["name_origin"] = "RAIL_VIADUCT_EXCLUDED"
                    continue
                if c["archetype"] in ("automobility_highway", "bridge_viaduct", "road_tunnel_underpass", "ramp_sloped_hill"):
                    c["name_status"] = "MINOR_UNLISTED"
                    c["name_origin"] = "UNMARKED_RAMP_OR_TRUNK"
                    continue
                # Only allow genuinely separate standalone local streets with station exits in Leewoowae
                if not c["connected_exits"]:
                    c["name_status"] = "MINOR_UNLISTED"
                    c["name_origin"] = "UNMARKED_LOCAL_NO_SIGN"
                    continue

            has_ex = bool(c["connected_exits"])
            c_ce = comp_edges_map.get(c["road_id"], 1)
            c_cl = comp_len_map.get(c["road_id"], float(c["length_m"]))
            # Layer 2 Guard N1 (#239): NEVER mint PROPOSED *高架/*Viaduct names on isolated components or underground y<=45
            is_fake_viaduct_cand = (
                c["geometry_type"] == "elevated_viaduct"
                and (c_ce <= 15 or c_cl <= 600.0 or c["y_max"] <= 45)
            )
            if is_fake_viaduct_cand:
                c["name_status"] = "MINOR_UNLISTED"
                c["name_origin"] = "ISOLATED_VIADUCT_EXCLUDED"
                continue
            has_ex_valid = has_ex and (c_ce > 6 or (c["geometry_type"] not in ("elevated_viaduct", "road_tunnel", "underpass") and c["y_min"] > 45))
            is_major_struct = c["archetype"] in ("automobility_highway", "bridge_viaduct", "road_tunnel_underpass") and c["length_m"] >= 140.0 and c_ce > 15
            is_froglight = c["archetype"] == "froglight_promenade" and c["length_m"] >= 80.0
            is_notable_street = c["length_m"] >= 150.0 and c["width_mean_m"] >= 5.5
            if has_ex_valid:
                to_name.append(c)
            elif non_exit_cnt < max_non_exit_per_cl and (is_major_struct or is_froglight or is_notable_street or (non_exit_cnt < 12 and c["length_m"] >= 65.0)):
                to_name.append(c)
                non_exit_cnt += 1
            else:
                c["name_status"] = "MINOR_UNLISTED"
                c["name_origin"] = "MINOR_UNLISTED"

    # Name each selected significant corridor naturally
    for c in to_name:
        cl_id = c["cluster_id"]
        bb = c["bbox"]
        cx, cz = (bb[0] + bb[3]) / 2.0, (bb[2] + bb[5]) / 2.0

        # Primary geographic root: connected station exit first, else nearest station within 650m, else cluster root
        root_zh, root_en, sx, sz = "", "", cx, cz
        if c["connected_exits"]:
            e0 = c["connected_exits"][0]
            root_zh, root_en = _clean_station_root(e0["station_name_zh"], e0["station_name_en"])
            sx, sz = float(e0["exit_xyz"][0]), float(e0["exit_xyz"][2])

        # Also query top 4 nearby stations for secondary/connecting root options
        dists, idxs = stn_tree.query([cx, cz], k=4)
        nearby_roots: List[Tuple[str, str, float, float, float]] = []
        for d, ii in zip(dists, idxs):
            if d <= 750.0:
                rz, re_, rx, rz_coord = stn_meta[int(ii)]
                if not any(r[0] == rz for r in nearby_roots):
                    nearby_roots.append((rz, re_, rx, rz_coord, float(d)))

        if not root_zh and nearby_roots:
            root_zh, root_en, sx, sz, _ = nearby_roots[0]
        if not root_zh:
            root_zh, root_en = cl_fallback_root.get(cl_id, ("城郊", "Suburban"))

        suf_zh, suf_en = _suffix_for_road(c)
        dx, dz = cx - sx, cz - sz
        mods = _compass_modifier(dx, dz, c["orientation"], bool(c["connected_exits"]))

        # Try natural candidate names without collisions in the cluster
        chosen_zh, chosen_en = "", ""
        # 1. If long connecting road (>= 260m) with 2 distinct nearby stations, try A-B connecting name
        if c["length_m"] >= 260.0 and len(nearby_roots) >= 2:
            r1z, r1e = nearby_roots[0][0], nearby_roots[0][1]
            r2z, r2e = nearby_roots[1][0], nearby_roots[1][1]
            if (
                r1z != r2z
                and r1z not in r2z
                and r2z not in r1z
                and len(r1z) == 2
                and len(r2z) == 2
                and not (_has_compass(r1z) and _has_compass(r2z))
            ):
                cand_z = f"{r1z}{r2z}{suf_zh}"
                if cand_z not in used_by_cl[cl_id] and _is_natural_road_name(f"{r1z}{r2z}", "", suf_zh):
                    chosen_zh = cand_z
                    chosen_en = f"{r1e}-{r2e} {suf_en}"

        # 2. Try primary root + natural directional/structural modifiers & idiomatic suffix variants
        if not chosen_zh:
            root_options = [(root_zh, root_en)]
            for rz, re_, _, _, _ in nearby_roots:
                if (rz, re_) not in root_options:
                    root_options.append((rz, re_))
            fb = cl_fallback_root.get(cl_id, ("城郊", "Suburban"))
            if fb not in root_options:
                root_options.append(fb)
            # Clean non-compass secondary regional roots if primary roots are dense
            extra_region_roots = {
                "C02_licity_airport_beihai_ftz": [("航站", "Terminal"), ("临空", "Aerotropolis"), ("滨海", "Coastal")],
                "C14_doondee_east_dawson_gia": [("碧坪", "Greenfield"), ("册那", "Cena"), ("道生", "Dawson"), ("骏园", "Junyuan")],
                "C13_doondee_west_union": [("铜钿", "Doondee"), ("灰地", "Ashfield"), ("林屯", "Clinton")],
                "C16_outer_islands": [("海湾", "Bay"), ("临海", "Seaside"), ("沙湾", "Sandbay")],
            }
            for rr in extra_region_roots.get(cl_id, []):
                if rr not in root_options:
                    root_options.append(rr)

            suf_variants = [(suf_zh, suf_en)]
            if suf_zh == "快速路":
                suf_variants.extend([("快线", "Express"), ("大道", "Ave"), ("环路", "Ring Rd"), ("路", "Rd"), ("联络线", "Connector")])
            elif suf_zh == "大道":
                suf_variants.extend([("路", "Rd"), ("环路", "Ring Rd"), ("中路", "Central Rd"), ("滨路", "Waterfront Rd"), ("街", "St")])
            elif suf_zh == "路":
                suf_variants.extend([("街", "St"), ("环路", "Ring Rd"), ("支路", "Branch Rd"), ("道", "Way"), ("巷", "Ln")])
            elif suf_zh == "街":
                suf_variants.extend([("横街", "Cross St"), ("路", "Rd"), ("巷", "Ln"), ("里", "Ln")])
            elif suf_zh == "巷":
                suf_variants.extend([("弄", "Alley"), ("里", "Ln"), ("街", "St"), ("路", "Rd")])
            elif suf_zh == "高架":
                suf_variants.extend([("跨线桥", "Overpass"), ("联络桥", "Connector Bridge"), ("立交桥", "Viaduct"), ("路", "Rd")])
            elif suf_zh == "桥":
                suf_variants.extend([("大桥", "Bridge"), ("跨桥", "Overpass"), ("渡桥", "Crossing")])
            elif suf_zh == "大桥":
                suf_variants.extend([("桥", "Bridge"), ("跨海桥", "Bay Bridge"), ("跨线桥", "Overpass")])
            elif suf_zh == "隧道":
                suf_variants.extend([("通道", "Underpass"), ("地通", "Tunnel"), ("联络道", "Connector")])
            elif suf_zh == "联络道":
                suf_variants.extend([("支路", "Branch Rd"), ("坡道", "Hill Rd"), ("连线", "Link Rd"), ("路", "Rd")])
            elif suf_zh == "步道":
                suf_variants.extend([("径", "Path"), ("步", "Walk"), ("慢道", "Promenade")])
            elif suf_zh == "步梯径":
                suf_variants.extend([("石阶径", "Stone Steps"), ("步道", "Path"), ("山径", "Trail")])

            for rz, re_ in root_options:
                for sz_v, se_v in suf_variants:
                    for mz, me in mods:
                        if not _is_natural_road_name(rz, mz, sz_v):
                            continue
                        cand_z = f"{rz}{mz}{sz_v}"
                        if cand_z in used_by_cl[cl_id]:
                            continue
                        if any(bad in cand_z.lower() for bad in ("heart lake", "星辰", "梦幻", "银河", "神龙", "帝王", "尼格", "nigga")):
                            continue
                        if any(bad in (re_ + " " + se_v).lower() for bad in ("heart lake", "nigga")):
                            continue
                        chosen_zh = cand_z
                        if me:
                            chosen_en = f"{re_} {me.strip()} {se_v}".replace("  ", " ").strip()
                        else:
                            chosen_en = f"{re_} {se_v}".replace("  ", " ").strip()
                        break
                    if chosen_zh:
                        break
                if chosen_zh:
                    break

        if not chosen_zh:
            # Ultra-rare fallback (still strictly natural & validated!)
            chosen_zh = f"{root_zh}新路"
            chosen_en = f"{root_en} New Rd"

        # Guard English strictly against "Heart Lake" and broken punctuation
        chosen_en = re.sub(r"heart\s*lake", "Sinwoo", chosen_en, flags=re.I)
        chosen_en = re.sub(r"\s+", " ", chosen_en).strip(" .,-")

        used_by_cl[cl_id].add(chosen_zh)
        c["name_status"] = "PROPOSED"
        c["name_origin"] = "PROPOSED_LOCAL"
        c["name_zh"] = chosen_zh
        c["name_en"] = chosen_en
        c["display_name"] = f"{chosen_zh} ({chosen_en})"

        # Write concise 1-line geographic basis
        orient_cn = {"E-W": "东西向", "N-S": "南北向", "NW-SE": "西北—东南向", "NE-SW": "东北—西南向", "CURVED_OR_RING": "环形/弧形"}.get(c["orientation"], "")
        if c["connected_exits"]:
            ex_desc = "、".join(f"{e['station_name_zh']} {e['exit_code']}" for e in c["connected_exits"][:3])
            c["naming_basis"] = f"衔接 {ex_desc} 出入口的{orient_cn}{suf_zh}（长 {c['length_m']:.0f}m，均宽 {c['width_mean_m']:.1f}m）"
        else:
            c["naming_basis"] = f"位于{root_zh}片区的{orient_cn}{suf_zh}（长 {c['length_m']:.0f}m，均宽 {c['width_mean_m']:.1f}m，Y={c['y_min']}..{c['y_max']}）"

    # Step 6c: Second-stage Tunnel & Underpass Name Inheritance from BOTH EXISTING & PROPOSED parent roads!
    # Any remaining short/medium unsigned underpass (< 260m) with no parent road stays MINOR_UNLISTED
    # rather than inventing fake `[拟·XX下穿道 / XX隧道]` labels; only genuinely isolated long tunnels (>= 260m)
    # outside Leewoowae State receive standalone proposed tunnel names.
    corr_by_id = {c["road_id"]: c for c in corridors}
    junc_corrs: Dict[str, Set[str]] = defaultdict(set)
    if junctions and seg_to_corr:
        for j in junctions:
            for sid in j.get("connected_segments", []):
                cid = seg_to_corr.get(sid)
                if cid:
                    junc_corrs[j["id"]].add(cid)
    n_tun_pr = _inherit_tunnel_names(corridors, corr_by_id, junc_corrs, allowed_statuses=("EXISTING", "PROPOSED"))
    standalone_tunnels = 0
    suppressed_tunnels = 0
    for c in deferred_tunnels:
        if c["name_status"] != "UNNAMED":
            continue
        bb = c["bbox"]
        cx, cz = (bb[0] + bb[3]) / 2.0, (bb[2] + bb[5]) / 2.0
        in_leewoowae_core = (
            -3480 <= cx <= -150 and -2750 <= cz <= 150
            and not (cx < -2780 and cz < -2350)
            and not (cx >= -340 and cz >= -550)
        )
        if in_leewoowae_core or c["length_m"] < 260.0 or c["geometry_type"] == "underpass":
            c["name_status"] = "MINOR_UNLISTED"
            c["name_origin"] = "UNMARKED_TUNNEL_OR_UNDERPASS"
            suppressed_tunnels += 1
        else:
            # Truly standalone long tunnel (>= 260m) with zero named parent road within 55m
            cl_id = c["cluster_id"]
            dists, idxs = stn_tree.query([cx, cz], k=3)
            root_zh, root_en = "", ""
            for d, ii in zip(dists, idxs):
                if d <= 750.0:
                    root_zh, root_en = stn_meta[int(ii)][0], stn_meta[int(ii)][1]
                    break
            if not root_zh:
                root_zh, root_en = cl_fallback_root.get(cl_id, ("城郊", "Suburban"))
            suf_zh, suf_en = _suffix_for_road(c)
            chosen_zh, chosen_en = "", ""
            for mz, me in _compass_modifier(0.0, 0.0, c["orientation"], False):
                if not _is_natural_road_name(root_zh, mz, suf_zh):
                    continue
                cand_z = f"{root_zh}{mz}{suf_zh}"
                if cand_z not in used_by_cl[cl_id]:
                    chosen_zh = cand_z
                    chosen_en = f"{root_en} {me.strip()} {suf_en}".replace("  ", " ").strip() if me else f"{root_en} {suf_en}"
                    break
            if not chosen_zh:
                c["name_status"] = "MINOR_UNLISTED"
                c["name_origin"] = "UNMARKED_TUNNEL_OR_UNDERPASS"
                suppressed_tunnels += 1
                continue
            chosen_en = re.sub(r"heart\s*lake", "Sinwoo", chosen_en, flags=re.I)
            used_by_cl[cl_id].add(chosen_zh)
            c["name_status"] = "PROPOSED"
            c["name_origin"] = "STANDALONE_LONG_TUNNEL"
            c["name_zh"] = chosen_zh
            c["name_en"] = chosen_en
            c["display_name"] = f"{chosen_zh} ({chosen_en})"
            c["naming_basis"] = f"独立长距离穿山/跨区隧道（长 {c['length_m']:.0f}m，两端均无已命名主路可沿用）"
            standalone_tunnels += 1
    print(f"    Tunnel/underpass Stage 2 (PROPOSED parents): inherited={n_tun_pr}, standalone_long={standalone_tunnels}, suppressed_short={suppressed_tunnels}")


# ---------------------------------------------------------------------------
# 7. Write road_network_named.json & road_naming_catalog.md
# ---------------------------------------------------------------------------
def write_outputs(
    roads_data: Dict[str, Any],
    corridors: List[Dict[str, Any]],
    snapped_exits: List[Dict[str, Any]],
    transit_data: Dict[str, Any],
) -> None:
    corr_by_id = {c["road_id"]: c for c in corridors}

    # Backfill final road names onto snapped_exits
    for ex in snapped_exits:
        c = corr_by_id[ex["snapped_road_id"]]
        ex["snapped_road_status"] = c["name_status"]
        ex["snapped_road_name_zh"] = c["name_zh"]
        ex["snapped_road_name_en"] = c["name_en"]

    # Simplify polylines slightly in JSON only? No, keep exact polylines so navigation & SVG match 1:1!
    status_counts = Counter(c["name_status"] for c in corridors)
    status_km = defaultdict(float)
    for c in corridors:
        status_km[c["name_status"]] += c["length_m"] / 1000.0

    ex_corrs = [c for c in corridors if c["name_status"] == "EXISTING"]
    pr_corrs = [c for c in corridors if c["name_status"] == "PROPOSED"]
    uniq_existing_names = sorted({c["name_zh"] or c["name_en"] for c in ex_corrs})
    uniq_proposed_names = sorted({c["name_zh"] or c["name_en"] for c in pr_corrs})

    # Hard self-audit across 100% of EXISTING & PROPOSED roads (zero regressions allowed!)
    for c in ex_corrs:
        assert "[BACK]" not in (c["name_zh"] + " " + c["name_en"]).upper(), f"Raw [BACK] tag in EXISTING {c['road_id']}: {c['display_name']}"
    for c in pr_corrs:
        z, e = c["name_zh"], c["name_en"]
        low = (z + " " + e).lower()
        assert "heart lake" not in low, f"Forbidden mistranslation in {c['road_id']}: {z}|{e}"
        assert "nigga" not in low and "尼格" not in z, f"Offensive stem in {c['road_id']}: {z}|{e}"
        assert "侧" not in z, f"Robotic '侧' suffix in {c['road_id']}: {z}"
        for bad in ("横大道", "环大道", "横快速", "环快速", "横高架", "环高架", "环联络", "横联络"):
            assert bad not in z, f"Robotic pattern '{bad}' in {c['road_id']}: {z}"
        assert not re.search(r"[鐵鄉園廠區場廳樓廣國際龍東門車灣島橋環濱關]", z), f"Traditional char in PROPOSED {c['road_id']}: {z}"
        assert not re.search(r"[\u4e00-\u9fff]", e), f"CJK leaked into PROPOSED name_en {c['road_id']}: {z} | {e}"
        assert ".(" not in e and ".." not in e, f"Broken English punctuation in {c['road_id']}: {e}"
        # Ensure no doubled 2-char token like 铁堂铁堂
        assert not re.search(r"(.{2})\1", z), f"Doubled token in {c['road_id']}: {z}"
        # Ensure no dangling truncated station stems like 城中车/第三城军
        stem = re.sub(r"(水底隧道|跨线桥|联络桥|立交桥|跨海桥|木栈道|广场路|运河航道|步梯径|石阶径|联络道|联络线|下穿道|快速路|外环路|大道|大街|公路|高速|高架|大桥|隧道|通道|快线|环路|支路|横街|斜街|坡道|步道|慢道|连线|地通|山径|跨桥|渡桥|路|街|道|桥|巷|弄|里|步|径)$", "", z)
        assert not stem.endswith(("车", "军", "机")), f"Dangling stem '{stem}' in PROPOSED {c['road_id']}: {z}"

    d2s = [e["snap_dist_2d_m"] for e in snapped_exits]
    out_obj = {
        "metadata": {
            "generated_at_utc": datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ"),
            "phase": "Phase 1 Read-Only Road Fusion, Naming & Exit Mapping",
            "sop_notice": "100% READ-ONLY on production server. Any future phase that places in-game blocks or signs MUST use frankrailai/cli/mtr_kit.py and pass `python frankrailai/cli/frai.py --prod qa` with exit 0.",
            "source_files": [ROADS_PATH, SIGNS_PATH, TRANSIT_PATH],
            "summary": {
                "raw_segments_total": len(roads_data["segments"]),
                "junctions_total": len(roads_data["junctions"]),
                "corridors_total": len(corridors),
                "corridors_existing": status_counts["EXISTING"],
                "corridors_proposed": status_counts["PROPOSED"],
                "corridors_minor_unlisted": status_counts["MINOR_UNLISTED"],
                "unique_existing_road_names": len(uniq_existing_names),
                "unique_proposed_road_names": len(uniq_proposed_names),
                "km_existing": round(status_km["EXISTING"], 2),
                "km_proposed": round(status_km["PROPOSED"], 2),
                "km_minor_unlisted": round(status_km["MINOR_UNLISTED"], 2),
                "km_total": round(sum(status_km.values()), 2),
                "physical_exits_snapped": len(snapped_exits),
                "exit_snap_median_2d_m": round(float(np.median(d2s)), 1) if d2s else 0.0,
                "exit_snap_within_25m": sum(1 for d in d2s if d <= 25.0),
                "exit_snap_within_50m": sum(1 for d in d2s if d <= 50.0),
            },
        },
        "clusters": roads_data["clusters"],
        "transit_modes_summary": transit_data.get("metadata", {}).get("routes_by_nav_mode_active_visible", {}),
        "roads": corridors,
        "station_exits_snapped": snapped_exits,
    }

    os.makedirs(OUT_DIR, exist_ok=True)
    with open(OUT_JSON, "w", encoding="utf-8") as f:
        json.dump(out_obj, f, ensure_ascii=False, separators=(",", ":"))
    print(f"Wrote {OUT_JSON} ({os.path.getsize(OUT_JSON)/1024/1024:.2f} MB)")

    # Write clean, publication-grade District-by-District Catalog Markdown
    lines: List[str] = []
    sm = out_obj["metadata"]["summary"]
    lines.append("# FrankRail 全服道路命名与出入口衔接总录 (`road_naming_catalog.md`)")
    lines.append("")
    lines.append(f"- **生成时间 (UTC)**: `{out_obj['metadata']['generated_at_utc']}` · **Phase 1 纯只读勘测融合产物**（生产服务器 `0` 改动）")
    lines.append("- **后续施工规范提醒 (Repo SOP)**: 本目录为待审阅路名与路网底图；若后续阶段在游戏内实际安装路牌、导向牌或改造道路方块，**必须**使用 `frankrailai/cli/mtr_kit.py` 并通过 `python frankrailai/cli/frai.py --prod qa`（确认 `exit 0`）。")
    lines.append("")
    lines.append("## 1. 全服融合总览统计")
    lines.append("")
    lines.append("| 指标项 | 数值 | 说明 |")
    lines.append("|---|---:|---|")
    lines.append(f"| 原始道路路段 / 连续命名走廊 | **{sm['raw_segments_total']:,}** → **{sm['corridors_total']:,}** | 经共线合并还原完整连续干道与街巷 |")
    lines.append(f"| **`[现有]` 已适配既有路名走廊 (`EXISTING`)** | **{sm['corridors_existing']:,}** 条（**{sm['unique_existing_road_names']}** 个独立路名，**{sm['km_existing']:.1f} km**） | 严格保留原中文/英文译名（如 `心湖 = Sinwoo`、`龙门大道 = LongMen Ave.`），引用实景路牌/官方站口坐标 |")
    lines.append(f"| **`[拟命名]` 自然拟命名干道与站口路 (`PROPOSED`)** | **{sm['corridors_proposed']:,}** 条（**{sm['unique_proposed_road_names']}** 个独立路名，**{sm['km_proposed']:.1f} km**） | 立足本地地名、站名与路形层级，朴素自然、不刻意造词，供业主审定确认 |")
    lines.append(f"| 次级支巷/短碎端头 (`MINOR_UNLISTED`) | **{sm['corridors_minor_unlisted']:,}** 条（**{sm['km_minor_unlisted']:.1f} km**） | 无站口且短碎支路，完整保留于 `road_network_named.json` 导航拓扑图中 |")
    lines.append(f"| 轨道/机场物理出入口吸附 (`station_exits_snapped`) | **{sm['physical_exits_snapped']:,}** 个物理出入口 | 中位吸附水平距 **{sm['exit_snap_median_2d_m']} m**（`<=25m` 占 **{sm['exit_snap_within_25m']}** 个，`<=50m` 占 **{sm['exit_snap_within_50m']}** 个） |")
    lines.append("")
    lines.append("> **图面图例约定**：所有配套地图（`road_map.svg`、`road_map_overview.png` 及各分区放大详图 `road_map_region_*.png`）中，**深蓝实心牌**代表 `[现有]` 实景已有路名，**青绿虚线牌 (`拟·...`)**代表 `[拟命名]` 待确认自然命名，**黄底方标 (`A1/B1/C1/MAIN`)**代表实盘站口出入口。")
    lines.append("")

    # Group named roads by cluster
    by_cl: Dict[str, List[Dict[str, Any]]] = defaultdict(list)
    for c in corridors:
        if c["name_status"] in ("EXISTING", "PROPOSED"):
            by_cl[c["cluster_id"]].append(c)

    for cl in roads_data["clusters"]:
        cid = cl["cluster_id"]
        arr = by_cl.get(cid, [])
        ex_list = [c for c in arr if c["name_status"] == "EXISTING"]
        pr_list = [c for c in arr if c["name_status"] == "PROPOSED"]
        lines.append(f"## {cid} — {cl['name']}")
        lines.append("")
        bb = cl["bbox_xz"]
        lines.append(f"- **片区范围**: `X[{bb[0]}, {bb[2]}]`, `Z[{bb[1]}, {bb[3]}]`, `Y[{cl['elevation_range_y'][0]}, {cl['elevation_range_y'][1]}]` · **总里程**: `{cl['total_length_m']/1000:.2f} km`")
        lines.append(f"- **命名走廊**: 现有路名 **{len(ex_list)}** 段 · 拟命名干道/站口路 **{len(pr_list)}** 段")
        lines.append("")

        # Aggregate EXISTING by road name inside cluster so catalog is crisp and not repetitive
        if ex_list:
            lines.append("### 1) `[现有]` 既有路名 (`EXISTING`)")
            lines.append("")
            lines.append("| 路名（中 / EN） | 代表 ID | 合并段数 & 总长 | 路形与宽度 | 坐标跨度 `(X, Z, Y)` | 衔接站口 | 实景路牌 / 官方依据 |")
            lines.append("|---|---|---:|---|---|---|---|")
            by_name: Dict[str, List[Dict[str, Any]]] = defaultdict(list)
            for c in ex_list:
                by_name[c["display_name"]].append(c)
            for dname, grp in sorted(by_name.items(), key=lambda kv: -sum(x["length_m"] for x in kv[1])):
                tot_l = sum(x["length_m"] for x in grp)
                rep = max(grp, key=lambda x: x["length_m"])
                xs0 = min(x["bbox"][0] for x in grp)
                xs1 = max(x["bbox"][3] for x in grp)
                zs0 = min(x["bbox"][2] for x in grp)
                zs1 = max(x["bbox"][5] for x in grp)
                ys0 = min(x["y_min"] for x in grp)
                ys1 = max(x["y_max"] for x in grp)
                ex_tags = []
                for x in grp:
                    for e in x["connected_exits"]:
                        tag = f"{e['station_name_zh']} {e['exit_code']}"
                        if tag not in ex_tags:
                            ex_tags.append(tag)
                ex_str = "、".join(ex_tags[:5]) + (f" 等{len(ex_tags)}口" if len(ex_tags) > 5 else "") if ex_tags else "—"
                ev_str = "—"
                for x in grp:
                    if x["sign_evidence"]:
                        e0 = x["sign_evidence"][0]
                        ev_str = f"`{e0['block_id']}` @ `({e0['x']},{e0['y']},{e0['z']})`"
                        break
                lines.append(f"| **{dname}** | `{rep['road_id']}` | {len(grp)}段 / {tot_l:.0f}m | `{rep['geometry_type']}` · 均宽 {rep['width_mean_m']:.1f}m | `X[{xs0},{xs1}] Z[{zs0},{zs1}] Y[{ys0},{ys1}]` | {ex_str} | {ev_str} |")
            lines.append("")

        if pr_list:
            lines.append("### 2) `[拟命名]` 待确认自然命名 (`PROPOSED`)")
            lines.append("")
            lines.append("| 拟定路名（中 / EN） | 编号 | 总长 / 路口 | 路形与通行 | 坐标跨度 `(X, Z, Y)` | 衔接站口 | 命名依据（地理/结构） |")
            lines.append("|---|---|---:|---|---|---|---|")
            for c in sorted(pr_list, key=lambda x: (-(1 if x["connected_exits"] else 0), -x["length_m"])):
                ex_tags = []
                for e in c["connected_exits"]:
                    tag = f"{e['station_name_zh']} {e['exit_code']}"
                    if tag not in ex_tags:
                        ex_tags.append(tag)
                ex_str = "、".join(ex_tags[:4]) + (f" 等{len(ex_tags)}口" if len(ex_tags) > 4 else "") if ex_tags else "—"
                b = c["bbox"]
                lines.append(f"| `拟·` **{c['display_name']}** | `{c['road_id']}` | {c['length_m']:.0f}m / {c['intersection_count']}口 | `{c['geometry_type']}` · 均宽 {c['width_mean_m']:.1f}m · `{c['passability']}` | `X[{b[0]},{b[3]}] Z[{b[2]},{b[5]}] Y[{c['y_min']},{c['y_max']}]` | {ex_str} | {c['naming_basis']} |")
            lines.append("")

    with open(OUT_CATALOG, "w", encoding="utf-8") as f:
        f.write("\n".join(lines))
    print(f"Wrote {OUT_CATALOG} ({len(lines)} lines)")


def main() -> None:
    print("1/5 Loading raw road, sign, and transit datasets...")
    with open(ROADS_PATH, encoding="utf-8") as f:
        roads_data = json.load(f)
    with open(SIGNS_PATH, encoding="utf-8") as f:
        signs_data = json.load(f)
    with open(TRANSIT_PATH, encoding="utf-8") as f:
        transit_data = json.load(f)

    print("2/5 Extracting clean existing road-sign & MTR official road evidence...")
    evidence = build_existing_sign_evidence(signs_data, transit_data)
    print(f"    Evidence records: {len(evidence)}")

    print("3/5 Merging collinear road segments into continuous corridors...")
    corridors, seg_to_corr = merge_into_corridors(roads_data["segments"], roads_data["junctions"], evidence)
    print(f"    {len(roads_data['segments'])} segments -> {len(corridors)} corridors")

    print("4/5 Binding existing road names & snapping physical station exits...")
    bind_signs_and_propagate(corridors, roads_data["junctions"], seg_to_corr, evidence)
    snapped_exits = snap_station_exits(corridors, roads_data["segments"], seg_to_corr, transit_data, roads_data["junctions"])
    ex_cnt = sum(1 for c in corridors if c["name_status"] == "EXISTING")
    print(f"    EXISTING corridors: {ex_cnt} | Snapped exits: {len(snapped_exits)}")

    print("5/5 Generating natural understated proposed names & exporting JSON + Catalog...")
    assign_natural_proposed_names(corridors, transit_data, roads_data["clusters"], roads_data["junctions"], seg_to_corr)
    write_outputs(roads_data, corridors, snapped_exits, transit_data)


if __name__ == "__main__":
    main()
