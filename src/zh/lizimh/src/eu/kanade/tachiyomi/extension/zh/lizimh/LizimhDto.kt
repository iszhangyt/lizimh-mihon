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
        val chapterOrder = order.takeIf { it > 0 }
            ?: ORDER_REGEX.find(name)?.groupValues?.get(1)?.toIntOrNull()
            ?: 0
        return SChapter(
            url = id.toString(),
            name = name,
            volume = if (type == 3 && chapterOrder > 0) chapterOrder else null,
            // 单话保留章节序号，番外与单行本不设章节号以避免序号冲突
            number = when {
                type != 1 -> null
                chapterOrder > 0 -> chapterOrder.toDouble()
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

private val ORDER_REGEX = Regex("""第\s*(\d+)\s*[话話卷]""")

internal val CLASS_NAMES = mapOf(
    1 to "国漫",
    2 to "日漫",
    3 to "韩漫",
    4 to "美漫",
    5 to "精选推荐",
)
