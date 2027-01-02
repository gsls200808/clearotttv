package com.clearotttv.tv.provider

import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

enum class ChannelKind { TV, RADIO }

/** 聚合所有源频道，按分组生成 m3u（频道名归一化，显示参考酷9） */
object ChannelCatalog {

    data class Entry(
        val module: String,
        val vodId: String,
        val rawName: String,
        val name: String,
        val group: String,
        val epgId: String?,
        val providerGroup: String,
        val width: Int = 0,
        val height: Int = 0,
        val bitrateKbps: Int = 0,
        val isRadio: Boolean = false,
    )

    /** 流质量（宽度、高度、平均码率 kbps），同频道名来源按分辨率、码率从高到低排序 */
    private data class Quality(val width: Int, val height: Int, val bitrateKbps: Int)

    /** 同一频道名聚合多个来源，界面只显示一项，左右切换来源 */
    data class MergedChannel(
        val name: String,
        val group: String,
        val sources: List<Entry>,
        val isRadio: Boolean = false,
    )

    private const val GROUP_CCTV = "央视"
    private const val GROUP_WS = "卫视"
    private const val GROUP_WS_4K = "卫视4K"
    private const val GROUP_PUBLIC = "全国公共"
    private const val GROUP_PAID = "数字付费"
    private const val GROUP_MOVIE = "电影"
    private const val GROUP_DRAMA = "电视剧"
    private const val GROUP_KID = "少儿"
    private const val GROUP_OTHER = "其它"
    private const val GROUP_NATIONAL = "国家台"

    private val PROVINCES = listOf(
        "北京", "上海", "天津", "重庆", "河北", "山西", "内蒙古", "辽宁", "吉林",
        "黑龙江", "江苏", "浙江", "安徽", "福建", "江西", "山东", "河南", "湖北",
        "湖南", "广东", "广西", "海南", "四川", "贵州", "云南", "西藏", "陕西",
        "甘肃", "青海", "宁夏", "新疆", "香港", "台湾", "澳门",
    )
    private val TV_GROUP_ORDER = listOf(GROUP_CCTV, GROUP_WS, GROUP_WS_4K, GROUP_PUBLIC, GROUP_PAID) +
        PROVINCES + listOf(GROUP_MOVIE, GROUP_DRAMA, GROUP_KID, GROUP_OTHER)
    private val RADIO_GROUP_ORDER = listOf(GROUP_NATIONAL) +
        PROVINCES + listOf(GROUP_OTHER)
    private val GROUP_ORDER = listOf(GROUP_CCTV, GROUP_WS, GROUP_WS_4K, GROUP_PUBLIC, GROUP_PAID, GROUP_NATIONAL) +
        PROVINCES + listOf(GROUP_MOVIE, GROUP_DRAMA, GROUP_KID, GROUP_OTHER)

    private val MODULE_PRIORITY = listOf(
        "cctv", "cbn", "csst", "btime", "tianyi", "sichuan", "migu", "ysp", "xuexi", "gdtv", "jstv", "cztv", "jxntv", "fjtv",
        "sztv", "kankan", "hn", "fhx", "xhnc", "hndj", "qtv", "tianjin", "hlj", "jlntv", "nmtv", "liaoning", "dalian", "ady",
        "chongqing", "chengdu", "sichuan-cities", "gzstv", "gansu", "yunnan", "shanxi", "shaanxi", "qinghai",
        "anhui", "xinjiang", "xizang", "guangxi", "hainan", "hebei", "shandong", "hubei",
        "gz", "hz", "nc", "xa", "sjz", "nb",
    )

    // 各源默认质量（按实际播放分片抽样实测），同频道名时高分辨率/高码率来源排前面
    private val MODULE_QUALITY = mapOf(
        "ysp" to Quality(1920, 1080, 3300),
        "cbn" to Quality(1920, 1080, 2300),
        "csst" to Quality(1280, 720, 1600),
        "btime" to Quality(1920, 1080, 2300),
        "tianyi" to Quality(1920, 1080, 2300),
        "sichuan" to Quality(1920, 1080, 2500),
        "jstv" to Quality(1920, 1080, 2500),
        "kankan" to Quality(1920, 1080, 2300),
        "sztv" to Quality(1920, 1080, 2250),
        "cztv" to Quality(1920, 1080, 1050),
        "gdtv" to Quality(1280, 720, 1600),
        "cctv" to Quality(1280, 720, 1400),
        "ady" to Quality(1280, 720, 1100),
        "qtv" to Quality(1280, 720, 1150),
        "tianjin" to Quality(1920, 1080, 2500),
        "hlj" to Quality(1920, 1080, 2700),
        "jlntv" to Quality(720, 576, 400),
        "nmtv" to Quality(1920, 1080, 2200),
        "chongqing" to Quality(1280, 720, 1600),
        "chengdu" to Quality(1280, 720, 1500),
        "sichuan-cities" to Quality(1280, 720, 1200),
        "gzstv" to Quality(1280, 720, 1400),
        "gansu" to Quality(1280, 720, 1400),
        "yunnan" to Quality(1280, 720, 1400),
        "shanxi" to Quality(1280, 720, 1400),
        "shaanxi" to Quality(1280, 720, 1400),
        "qinghai" to Quality(1280, 720, 1400),
        "anhui" to Quality(1280, 720, 1400),
        "xinjiang" to Quality(1280, 720, 1400),
        "xizang" to Quality(1280, 720, 2564),
        "guangxi" to Quality(1280, 720, 2000),
        "hainan" to Quality(1280, 720, 1500),
        "hebei" to Quality(1280, 720, 1800),
        "shandong" to Quality(1280, 720, 2000),
        "hubei" to Quality(1280, 720, 2000),
        "gz" to Quality(1280, 720, 1800),
        "hz" to Quality(1280, 720, 1800),
        "nc" to Quality(1280, 720, 1400),
        "xa" to Quality(1280, 720, 1400),
        "sjz" to Quality(1280, 720, 1400),
        "nb" to Quality(1280, 720, 1400),
        "liaoning" to Quality(1280, 720, 1500),
        "dalian" to Quality(1280, 720, 1200),
        "jxntv" to Quality(1280, 720, 900),
        "xhnc" to Quality(1280, 720, 260),
        "xuexi" to Quality(720, 576, 1200),
        "hndj" to Quality(720, 480, 1000),
        "migu" to Quality(854, 480, 900),
        "fhx" to Quality(854, 480, 650),
        "hn" to Quality(640, 360, 450),
        "fjtv" to Quality(640, 360, 370),
    )

