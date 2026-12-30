/* Lightweight Han-to-Pinyin helper for instant browser road & station search */
(function (global) {
  "use strict";

  const GROUPS = [
    ["a", "阿"], ["ai", "爱矮碍"], ["an", "安岸暗"], ["ao", "奥奧澳"],
    ["ba", "八坝巴"], ["bai", "柏白百"], ["ban", "办半板班"], ["bang", "邦"],
    ["bao", "保堡宝煲爆"], ["bei", "北"], ["ben", "本"], ["bi", "壁彼碧"],
    ["bian", "便编边"], ["bie", "别"], ["bin", "滨濱"], ["bing", "兵冰"],
    ["bo", "博舶驳"], ["bu", "埠布步部"], ["cai", "彩菜财"], ["can", "餐"],
    ["cang", "苍"], ["cao", "草"], ["ce", "侧册测"], ["ceng", "层"],
    ["cha", "岔查茶"], ["chang", "厂场場昌暢畅长"], ["chao", "潮超"], ["che", "車车"],
    ["chen", "沉陈"], ["cheng", "乘城橙"], ["chi", "池驰"], ["chong", "冲重"],
    ["chu", "出初处"], ["chuan", "穿船"], ["chuang", "创"], ["chui", "炊"],
    ["chun", "春"], ["ci", "次此祠"], ["cu", "簇"], ["cui", "翠"],
    ["cun", "村邨"], ["da", "大达"], ["dai", "带待戴"], ["dao", "到岛道"],
    ["de", "德"], ["deng", "灯登"], ["di", "地底滴第蒂迪邸"], ["dian", "典巅殿点电電"],
    ["diao", "钓"], ["ding", "丁锭顶"], ["dong", "东冬冻动東栋洞"], ["dou", "斗"],
    ["du", "度渡独獨都"], ["duan", "断段短"], ["dun", "墩敦顿"], ["duo", "多"],
    ["e", "厄恶轭鳄"], ["er", "二尔"], ["fa", "发"], ["fan", "反帆繁饭"],
    ["fang", "坊房方防"], ["fei", "废肥飞"], ["fen", "分粉"], ["feng", "丰峰"],
    ["fou", "否"], ["fu", "傅夫富府扶福辅"], ["gan", "橄"], ["gang", "岗港"],
    ["gao", "高"], ["ge", "各搁格阁鸽"], ["gen", "根"], ["geng", "更"],
    ["gong", "公共宫宮工"], ["gou", "构购"], ["gu", "古菇谷顾鼓"], ["gua", "瓜"],
    ["guai", "怪"], ["guan", "关官观贯關馆"], ["guang", "光广"], ["gui", "归轨龟"],
    ["guo", "国國果"], ["ha", "蛤"], ["hai", "海"], ["han", "寒"],
    ["hang", "航"], ["hao", "号好"], ["he", "合和核河"], ["hei", "黑"],
    ["heng", "恒横"], ["hong", "红"], ["hou", "候后"], ["hu", "户护湖"],
    ["hua", "画花"], ["huan", "寰换欢环環"], ["huang", "皇黄"], ["hui", "会匯回惠晖會毁汇灰"],
    ["huo", "活火"], ["ji", "吉基季技机极機祭纪记际際集"], ["jia", "假夹家岬架甲驾"], ["jian", "剑检简舰间"],
    ["jiang", "江降"], ["jiao", "交教礁脚角"], ["jie", "截捷接杰界街解阶"], ["jin", "仅浸禁谨进金釒锦"],
    ["jing", "井境径敬景晶泾经靖静"], ["jiu", "九旧"], ["ju", "居巨距"], ["juan", "眷"],
    ["jun", "军郡骏"], ["kai", "开"], ["kan", "看"], ["ke", "克可客科"],
    ["ken", "垦肯"], ["keng", "坑"], ["kong", "恐空"], ["kou", "口"],
    ["ku", "库窟"], ["kua", "跨"], ["kuai", "快"], ["kuang", "旷框矿"],
    ["kuo", "阔"], ["la", "拉"], ["lai", "来莱"], ["lan", "兰榄篮缆蓝"],
    ["lang", "廊朗浪"], ["lao", "老"], ["lei", "雷"], ["leng", "冷"],
    ["li", "丽理璃礼离立里鯉鲤"], ["lian", "炼练联聯莲"], ["liang", "两凉梁粮谅"], ["liao", "瞭"],
    ["lie", "列裂"], ["lin", "嶙林赁邻"], ["ling", "凌岭灵零领"], ["liu", "六刘柳流琉"],
    ["long", "笼隆龙"], ["lou", "楼"], ["lu", "卢录路露鹿麓"], ["lun", "伦輪轮"],
    ["luo", "洛絡络罗落"], ["lv", "绿驴"], ["ma", "码马"], ["mai", "买卖麦"],
    ["man", "慢曼漫"], ["mao", "冒猫贸"], ["mei", "梅煤美"], ["men", "门"],
    ["meng", "檬"], ["mi", "密弥米"], ["mian", "面"], ["miao", "庙"],
    ["min", "民"], ["ming", "明"], ["mo", "漠蘑魔"], ["mu", "墓木目"],
    ["na", "拿那"], ["nan", "南"], ["nei", "内"], ["nen", "嫩"],
    ["neng", "能"], ["ni", "尼泥"], ["nian", "年念"], ["nie", "聂"],
    ["nin", "您"], ["ning", "柠"], ["niu", "牛纽"], ["nong", "弄"],
    ["nu", "奴"], ["nuo", "诺"], ["pai", "排"], ["pan", "畔盘"],
    ["pang", "旁"], ["pian", "片"], ["piao", "漂票"], ["ping", "坪平瓶苹"],
    ["po", "坡泊"], ["pu", "噗圃普瀑"], ["qi", "其启奇期栖祈齐"], ["qian", "前堑浅"],
    ["qiang", "墙"], ["qiao", "巧桥"], ["qing", "请轻青"], ["qiong", "穹"],
    ["qiu", "球"], ["qu", "区取渠"], ["quan", "全圈"], ["qun", "群"],
    ["ran", "然"], ["rao", "绕"], ["re", "热"], ["ren", "人"],
    ["ri", "日"], ["rong", "溶荣融"], ["rou", "肉"], ["ru", "入"],
    ["ruan", "软"], ["rui", "瑞"], ["run", "润"], ["ruo", "若"],
    ["sai", "塞"], ["san", "三"], ["sang", "桑"], ["sen", "森"],
    ["sha", "厦沙"], ["shan", "山扇"], ["shang", "上商赏"], ["shao", "哨绍"],
    ["she", "社舍"], ["shen", "慎深神"], ["sheng", "升圣生省胜"], ["shi", "世事十史室市时是狮石示视试驶"],
    ["shou", "售手狩"], ["shu", "书墅属术枢树"], ["shuang", "双"], ["shui", "水税"],
    ["si", "丝四寺思斯祀私"], ["song", "松淞颂"], ["su", "宿速"], ["sui", "隧"],
    ["suo", "所梭索"], ["ta", "他塔"], ["tai", "台太态"], ["tan", "探滩潭灘"],
    ["tang", "唐堂樘"], ["tao", "桃"], ["te", "特"], ["teng", "腾"],
    ["ti", "体提梯體"], ["tian", "天田鈿钿"], ["tie", "鐵铁"], ["ting", "亭停厅庭廷梃汀艇"],
    ["tong", "桐统通銅铜"], ["tou", "头"], ["tu", "图土"], ["tun", "屯"],
    ["wa", "瓦蛙"], ["wai", "外"], ["wan", "湾灣皖"], ["wang", "往望王罔"],
    ["wei", "位卫味围尾未维"], ["wen", "文温"], ["wu", "五坞屋无武污物芜"], ["xi", "息戏汐溪系西錫锡隙"],
    ["xia", "下霞"], ["xian", "县綫线藓险"], ["xiang", "乡厢向巷想箱鄉项"], ["xiao", "小霄"],
    ["xie", "协斜歇蟹"], ["xin", "信心新馨"], ["xing", "兴形性星杏行醒"], ["xiu", "修"],
    ["xu", "墟徐许"], ["xuan", "旋眩"], ["xue", "学穴雪"], ["xun", "峋巡训讯"],
    ["ya", "崖涯牙雅"], ["yan", "严堰岩烟眼验"], ["yang", "洋羊阳"], ["yao", "要"],
    ["ye", "业椰野"], ["yi", "一仪伊医怡意易椅艺遗"], ["yin", "茵荫银阴饮"], ["ying", "影樱瀛营迎鹰"],
    ["yong", "永涌"], ["you", "优友右幽有油游由"], ["yu", "于域宇屿狱育豫雨鱼"], ["yuan", "原园圆園垣源苑远院鼋"],
    ["yue", "月阅鸑"], ["yun", "云晕运"], ["zai", "仔在"], ["zan", "暂"],
    ["zang", "脏藏"], ["ze", "泽"], ["zhai", "寨"], ["zhan", "展栈站"],
    ["zhang", "张障"], ["zhao", "沼"], ["zhe", "蔗"], ["zhen", "真镇"],
    ["zheng", "政正"], ["zhi", "之制址支直蜘"], ["zhong", "中种终钟"], ["zhou", "州洲"],
    ["zhu", "主柱注渚蛛贮驻"], ["zhuan", "专砖轉转"], ["zhuang", "庄桩"], ["zhuo", "鷟"],
    ["zi", "子字紫自资"], ["zong", "总综"], ["zu", "租组"], ["zuan", "钻"],
    ["zui", "最"], ["zun", "尊"], ["zuo", "坐左座"]
  ];

  const MAP = new Map();
  for (let i = 0; i < GROUPS.length; i++) {
    const py = GROUPS[i][0];
    const chars = GROUPS[i][1];
    for (let j = 0; j < chars.length; j++) {
      if (!MAP.has(chars[j])) MAP.set(chars[j], py);
    }
  }

  function toPinyin(text) {
    if (!text) return { full: "", init: "" };
    let full = "";
    let init = "";
    let inAscii = false;
    for (let i = 0; i < text.length; i++) {
      const ch = text[i];
      const code = text.charCodeAt(i);
      if ((code >= 0x4e00 && code <= 0x9fff) || (code >= 0x3400 && code <= 0x4dbf)) {
        inAscii = false;
        const syl = MAP.get(ch);
        if (syl) {
          full += syl;
          init += syl[0];
        }
      } else if ((code >= 97 && code <= 122) || (code >= 65 && code <= 90) || (code >= 48 && code <= 57)) {
        const lo = ch.toLowerCase();
        full += lo;
        if (!inAscii) {
          init += lo;
          inAscii = true;
        }
      } else {
        inAscii = false;
      }
    }
    return { full, init };
  }

  global.FrankPinyin = { toPinyin };
})(window);
