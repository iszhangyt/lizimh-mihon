package eu.kanade.tachiyomi.extension.zh.lizimh

import keiyoushi.source.model.SChapter
import keiyoushi.source.model.SManga
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

@Serializable
internal class ComicDto(
    val id: Long,
    val name: String,
    private val alias: String? = null,
    private val author: String? = null,
    private val tags: String? = null,
    private val content: String? = null,
    @SerialName("picY")
    private val coverPortrait: String? = null,
    @SerialName("picX")
    private val coverLandscape: String? = null,
    private val isend: Int? = null,
    private val hits: Long? = null,
    private val score: Double? = null,
    @SerialName("class")
    private val classId: Int? = null,
) {
    fun toSManga(resolveImage: (String?) -> String?): SManga = buildSManga(
        id = id,
        name = name,
        alias = alias,
        author = author,
        tags = tags,
        content = content,
        cover = coverPortrait?.takeIf(String::isNotBlank) ?: coverLandscape,
        isend = isend,
        hits = hits,
        score = score,
        classId = classId,
        resolveImage = resolveImage,
    )
}

@Serializable
internal class DetailDto(
    val id: Long,
    val name: String,
    private val alias: String? = null,
    private val author: String? = null,
    private val tags: String? = null,
    private val content: String? = null,
    @SerialName("picY")
    private val coverPortrait: String? = null,
    @SerialName("picX")
    private val coverLandscape: String? = null,
    private val isend: Int? = null,
    private val hits: Long? = null,
    private val score: Double? = null,
    @SerialName("class")
    private val classId: Int? = null,
    @SerialName("more_comics")
    val moreComics: List<ComicDto> = emptyList(),
    val chapters: List<ChapterDto> = emptyList(),
) {
    fun toSManga(resolveImage: (String?) -> String?): SManga = buildSManga(
        id = id,
        name = name,
        alias = alias,
        author = author,
        tags = tags,
        content = content,
        cover = coverPortrait?.takeIf(String::isNotBlank) ?: coverLandscape,
        isend = isend,
        hits = hits,
        score = score,
        classId = classId,
        resolveImage = resolveImage,
    )
}

@Serializable
internal class ChapterDto(
    val id: Long,
    val name: String,
    val type: Int = 1,
    private val cover: String? = null,
    val order: Int = 0,
    @SerialName("created_at")
    private val createdAt: JsonElement? = null,
) {
    fun toSChapter(
        resolveImage: (String?) -> String?,
        parseDate: (JsonElement?) -> Long,
    ): SChapter {
        val parsedNumber = parseChapterNumber(name)
        val parsedVolume = if (type == 3) parseVolumeNumber(name) else null
        // order 仅反映服务端在各章节类型内的排序序号，不代表真实话数，仅保存至 memo 用于列表排序
        val chapterOrder = order.takeIf { it > 0 }
            ?: parsedVolume
            ?: parsedNumber?.toInt()?.takeIf { it > 0 }
            ?: 0
        return SChapter(
            url = id.toString(),
            name = name,
            volume = parsedVolume,
            // 单话从章节名解析真实话数（解析不到则留 NaN）；番外与单行本不设章节号以避免与单话冲突
            number = when {
                type != 1 -> null
                parsedNumber != null -> parsedNumber
                else -> Double.NaN
            },
            dateUpload = parseDate(createdAt),
            scanlators = listOf(
                when (type) {
                    2 -> "番外"
                    3 -> "单行本"
                    else -> "单话"
                },
            ),
            thumbnail = resolveImage(cover)?.let { SChapter.Thumbnail(it, 0.75) },
            memo = buildJsonObject {
                put("cover", cover.orEmpty())
                put("order", chapterOrder)
            },
        )
    }
}

@Serializable
internal class RankDataDto(
    @SerialName("rank_list")
    val groups: List<RankGroupDto> = emptyList(),
)

@Serializable
internal class RankGroupDto(
    @SerialName("comic_list")
    val comics: List<ComicDto> = emptyList(),
)

@Serializable
internal class CategoryDataDto(
    @SerialName("category_list")
    val comics: List<ComicDto> = emptyList(),
)

@Serializable
internal class SearchDataDto(
    @SerialName("search_full")
    val comics: List<ComicDto> = emptyList(),
)

@Serializable
internal class ChapterPagesDto(
    val pics: List<String> = emptyList(),
)