    // 频道级实测覆盖（低清晰度或 4K 等与源默认值不同的频道）
    private val ENTRY_QUALITY = mapOf(
        "cctv:cctv3" to Quality(960, 540, 1100),
        "cctv:cctv6" to Quality(960, 540, 1150),
        "cctv:cctv8" to Quality(960, 540, 700),
        "kankan:2" to Quality(1280, 720, 1200),
        "sztv:szws4k" to Quality(3840, 2160, 3500),
        "jlntv:satellite" to Quality(1920, 1080, 4177),
        "jlntv:city" to Quality(1920, 1080, 4177),
        "jlntv:life" to Quality(1920, 1080, 4177),
        "jlntv:movies" to Quality(1920, 1080, 4177),
        "jlntv:rural" to Quality(1920, 1080, 4177),
        "jlntv:variety-culture" to Quality(1920, 1080, 4177),
    )

    private fun qualityOf(module: String, vodId: String): Quality =
        ENTRY_QUALITY["$module:$vodId"] ?: MODULE_QUALITY[module] ?: Quality(0, 0, 0)

    private const val LOGO_BASE = "https://gcore.jsdelivr.net/gh/taksssss/tv/icon/"
    private val CCTV_NAMES = mapOf(
        1 to "CCTV-1 综合", 2 to "CCTV-2 财经", 3 to "CCTV-3 综艺",
        4 to "CCTV-4 中文国际", 5 to "CCTV-5 体育", 6 to "CCTV-6 电影",
        7 to "CCTV-7 国防军事", 8 to "CCTV-8 电视剧", 9 to "CCTV-9 纪录",
        10 to "CCTV-10 科教", 11 to "CCTV-11 戏曲", 12 to "CCTV-12 社会与法",
        13 to "CCTV-13 新闻", 14 to "CCTV-14 少儿", 15 to "CCTV-15 音乐",
        16 to "CCTV-16 奥林匹克", 17 to "CCTV-17 农业农村",
    )
    private val SATELLITE_ORDER = listOf(
        "北京卫视", "东方卫视", "湖南卫视", "浙江卫视", "江苏卫视", "广东卫视",
        "深圳卫视", "深圳卫视 4K", "东南卫视", "海峡卫视", "山东卫视", "安徽卫视",
        "河南卫视", "河北卫视", "湖北卫视", "江西卫视", "辽宁卫视", "吉林卫视",
        "黑龙江卫视", "四川卫视", "重庆卫视", "贵州卫视", "云南卫视", "广西卫视",
        "海南卫视", "陕西卫视", "山西卫视", "甘肃卫视", "宁夏卫视", "青海卫视",
        "新疆卫视", "西藏卫视", "内蒙古卫视", "内蒙古蒙语卫视", "西藏藏语卫视",
        "延边卫视", "康巴卫视", "安多卫视", "兵团卫视", "三沙卫视", "大湾区卫视",
        "大湾区卫视(海外版)", "天津卫视", "农林卫视", "山东教育卫视", "厦门卫视",
        "南方卫视", "旅游卫视",
    )
    private val SATELLITE_RANK = SATELLITE_ORDER.withIndex().associate { it.value to it.index }

    private fun isWs4k(name: String): Boolean =
        name.contains("卫视") && (name.contains("4K", ignoreCase = true) ||
            name.contains("超高清") || name.contains("超清"))

    private fun ws4kBaseName(name: String): String =
        name.replace(" ", "")
            .replace("超高清", "")
            .replace("超清", "")
            .replace("4K", "", ignoreCase = true)

