package eu.kanade.tachiyomi.extension.zh.lizimh

import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList

internal fun buildLizimhFilterList(tags: List<String>): FilterList = FilterList(
    Filter.Header("输入关键词时按关键词搜索；留空时按下方条件筛选浏览"),
    BrowseFilter(),
    StatusFilter(),
    TagFilter(tags.ifEmpty { FALLBACK_TAGS }),
)

internal class BrowseFilter :
    Filter.Select<String>(
        "分类 / 浏览",
        arrayOf("全部（最新更新）", "热门排行", "国漫", "日漫", "韩漫", "美漫", "精选推荐"),
        0,
    ) {
    val isPopular: Boolean get() = state == 1

    val classId: String?
        get() = when (state) {
            2 -> "1"
            3 -> "2"
            4 -> "3"
            5 -> "4"
            6 -> "5"
            else -> null
        }
}

internal class StatusFilter :
    Filter.Select<String>(
        "状态",
        arrayOf("全部", "连载中", "已完结"),
        0,
    ) {
    // 接口实测定义：0 = 全部，1 = 连载中，2 = 已完结
    val isEndValue: String?
        get() = when (state) {
            1 -> "1"
            2 -> "2"
            else -> null
        }
}

internal class TagFilter(tags: List<String>) :
    Filter.Select<String>(
        "题材",
        arrayOf("全部") + tags.toTypedArray(),
        0,
    ) {
    private val options = listOf<String?>(null) + tags

    val selectedTag: String? get() = options.getOrNull(state)
}

// 来自 /app/api/configv3 的 category_tabs，作为离线兜底题材列表
internal val FALLBACK_TAGS = listOf(
    "热血", "格斗", "武侠", "魔幻", "魔法", "冒险", "爱情", "搞笑", "校园", "科幻",
    "后宫", "励志", "职场", "美食", "社会", "黑道", "战争", "历史", "悬疑", "竞技",
    "体育", "恐怖", "推理", "生活", "伪娘", "治愈", "神鬼", "四格", "百合", "耽美",
    "舞蹈", "侦探", "宅男", "音乐", "萌系", "古风", "恋爱", "都市", "穿越", "游戏",
    "其他", "日常", "腹黑", "仙侠", "修仙", "纯爱", "唯美", "青春", "彩虹", "权谋",
    "宅斗", "装逼", "浪漫", "偶像", "大女主", "复仇", "虐心", "灵异", "逆袭", "妖怪",
    "架空", "动作", "宫斗", "脑洞", "战斗", "怪物", "系统", "智斗", "机甲", "高甜",
    "异能", "末日", "奇幻", "正能量", "宫廷", "亲情", "剧情", "轻小说", "暗黑", "长条",
    "玄幻", "霸总", "其它", "节操", "欧风", "女神", "转生", "异形", "反套路", "重生",
    "性转",
)