@Serializable
internal class AdProgressDto(
    @SerialName("cooldown_until")
    val cooldownUntil: Long = 0,
    @SerialName("remaining_count")
    val remainingCount: Int = 0,
    @SerialName("remaining_seconds")
    val remainingSeconds: Long = 0,
)

@Serializable
internal class LoginRequestDto(
    val email: String,
    val pwd: String,
)

private fun buildSManga(
    id: Long,
    name: String,
    alias: String?,
    author: String?,
    tags: String?,
    content: String?,
    cover: String?,
    isend: Int?,
    hits: Long?,
    score: Double?,
    classId: Int?,
    resolveImage: (String?) -> String?,
): SManga = SManga(
    url = id.toString(),
    title = name,
    altTitles = alias.splitCsv().filter { it != name },
    thumbnailUrl = resolveImage(cover),
    author = author?.takeIf(String::isNotBlank),
    status = when (isend) {
        1 -> SManga.Status.ONGOING
        2 -> SManga.Status.COMPLETED
        else -> SManga.Status.UNKNOWN
    },
    rating = score?.takeIf { it > 0.0 }?.let { SManga.Rating.of(it, 10.0) },
    description = content?.takeIf(String::isNotBlank),
    genres = buildList {
        CLASS_NAMES[classId]?.let(::add)
        tags.splitCsv().filter { it != "[]" }.forEach(::add)
    }.distinct(),
    stats = SManga.Stats(views = hits),
)

private fun String?.splitCsv(): List<String> = this?.split(',')
    ?.map(String::trim)
    ?.filter(String::isNotEmpty)
    .orEmpty()

internal fun parseChapterNumber(name: String): Double? {
    val text = name.trim()
    if (text.isEmpty()) return null
    CHAPTER_DASH_REGEX.find(text)?.let { dashMatch ->
        val major = dashMatch.groupValues[1]
        val minor = dashMatch.groupValues[2]
        val combined = "$major.$minor".toDoubleOrNull()
        if (combined != null && combined.isFinite() && combined >= 0.0) return combined
    }
    val match = CHAPTER_DI_REGEX.find(text)
        ?: CHAPTER_SUFFIX_REGEX.find(text)
        ?: CHAPTER_EN_REGEX.find(text)
        ?: CHAPTER_LEADING_NUM_REGEX.find(text)
    val value = match?.groupValues?.getOrNull(1)?.toDoubleOrNull() ?: return null
    return value.takeIf { it.isFinite() && it >= 0.0 }
}

internal fun parseVolumeNumber(name: String): Int? = VOLUME_REGEX.find(name.trim())
    ?.groupValues
    ?.getOrNull(1)
    ?.toIntOrNull()
    ?.takeIf { it > 0 }

// 匹配「第14-2话」「14-2话」等连字符分话格式，转换为小数话数 14.2
private val CHAPTER_DASH_REGEX = Regex("""(?:第\s*)?(\d+)\s*[-_]\s*(\d+)\s*[话話回集章]""")

// 匹配「第01话」「【第1话】」「第14.2话」「第679回」「第00话前传」等格式
private val CHAPTER_DI_REGEX = Regex("""第\s*(\d+(?:\.\d+)?)\s*(?:[话話回集章幕]|$)""")

// 匹配无「第」前缀但带话/回/集/章后缀，如「机翻01话」「05话」「14.2回」
private val CHAPTER_SUFFIX_REGEX = Regex("""(?<![\d.\-_])(\d+(?:\.\d+)?)\s*[话話回集章]""")

// 匹配英文或符号章节标记，如「Ch.12.5」「EP 04」「#15」
private val CHAPTER_EN_REGEX = Regex("""(?:ch(?:apter)?|ep(?:isode)?|#)\.?\s*(\d+(?:\.\d+)?)""", RegexOption.IGNORE_CASE)

// 匹配纯数字或开头数字加空白/标点分隔标题，如「1」「001 神的惩罚」「1186 标题」（排除「4000年后」「10周年」「1-2」等粘连情况）
private val CHAPTER_LEADING_NUM_REGEX = Regex("""^[\s【\[（(]*(\d+(?:\.\d+)?)(?=\s*$|[\s—:：·、】\])）]|-(?!\d))""")

// 匹配单行本卷号，如「第01卷」「第113卷」「3卷」
private val VOLUME_REGEX = Regex("""(?:第\s*)?(\d+)\s*[卷冊册]""")

internal val CLASS_NAMES = mapOf(
    1 to "国漫",
    2 to "日漫",
    3 to "韩漫",
    4 to "美漫",
    5 to "精选推荐",
)