    private val RENAME = mapOf(
        "福建东南卫视" to "东南卫视",
        "中国农林卫视" to "农林卫视",
        "大湾区卫视(海外版)" to "大湾区卫视(海外版)",
        "深圳卫视-4k" to "深圳卫视 4K",
        "深圳卫视-4K" to "深圳卫视 4K",
        "中国教育电视台1频道" to "中国教育电视台1",
        "CETV-1" to "中国教育电视台1",
        "上视新闻综合" to "上海新闻综合",
        "上视东方影视" to "上海东方影视",
        "fhx:資訊台" to "凤凰资讯台",
        "sichuan:四川卫视4K超高清SDR" to "四川卫视 4K",
        "fhx:中文台" to "凤凰中文台",
        "fhx:香港台" to "凤凰香港台",
        "migu:体育休闲频道" to "江苏体育休闲",
        "migu:公共新闻频道" to "江苏公共新闻",
        "migu:优漫卡通频道" to "优漫卡通",
        "csst:江苏新闻频道" to "江苏公共新闻",
        "csst:江苏优漫卡通频道" to "优漫卡通",
        "csst:江西经济·生活频道" to "江西经济生活",
        "csst:江西公共·农业频道" to "江西公共农业",
        "csst:吉林延边卫视" to "延边卫视",
        "csst:内蒙古蒙古语卫视" to "内蒙古蒙语卫视",
        "csst:湖北黄石新闻综合" to "黄石新闻综合",
        "csst:湖北随州综合" to "随州综合",
        "csst:湖北随州农村" to "随州农村",
        "csst:湖北襄阳经济生活" to "襄阳经济生活",
        "csst:湖南长沙新闻综合" to "长沙新闻",
        "csst:湖南长沙政法" to "长沙政法",
        "csst:楚天交通" to "楚天交通广播",
        "csst:江西新闻广播" to "江西综合新闻广播",
        "csst:广西人民广播电台综合广播" to "广西人民广播",
        "csst:内蒙古交通之声广播" to "内蒙古交通广播",
        "csst:辽宁综合广播" to "辽宁之声",
        "csst:金鹰卡通卫视" to "金鹰卡通",
        "migu:海南广播电视总台新闻频道" to "海南新闻",
        "migu:海南广播电视总台自贸频道" to "海南自贸",
        "migu:海南广播电视总台社会与法频道" to "海南社会与法",
        "migu:海南广播电视总台文旅频道" to "海南文旅",
        "migu:海南广播电视总台少儿频道" to "海南少儿",
        "cztv:经济生活" to "浙江经济生活",
        "cztv:教科影视" to "浙江教科影视",
        "cztv:民生休闲" to "浙江民生休闲",
        "cztv:新闻" to "浙江新闻",
        "cztv:少儿频道" to "浙江少儿",
        "qtv:新闻综合" to "青岛新闻综合",
        "qtv:经济生活" to "青岛经济生活",
        "qtv:银色年华" to "青岛银色年华",
        "qtv:教育" to "青岛教育",
        "jxntv:都市频道" to "江西都市",
        "jxntv:经济生活频道" to "江西经济生活",
        "jxntv:公共·农业频道" to "江西公共农业",
        "jxntv:少儿频道" to "江西少儿",
        "jxntv:新闻频道" to "江西新闻",
        "jxntv:移动电视频道" to "江西移动电视",
        "jxntv:陶瓷频道" to "江西陶瓷",
        "fjtv:综合频道" to "福建综合",
        "fjtv:新闻频道" to "福建新闻",
        "fjtv:文旅·体育频道" to "福建文旅体育",
        "fjtv:少儿频道" to "福建少儿",
        "gdtv:4K超高清" to "广东4K超高清",
        "gdtv:纪录片" to "广东纪录片",
        "gdtv:健康" to "广东健康",
        "gdtv:GRTN生活" to "广东生活",
        "sztv:宜和购物频道" to "宜和购物",
        "sztv:国际频道" to "深圳国际",
        "sztv:移动频道" to "深圳移动",
        "sztv:深圳都市频道" to "深圳都市",
        "sztv:深圳电视剧频道" to "深圳电视剧",
        "sztv:深圳少儿频道" to "深圳少儿",
        "kankan:东方卫视" to "东方卫视 4K",
        "kankan:新闻综合" to "上海新闻综合",
        "kankan:都市频道" to "上海都市",
        "kankan:魔都眼" to "上海魔都眼",
        "kankan:新纪实" to "上海新纪实",
        "kankan:五星体育" to "上海五星体育",
        "kankan:第一财经" to "上海第一财经",
        "hndj:河南卫视频道" to "河南卫视",
        "hndj:河南都市频道" to "河南都市",
        "hndj:河南民生频道" to "河南民生",
        "hndj:河南梨园频道" to "梨园频道",
        "hndj:河南乡村频道" to "河南乡村",
        "hndj:河南武术世界" to "武术世界",
        "hn:湖南卫视频道" to "湖南卫视",
        "tianjin:天津卫视" to "天津卫视 4K",
        "csst:黑龙江农业・科教频道" to "黑龙江农业科教",
        "nmtv:内蒙古蒙古语卫视" to "内蒙古蒙语卫视",
        "chongqing:CQTV新闻" to "重庆新闻",
    )
    private val KEEP_SUFFIX = setOf("梨园频道", "书画频道", "戏曲频道")

    /** 过于通用的栏目名，不参与「有短取短」的包含匹配，避免误合并不同地方台 */
    private val GENERIC_NORMALIZED_NAMES = setOf(
        "新闻", "综合", "生活", "少儿", "科教", "都市", "影视", "公共", "经济", "教育", "体育",
        "财经", "农村", "文旅", "文艺", "纪录", "电影", "频道", "卫视", "电台", "广播",
        "农牧", "农业", "文体", "健康", "旅游", "移动", "资讯", "故事", "剧场", "时尚", "法治",
        "戏曲", "书画", "政法", "百姓", "人物", "Discovery",
        "新闻综合", "经济生活", "农业科教", "少儿科教", "文体娱乐", "都市生活", "公共农业",
        "旅游生活", "移动电视", "体育休闲", "公共新闻", "民生休闲", "政法", "生活资讯",
    )

    private val LOCAL_PROVINCE_MODULES = setOf(
        "gdtv", "jstv", "cztv", "jxntv", "fjtv", "hn", "hndj", "kankan", "fhx", "tianjin", "hlj", "jlntv", "nmtv",
        "liaoning", "btime", "gzstv", "gansu", "yunnan", "shanxi", "shaanxi", "qinghai", "anhui", "xinjiang",
    )
    private val LOCAL_CITY_MODULES = setOf("sztv", "qtv", "dalian")
    private val SHOPPING_KEYWORDS = listOf("购物", "好易购", "快乐购")
    /** 市县级台名称关键词：省分组内命中则排在省级台之后（部分源频道名带省名前缀，按包含匹配） */
    private val LOCAL_CITY_KEYWORDS = listOf(
        "沈阳", "大连", "大庆", "淄博", "阜阳", "濮阳", "襄阳", "随州", "黄石", "长沙", "岳阳", "株洲",
        "淮安", "南京", "盐城", "泰州", "连云港", "宿迁", "徐州", "南通", "镇江",
        "深圳", "青岛", "漳州", "柳州", "玉林", "阿克苏", "儋州",
        "成都", "简阳", "彭州", "青白江", "蒲江", "大邑", "金堂", "邛崃", "郫都", "双流", "温江", "新都",
        "成华", "武侯", "金牛", "青羊", "锦江", "高新",
        "绵阳", "泸州", "遂宁", "内江", "达州", "巴中", "甘孜", "阿坝", "广元", "宜宾", "凉山", "雅安",
        "乐山", "眉山", "资阳", "德阳", "攀枝花", "南充",
        "长春", "四平", "辽源", "通化", "白山", "白城", "松原",
        // 山西、内蒙古、云南等广电源内的市县台
        "太原", "朔州", "忻州", "阳泉", "吕梁", "晋中", "长治", "晋城", "临汾", "运城", "曲沃", "侯马", "芮城",
        "呼和浩特", "包头", "乌海", "赤峰", "呼伦贝尔", "兴安盟", "通辽", "锡林郭勒", "乌兰察布",
        "鄂尔多斯", "巴彦淖尔", "阿拉善",
        "临沧", "怒江", "昭通", "文山", "红河", "楚雄", "大理", "丽江", "玉溪", "保山",
        // 中国视听等源的市台频道
        "石家庄", "常州", "杭州", "宁波", "温州", "衢州", "临安", "富阳", "临平", "乐清", "永嘉",
        "新昌", "安吉", "义乌", "奉化", "桐乡",
        "亳州", "宁国", "砀山",
        "南昌", "九江", "景德镇", "萍乡", "新余", "鹰潭", "宜春", "上饶", "吉安", "抚州",
        "福清", "闽侯", "尤溪", "泉港", "永春", "漳浦",
        "黄冈", "荆门", "孝感", "宜昌", "蔡甸", "新洲", "监利",
        "郴州", "常德", "道县",
        "广州", "珠海", "韶关", "梅州", "汕尾", "东莞", "中山", "信宜", "开平",
        "七台河", "鹤岗", "黑河",
        "拉萨", "西安", "印江", "绵竹", "射洪",
    )

    private val PAID_KEYWORDS = listOf(
        "风云剧场", "第一剧场", "怀旧剧场", "老故事", "发现之旅", "熊猫频道",
        "书画频道", "梨园频道", "武术世界", "快乐垂钓", "四海钓鱼", "赛事最经典",
        "体坛名栏汇", "城市联赛轮播台", "建党105周年", "最强综艺趴", "新动力量创一流",
        "中华特产", "环球旅游", "财富天下", "CHC", "求索", "高尔夫", "风云音乐",
        "风云足球", "央视精品", "游戏风云", "劲爆体育", "全纪实", "法治天地",
        "金色学堂", "都市剧场", "欢笑剧场", "极速汽车", "生活时尚", "七彩戏剧",
        "幸福彩", "新视觉", "动漫秀场",
        // 省级付费/纪实/理财类频道：金鹰纪实(湖南)、BRTV纪实科教(北京)、上海新纪实、家庭理财(辽宁)
        "纪实", "理财",
    )
    private val EDU_KEYWORDS = listOf("教育", "教科")
    private val KID_KEYWORDS = listOf("少儿", "卡通", "动画", "炫动")
    private val DRAMA_KEYWORDS = listOf("电视剧", "剧场", "经典剧")
    private val MOVIE_KEYWORDS = listOf("电影", "影视", "影迷", "放映厅")

    private val PROVINCE_KEYWORDS = listOf(
        "北京" to "北京", "上海" to "上海", "上视" to "上海", "魔都" to "上海",
        "第一财经" to "上海", "五星体育" to "上海", "天津" to "天津", "重庆" to "重庆",
        "河北" to "河北", "山西" to "山西", "曲沃" to "山西", "侯马" to "山西",
        "芮城" to "山西", "内蒙古" to "内蒙古", "辽宁" to "辽宁", "吉林" to "吉林",
        "黑龙江" to "黑龙江", "大庆" to "黑龙江", "江苏" to "江苏", "南京" to "江苏",
        "盐城" to "江苏", "淮安" to "江苏", "泰州" to "江苏", "连云港" to "江苏",
        "宿迁" to "江苏", "徐州" to "江苏", "南通" to "江苏", "宜兴" to "江苏",
        "溧水" to "江苏", "镇江" to "江苏", "新沂" to "江苏", "泗洪" to "江苏",
        "浙江" to "浙江", "钱江" to "浙江", "临安" to "浙江", "富阳" to "浙江",
        "临平" to "浙江", "乐清" to "浙江", "永嘉" to "浙江", "新昌" to "浙江",
        "安吉" to "浙江", "义乌" to "浙江", "奉化" to "浙江", "桐乡" to "浙江",
        "之江" to "浙江", "安徽" to "安徽", "宁国" to "安徽", "砀山" to "安徽",
        "阜阳" to "安徽", "宿州" to "安徽", "福建" to "福建", "漳州" to "福建",
        "福清" to "福建", "闽侯" to "福建", "尤溪" to "福建", "泉港" to "福建",
        "永春" to "福建", "漳浦" to "福建", "江西" to "江西", "山东" to "山东",
        "青岛" to "山东", "淄博" to "山东", "河南" to "河南", "濮阳" to "河南",
        "湖北" to "湖北", "襄阳" to "湖北", "随州" to "湖北", "蔡甸" to "湖北",
        "新洲" to "湖北", "黄石" to "湖北", "监利" to "湖北", "湖南" to "湖南",
        "长沙" to "湖南", "岳阳" to "湖南", "株洲" to "湖南", "道县" to "湖南",
        "金鹰" to "湖南", "广东" to "广东", "深圳" to "广东", "广州" to "广东",
        "珠江" to "广东", "信宜" to "广东", "开平" to "广东", "岭南" to "广东",
        "羊城" to "广东", "广西" to "广西", "柳州" to "广西", "玉林" to "广西",
        "海南" to "海南", "儋州" to "海南", "四川" to "四川", "绵竹" to "四川",
        "射洪" to "四川", "贵州" to "贵州", "印江" to "贵州", "云南" to "云南",
        "西藏" to "西藏", "陕西" to "陕西", "甘肃" to "甘肃", "青海" to "青海",
        "宁夏" to "宁夏", "新疆" to "新疆", "阿克苏" to "新疆", "香港" to "香港",
        "凤凰" to "香港", "台湾" to "台湾", "澳门" to "澳门",
    ).sortedByDescending { it.first.length }

    /** 提供商启停对话框用：模块、显示名、电视/广播频道统计及是否属于「市区县」二级 */
    data class ProviderInfo(
        val module: String,
        val label: String,
        val totalCount: Int,
        val tvCount: Int,
        val radioCount: Int,
        val city: Boolean = false,
    )

    const val CITY_PROVIDER_PARENT = "市区县"

    /** 省级以下的市县级平台：在「提供商启停」中归入「市区县」二级并显示对应城市名（不含直辖市） */
    private val CITY_PROVIDER_LABELS = linkedMapOf(
        "sztv" to "深圳",
        "dalian" to "大连",
        "qtv" to "青岛",
        "chengdu" to "成都",
        "gz" to "广州",
        "hz" to "杭州",
        "nc" to "南昌",
        "xa" to "西安",
        "sjz" to "石家庄",
        "nb" to "宁波",
    )

    private data class CachedEntries(val version: Int, val all: List<Entry>, val enabled: List<Entry>)

    @Volatile
    private var entriesCache: CachedEntries? = null

    /** 凭据或提供商启停变化（CredentialStore.version 递增）后重建频道目录 */
    @Synchronized
    private fun currentEntries(): List<Entry> {
        val version = CredentialStore.version
        val cached = entriesCache
        if (cached != null && cached.version == version) return cached.enabled
        val all = buildEntries()
        val enabled = all.filter { CredentialStore.isProviderEnabled(it.module) }
        entriesCache = CachedEntries(version, all, enabled)
        return enabled
    }

    /** 列出所有提供商（含已禁用）及其频道数，供「提供商启停」界面展示 */
    @Synchronized
    fun providerSummaries(): List<ProviderInfo> {
        val version = CredentialStore.version
        val cached = entriesCache
        val all = if (cached != null && cached.version == version) {
            cached.all
        } else {
            val built = buildEntries()
            entriesCache = CachedEntries(
                version, built, built.filter { CredentialStore.isProviderEnabled(it.module) },
            )
            built
        }
        val grouped = LinkedHashMap<String, MutableList<Entry>>()
        for (e in all) grouped.getOrPut(e.module) { ArrayList() }.add(e)
        return MODULE_PRIORITY.mapNotNull { module ->
            val list = grouped[module] ?: return@mapNotNull null
            ProviderInfo(
                module = module,
                label = CITY_PROVIDER_LABELS[module] ?: list.first().providerGroup,
                totalCount = list.size,
                tvCount = list.count { !it.isRadio },
                radioCount = list.count { it.isRadio },
                city = module in CITY_PROVIDER_LABELS,
            )
        }
    }

    private fun buildEntries(): List<Entry> {
        val all = ArrayList<TvChannel>()
        all.addAll(CctvProvider.CHANNELS)
        all.addAll(CbnProvider.CHANNELS)
        all.addAll(CsstProvider.CHANNELS)
        all.addAll(BtimeProvider.CHANNELS)
        all.addAll(TianyiProvider.CHANNELS)
        all.addAll(SichuanProvider.CHANNELS)
        all.addAll(MiguProvider.CHANNELS)
        all.addAll(YspProvider.CHANNELS)
        all.addAll(XuexiProvider.CHANNELS)
        all.addAll(GdtvProvider.CHANNELS)
        all.addAll(JstvProvider.CHANNELS)
        all.addAll(CztvProvider.CHANNELS)
        all.addAll(JxntvProvider.CHANNELS)
        all.addAll(FjtvProvider.CHANNELS)
        all.addAll(SztvProvider.CHANNELS)
        all.addAll(KankanProvider.CHANNELS)
        all.addAll(HnProvider.CHANNELS)
        all.addAll(FhxProvider.CHANNELS)
        all.addAll(XhncProvider.CHANNELS)
        all.addAll(HndjProvider.CHANNELS.map { TvChannel("hndj", it.vodId, it.name, "河南广电") })
        all.addAll(QtvProvider.CHANNELS)
        all.addAll(TianjinProvider.CHANNELS)
        all.addAll(HeilongjiangProvider.CHANNELS)
        all.addAll(JlntvProvider.CHANNELS)
        all.addAll(NmtvProvider.CHANNELS)
        all.addAll(LiaoningProvider.CHANNELS)
        all.addAll(DalianProvider.CHANNELS)
        all.addAll(AdyProvider.CHANNELS)
        all.addAll(ChongqingProvider.CHANNELS)
        all.addAll(ChengduProvider.TV_CHANNELS)
        all.addAll(SichuanCitiesProvider.TV_CHANNELS)
        all.addAll(GzstvProvider.TV_CHANNELS)
        all.addAll(GansuProvider.TV_CHANNELS)
        all.addAll(YunnanProvider.TV_CHANNELS)
        all.addAll(ShanxiProvider.TV_CHANNELS)
        all.addAll(ShaanxiProvider.TV_CHANNELS)
        all.addAll(QinghaiProvider.TV_CHANNELS)
        all.addAll(AnhuiProvider.TV_CHANNELS)
        all.addAll(XinjiangProvider.TV_CHANNELS)
        all.addAll(XizangProvider.CHANNELS)
        all.addAll(GuangxiProvider.CHANNELS)
        all.addAll(HainanProvider.CHANNELS)
        all.addAll(HebeiProvider.CHANNELS)
        all.addAll(ShandongProvider.CHANNELS)
        all.addAll(HubeiProvider.CHANNELS)
        all.addAll(CitytvProvider.TV_CHANNELS)

        val entries = all.map { ch ->
            val (canonical, epg) = normalize(ch.module, ch.name)
            val radio = isRadioChannel(ch, canonical)
            val group = if (radio) radioGroupOf(ch, canonical) else groupOf(ch, canonical)
            val q = qualityOf(ch.module, ch.vodId)
            Entry(
                ch.module, ch.vodId, ch.name, canonical, group, epg, providerOf(ch.group),
                q.width, q.height, q.bitrateKbps, radio,
            )
        }
        return normalizeShortestNames(entries)
    }

    /**
     * 中国视听等源的频道名常带省名、台名或「频道」等前后缀，与后加源的同频道名称不一致；
     * 同组同类型内若中国视听名称包含某个更短的官方名称（前缀或后缀），则归一到该短名，
     * 并对同一规范频道统一取最短显示名（有短取短），避免重复条目。
     */
    private fun normalizeShortestNames(entries: List<Entry>): List<Entry> {
        val out = entries.toMutableList()
        val indicesByBucket = entries.indices.groupBy { entries[it].group to entries[it].isRadio }
        for ((_, indices) in indicesByBucket) {
            val bucket = indices.map { entries[it] }
            val shortNames = bucket.asSequence()
                .filter { it.module != "csst" && it.name.length >= 2 }
                .map { it.name }
                .filter { it !in PROVINCES && it !in GENERIC_NORMALIZED_NAMES }
                .distinct()
                .sortedBy { it.length }
                .toList()
            val aliases = HashMap<String, String>()
            for (e in bucket) {
                if (e.module != "csst") continue
                shortNames.firstOrNull { k ->
                    k.length < e.name.length && (e.name.startsWith(k) || e.name.endsWith(k))
                }?.let { aliases[e.name] = it }
            }
            fun resolve(name: String): String {
                var cur = name
                while (true) {
                    val next = aliases[cur] ?: return cur
                    if (next == cur) return cur
                    cur = next
                }
            }
            val byCanonical = LinkedHashMap<String, MutableList<Int>>()
            for (i in indices) byCanonical.getOrPut(resolve(entries[i].name)) { ArrayList() }.add(i)
            for ((_, groupIndices) in byCanonical) {
                val shortest = groupIndices.minByOrNull { entries[it].name.length }!!.let { entries[it].name }
                for (i in groupIndices) {
                    if (entries[i].name != shortest) out[i] = entries[i].copy(name = shortest)
                }
            }
        }
        return out
    }

    /** 学习强国除卫视/CETV 外的条目为广播，广电云中名称含广播/电台/之声/FM 的为广播 */
    private fun isRadioChannel(ch: TvChannel, name: String): Boolean {
        ch.kind?.let { return it == ChannelKind.RADIO }
        return when (ch.module) {
            "xuexi" -> !(name.contains("卫视") ||
                name.startsWith("CETV") || name.startsWith("中国教育电视台"))
            "ady" -> {
                val raw = ch.name
                val tvStation = raw.contains("广播电视台") || raw.contains("广播电视总台")
                !tvStation && (
                    raw.contains("广播") || raw.contains("电台") ||
                        raw.contains("之声") || raw.contains("FM", ignoreCase = true)
                    )
            }
            else -> false
        }
    }

    private val NATIONAL_RADIO_NAMES = setOf(
        "中国之声", "经济之声", "音乐之声", "经典音乐广播", "台海之声", "神州之声",
        "大湾区之声", "香港之声", "民族之声", "文艺之声", "藏语广播", "维语广播",
        "中国交通广播", "中国乡村之声", "哈语广播", "环球资讯广播珠江地区", "南海之声",
        "国际流行音乐广播", "环球资讯广播", "HIT FM", "老年之声", "英语资讯广播",
    )

    private val RADIO_GROUP_OVERRIDES = mapOf(
        "楚天交通广播" to "湖北",
        "京津冀之声" to "北京",
    )

    /** 广播按 国家台 / 各省分组 */
    private fun radioGroupOf(ch: TvChannel, name: String): String {
        if (name in NATIONAL_RADIO_NAMES) return GROUP_NATIONAL
        RADIO_GROUP_OVERRIDES[name]?.let { return it }
        val region = ch.region
        if (region != null && region in PROVINCES) return region
        return provinceOf(ch.module, name) ?: GROUP_OTHER
    }

    private fun providerOf(raw: String): String =
        if (raw.startsWith("咪咕")) "咪咕" else raw

    private fun normalize(module: String, rawName: String): Pair<String, String?> {
        val raw = rawName.trim().replace('（', '(').replace('）', ')')
        if (raw.isEmpty()) return raw to null

        if (Regex("^CCTV-?5\\+", RegexOption.IGNORE_CASE).containsMatchIn(raw)) {
            return "CCTV-5+ 体育赛事" to "CCTV5+"
        }
        if (Regex("^CCTV-?4K", RegexOption.IGNORE_CASE).containsMatchIn(raw)) {
            return "CCTV-4K 超高清" to "CCTV4K"
        }
        if (Regex("^CCTV-?8K", RegexOption.IGNORE_CASE).containsMatchIn(raw)) {
            return "CCTV-8K 超高清" to "CCTV8K"
        }
        if (raw.startsWith("CCTV", true)) {
            if (raw.contains("风云剧场")) return "CCTV风云剧场" to "风云剧场"
            if (raw.contains("第一剧场")) return "CCTV第一剧场" to "第一剧场"
            if (raw.contains("怀旧剧场")) return "CCTV怀旧剧场" to "怀旧剧场"
        }
        Regex("^CCTV[- ]?(\\d+)", RegexOption.IGNORE_CASE).find(raw)?.let { m ->
            val num = m.groupValues[1].toIntOrNull()
            if (num == 4) {
                if (raw.contains("欧")) return "CCTV-4 中文国际(欧洲)" to "CCTV4欧洲"
                if (raw.contains("美")) return "CCTV-4 中文国际(美洲)" to "CCTV4美洲"
                return "CCTV-4 中文国际" to "CCTV4"
            }
            val base = num?.let { CCTV_NAMES[it] }
            if (base != null) {
                val display = if (num == 16 && raw.contains("4k", true)) "$base 4K" else base
                val epg = if (num == 16) "CCTV16" else "CCTV$num"
                return display to epg
            }
        }
        if (raw.startsWith("CGTN", true)) {
            val rest = raw.substring(4).trim()
            if (rest.isEmpty() || rest == "频道" || rest == "英语") return "CGTN" to "CGTN"
            return when (val s = rest.removeSuffix("频道").trim()) {
                "法语", "法" -> "CGTN 法语" to "CGTN法语"
                "俄语", "俄" -> "CGTN 俄语" to "CGTN俄语"
                "西班牙语", "西语", "西" -> "CGTN 西班牙语" to "CGTN西语"
                "阿拉伯语", "阿语", "阿" -> "CGTN 阿拉伯语" to "CGTN阿语"
                "外语纪录", "外语记录", "纪录", "记录", "DOC" -> "CGTN 纪录" to "CGTN纪录"
                else -> "CGTN $s" to null
            }
        }
        Regex("^CETV[- ]?(\\d+)$", RegexOption.IGNORE_CASE).find(raw)?.let { m ->
            return "中国教育电视台${m.groupValues[1]}" to "中国教育电视台${m.groupValues[1]}"
        }
        Regex("^中国教育电视台CETV[- ]?(\\d+)$", RegexOption.IGNORE_CASE).find(raw)?.let { m ->
            return "中国教育电视台${m.groupValues[1]}" to "中国教育电视台${m.groupValues[1]}"
        }

        var name = (RENAME["$module:$raw"] ?: RENAME[raw] ?: raw)
            .replace(Regex("[·•・・･∙●▪►▸▶►>》»～~|｜/\\\\]+"), "")
            .trim()
        // 中国教育电视台N 不能被通用「电视台」剥离，否则会变成「中国教育N」并错分到「其它」
        if (name.startsWith("中国教育电视台")) return name to name
        name = name.replace("广播电视台", "")
            .replace("电视台", "")
            .trim()
        if (name.endsWith("高清") && !name.contains("CCTV")) name = name.removeSuffix("高清")
        if (name.endsWith("频道") && name !in KEEP_SUFFIX && !name.startsWith("熊猫频道")) {
            name = name.removeSuffix("频道")
        }
        return when {
            name.contains("卫视") -> {
                val epg = when {
                    name == "大湾区卫视(海外版)" -> "大湾区卫视"
                    isWs4k(name) -> ws4kBaseName(name)
                    else -> name
                }
                name to epg
            }
            name.startsWith("中国教育电视台") -> name to name
            name.startsWith("凤凰") -> name to when (name) {
                "凤凰资讯台" -> "凤凰卫视资讯"
                "凤凰中文台" -> "凤凰卫视中文"
                "凤凰香港台" -> "凤凰卫视香港"
                else -> "凤凰卫视中文"
            }
            else -> name to null
        }
    }

    private fun groupOf(ch: TvChannel, name: String): String {
        if (PAID_KEYWORDS.any { name.contains(it) }) return GROUP_PAID
        if (name.startsWith("CCTV") || name.startsWith("CGTN")) return GROUP_CCTV
        if (name.contains("卫视")) return if (isWs4k(name)) GROUP_WS_4K else GROUP_WS
        val region = ch.region?.takeIf { it in PROVINCES }
        if (ch.module == "cbn" || name.startsWith("中国教育电视台")) return GROUP_PUBLIC
        if (EDU_KEYWORDS.any { name.contains(it) }) (region ?: provinceOf(ch.module, name))?.let { return it }
        if (ch.module == "xuexi") return GROUP_OTHER
        if (KID_KEYWORDS.any { name.contains(it) }) return GROUP_KID
        if (DRAMA_KEYWORDS.any { name.contains(it) }) return GROUP_DRAMA
        if (MOVIE_KEYWORDS.any { name.contains(it) }) return GROUP_MOVIE
        val raw = ch.name
        if (ch.module == "ady" && (raw.contains("慢直播") || raw.contains("红绿灯") || raw.contains("FM") ||
                raw.contains("之声") || raw.contains("广播间") || raw.contains("可视化广播") ||
                raw.contains("电台直播"))) return GROUP_OTHER
        if (region != null) return region
        provinceOf(ch.module, name)?.let { return it }
        return GROUP_OTHER
    }

    private fun provinceOf(module: String, name: String): String? {
        when (module) {
            "cztv" -> return "浙江"
            "fjtv" -> return "福建"
            "gdtv" -> return "广东"
            "hn" -> return "湖南"
            "hndj" -> return "河南"
            "jstv" -> return "江苏"
            "jxntv" -> return "江西"
            "qtv" -> return "山东"
            "sztv" -> return "广东"
            "xhnc" -> return "湖南"
            "kankan" -> return "上海"
            "btime" -> return "北京"
            "hlj" -> return "黑龙江"
            "jlntv" -> return "吉林"
            "nmtv" -> return "内蒙古"
            "liaoning", "dalian" -> return "辽宁"
            "chongqing" -> return "重庆"
            "chengdu", "sichuan-cities", "sichuan" -> return "四川"
            "gzstv" -> return "贵州"
            "gansu" -> return "甘肃"
            "yunnan" -> return "云南"
            "shanxi" -> return "山西"
            "shaanxi" -> return "陕西"
            "qinghai" -> return "青海"
            "anhui" -> return "安徽"
            "xinjiang" -> return "新疆"
            "fhx" -> return "香港"
        }
        for ((kw, p) in PROVINCE_KEYWORDS) if (name.contains(kw)) return p
        return null
    }

    private fun moduleRank(module: String): Int =
        MODULE_PRIORITY.indexOf(module).let { if (it < 0) 999 else it }

    private fun cctvRank(name: String): Int {
        if (name.startsWith("CCTV-4K")) return 4000
        if (name.startsWith("CCTV-8K")) return 4100
        if (name.startsWith("CCTV-5+")) return 55
        Regex("^CCTV-(\\d+)").find(name)?.let { m ->
            var r = (m.groupValues[1].toIntOrNull() ?: 99) * 10
            when {
                name.contains("欧洲") -> r += 1
                name.contains("美洲") -> r += 2
                name.contains("4K") -> r += 3
            }
            return r
        }
        if (name.startsWith("CGTN")) return when {
            name == "CGTN" -> 3000
            name.contains("英语") -> 3010
            name.contains("法语") -> 3020
            name.contains("俄语") -> 3030
            name.contains("西班牙") -> 3040
            name.contains("阿拉伯") -> 3050
            name.contains("纪录") -> 3060
            else -> 3090
        }
        return 6000
    }

    private fun publicRank(name: String): Int {
        if (name == "重温经典") return 0
        Regex("^中国教育电视台(\\d+)").find(name)?.let { return 10 + (it.groupValues[1].toIntOrNull() ?: 99) }
        return 1000
    }

    /** 同频道名来源排序：分辨率高优先，其次码率高，最后沿用源优先级 */
    private fun withQualityOrder(primary: Comparator<Entry>): Comparator<Entry> =
        primary
            .thenByDescending { it.height }
            .thenByDescending { it.width }
            .thenByDescending { it.bitrateKbps }
            .thenBy { moduleRank(it.module) }
            .thenBy { it.vodId }

    private fun localLevelRank(group: String, entry: Entry): Int {
        val base = when {
            entry.module == "xhnc" -> 4
            // 吉林新闻综合为吉林市台，名称以省名开头但按市级台排在省台之后
            entry.name == "吉林新闻综合" ||
                entry.module in LOCAL_CITY_MODULES ||
                LOCAL_CITY_KEYWORDS.any { entry.name.contains(it) } -> 2
            entry.name.startsWith(group) || entry.module in LOCAL_PROVINCE_MODULES -> 0
            else -> 4
        }
        return base + if (SHOPPING_KEYWORDS.any { entry.name.contains(it) }) 1 else 0
    }

    private fun sortGroup(group: String, list: List<Entry>): List<Entry> = when (group) {
        GROUP_CCTV -> list.sortedWith(
            withQualityOrder(compareBy<Entry> { cctvRank(it.name) }.thenBy { it.name })
        )
        GROUP_WS -> list.sortedWith(
            withQualityOrder(
                compareBy<Entry> { SATELLITE_RANK[it.name] ?: 999 }.thenBy { it.name }
            )
        )
        GROUP_WS_4K -> list.sortedWith(
            withQualityOrder(
                compareBy<Entry> { SATELLITE_RANK[ws4kBaseName(it.name)] ?: 999 }.thenBy { it.name }
            )
        )
        GROUP_PUBLIC -> list.sortedWith(
            withQualityOrder(
                compareBy<Entry> { publicRank(it.name) }
                    .thenBy { if (it.module == "guangxi") 0 else 1 }
                    .thenBy { it.name }
            )
        )
        else -> list.sortedWith(
            withQualityOrder(
                if (group in PROVINCES) {
                    compareBy<Entry> { localLevelRank(group, it) }.thenBy { it.name }
                } else {
                    compareBy<Entry> { it.name }
                }
            )
        )
    }

    private fun parseGroups(groupsParam: String?): List<String> {
        val raw = groupsParam?.trim().orEmpty()
        if (raw.isEmpty()) return GROUP_ORDER
        val requested = raw.split(',', '，', '|', ' ')
            .map { it.trim() }.filter { it.isNotEmpty() }
            .flatMap {
                when {
                    it.equals("all", true) || it == "全部" -> GROUP_ORDER
                    it == "各省" || it == "省份" || it == "各省省名" || it == "省名" -> PROVINCES
                    else -> listOf(it)
                }
            }
        return if (requested.isEmpty()) GROUP_ORDER else requested.distinct()
    }

    fun channelUrl(baseUrl: String, entry: Entry): String {
        val encoded = URLEncoder.encode(entry.vodId, "UTF-8")
        return "$baseUrl/api/${entry.module}/video?vodId=$encoded"
    }

    fun orderedEntries(): List<Entry> {
        val all = currentEntries()
        val out = ArrayList<Entry>()
        for (group in GROUP_ORDER) out.addAll(sortGroup(group, all.filter { it.group == group }))
        return out
    }

    /** 按类型和分组聚合，同名频道合并为一个条目并保留排序后的来源列表 */
    fun mergedByGroup(kind: ChannelKind = ChannelKind.TV): List<Pair<String, List<MergedChannel>>> {
        val wantRadio = kind == ChannelKind.RADIO
        val order = if (wantRadio) RADIO_GROUP_ORDER else TV_GROUP_ORDER
        val all = currentEntries()
        val out = ArrayList<Pair<String, List<MergedChannel>>>()
        for (group in order) {
            val sorted = sortGroup(group, all.filter { it.group == group && it.isRadio == wantRadio })
            if (sorted.isEmpty()) continue
            val byName = LinkedHashMap<String, MutableList<Entry>>()
            for (e in sorted) byName.getOrPut(e.name) { ArrayList() }.add(e)
            val merged = byName.map { (name, sources) -> MergedChannel(name, group, sources, wantRadio) }
            out.add(group to merged)
        }
        return out
    }

    /** 生成 m3u：groups 可指定分组顺序，默认按 央视/卫视/全国公共/数字付费/各省/电影/电视剧/少儿/其它 */
    fun buildM3u(baseUrl: String, groupsParam: String?): String {
        val sb = StringBuilder("#EXTM3U\n")
        val all = currentEntries()
        for (group in parseGroups(groupsParam)) {
            for (e in sortGroup(group, all.filter { it.group == group })) {
                val epg = e.epgId
                val tvgId = epg ?: "${e.module}-${e.vodId}"
                sb.append("#EXTINF:-1 tvg-id=\"").append(escapeAttr(tvgId))
                    .append("\" tvg-name=\"").append(escapeAttr(e.name)).append('"')
                if (epg != null) {
                    sb.append(" tvg-logo=\"").append(escapeAttr(
                        LOGO_BASE + URLEncoder.encode(epg, "UTF-8").replace("+", "%20")
                    )).append('"')
                }
                sb.append(" group-title=\"").append(escapeAttr(group)).append('"')
                    .append(" provider=\"").append(escapeAttr(e.providerGroup)).append("\",")
                    .append(e.name).append('\n').append(channelUrl(baseUrl, e)).append('\n')
            }
        }
        return sb.toString()
    }

    private fun escapeAttr(s: String): String =
        s.replace("&", "&amp;").replace("\"", "&quot;").replace("<", "&lt;").replace(">", "&gt;")

    fun channelsJson(baseUrl: String): String {
        val arr = JSONArray()
        for (e in orderedEntries()) {
            arr.put(JSONObject().apply {
                put("module", e.module)
                put("vodId", e.vodId)
                put("name", e.name)
                put("rawName", e.rawName)
                put("group", e.group)
                put("providerGroup", e.providerGroup)
                put("provider", e.providerGroup)
                put("epgId", e.epgId ?: JSONObject.NULL)
                put("url", channelUrl(baseUrl, e))
            })
        }
        return arr.toString()
    }
}
