package eu.kanade.tachiyomi.extension.zh.lizimh

import android.text.InputType
import android.util.Base64
import androidx.preference.EditTextPreference
import androidx.preference.ListPreference
import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat
import eu.kanade.tachiyomi.source.ConfigurableSource
import eu.kanade.tachiyomi.source.model.FilterList
import keiyoushi.annotation.Source
import keiyoushi.network.Fetch
import keiyoushi.network.call
import keiyoushi.source.KeiSource
import keiyoushi.source.model.MangasPage
import keiyoushi.source.model.Page
import keiyoushi.source.model.SChapter
import keiyoushi.source.model.SManga
import keiyoushi.source.model.SMangaUpdate
import keiyoushi.utils.aesDecrypt
import keiyoushi.utils.aesEcb
import keiyoushi.utils.firstInstanceOrNull
import keiyoushi.utils.getPreferencesLazy
import keiyoushi.utils.intOrNull
import keiyoushi.utils.jsonInstance
import keiyoushi.utils.md5
import keiyoushi.utils.parseAs
import keiyoushi.utils.stringOrNull
import keiyoushi.utils.toJsonRequestBody
import keiyoushi.utils.tryParse
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import java.io.IOException
import kotlin.random.Random
import kotlin.time.Clock
import kotlin.time.Instant

@Source
abstract class Lizimh :
    KeiSource(),
    ConfigurableSource {

    private val preferences by getPreferencesLazy()

    // 当前生效的接口入口与运行时发现状态
    @Volatile
    private var activeApiBase: String = DEFAULT_API

    @Volatile
    private var lastObservedCustomApi: String? = null

    @Volatile
    private var lastDiscoveryAt: Long = 0L

    // 图片域名均由 /app/api/configv3 下发，以下常量仅在首次拉取前作兜底
    @Volatile
    private var plainImageHost: String = DEFAULT_PLAIN_IMAGE_HOST

    @Volatile
    private var jpObfuscatedHost: String = DEFAULT_JP_OBFUSCATED_HOST

    @Volatile
    private var jpPlainImageHost: String = DEFAULT_JP_PLAIN_IMAGE_HOST

    @Volatile
    private var cfImageHost: String = DEFAULT_CF_IMAGE_HOST

    @Volatile
    private var imageHosts: Set<String> = BUILTIN_IMAGE_HOSTS

    @Volatile
    private var imageHostsLoaded: Boolean = false

    @Volatile
    private var imageHostsSynced: Boolean = false

    @Volatile
    private var lastConfigAttemptAt: Long = 0L

    private val discoveryMutex = Mutex()
    private val configMutex = Mutex()

    override val supportsFilterFetching = true

    override val supportsRelatedMangas = true

    override val imageFetch: Fetch = Fetch.NONE

    override fun getHomeUrl(): String = HOME_PAGE

    override fun getMangaUrl(manga: SManga): String = HOME_PAGE

    override fun getChapterUrl(chapter: SChapter): String = HOME_PAGE

    override fun Headers.Builder.configureHeaders(): Headers.Builder = apply {
        set("User-Agent", API_USER_AGENT)
        removeAll("Referer")
    }

    override fun OkHttpClient.Builder.configureClient(): OkHttpClient.Builder = apply {
        addInterceptor(ImageRequestHeaderInterceptor())
        addInterceptor(ImageDecodeInterceptor())
    }

    // 应用启动时通过加密 DNS TXT 记录自动发现最新可用的接口域名
    override suspend fun fetchBaseUrls(client: OkHttpClient): List<String> {
        val discovered = discoverApiBases(client)
        if (discovered.isNotEmpty()) {
            activeApiBase = discovered.first()
        }
        return discovered
    }

    override suspend fun fetchFilterData(): JsonElement {
        val data = apiCall("/app/api/configv3", configParams())
        applyRemoteConfig(data)
        return data
    }

    override fun getFilterList(data: JsonElement?): FilterList {
        val tags = runCatching {
            data?.jsonObject?.get("cfg_general")?.jsonObject?.get("category_tabs")?.jsonArray
                ?.mapNotNull { it.jsonPrimitive.contentOrNull }
                ?.map(String::trim)
                ?.filter(String::isNotEmpty)
                ?.distinct()
        }.getOrNull().orEmpty()
        return buildLizimhFilterList(tags)
    }

    override suspend fun getPopularMangaList(page: Int): MangasPage {
        if (page > 1) return MangasPage(emptyList(), false)
        ensureImageHosts()
        return MangasPage(popularComics(), false)
    }

    override suspend fun getLatestMangaList(page: Int): MangasPage = categoryPage(page, null, null, null)

    override suspend fun getSearchMangaList(page: Int, query: String, filters: FilterList): MangasPage {
        val keyword = query.trim()
        if (keyword.isNotEmpty()) {
            if (page > 1) return MangasPage(emptyList(), false)
            ensureImageHosts()
            val data = apiCall("/app/api/search/full", listOf("q" to keyword)).parseAs<SearchDataDto>()
            return MangasPage(data.comics.map { it.toSManga(::resolveImageUrl) }, false)
        }

        val browse = filters.firstInstanceOrNull<BrowseFilter>()
        if (browse?.isPopular == true) {
            if (page > 1) return MangasPage(emptyList(), false)
            ensureImageHosts()
            return MangasPage(popularComics(), false)
        }

        val status = filters.firstInstanceOrNull<StatusFilter>()?.isEndValue
        val tag = filters.firstInstanceOrNull<TagFilter>()?.selectedTag
        return categoryPage(page, browse?.classId, status, tag)
    }

    override suspend fun getMangaByUrl(url: HttpUrl): SManga? {
        val knownHosts = buildSet {
            add("lizimh.com")
            add("www.lizimh.com")
            DEFAULT_API.toHttpUrlOrNull()?.host?.let(::add)
            BACKUP_API.toHttpUrlOrNull()?.host?.let(::add)
            baseUrl.toHttpUrlOrNull()?.host?.let(::add)
            activeApiBase.toHttpUrlOrNull()?.host?.let(::add)
        }
        if (url.host !in knownHosts) return null
        val id = url.queryParameter("id")
            ?: url.queryParameter("comic_id")
            ?: url.pathSegments.lastOrNull { it.isNotEmpty() && it.all(Char::isDigit) }
            ?: return null
        val manga = SManga(url = id, title = "")
        return getMangaUpdate(manga, emptyList(), fetchDetails = true, fetchChapters = false).manga()
    }

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate {
        ensureImageHosts()
        val detail = apiCall("/app/api/v2/detail/${manga.url}").parseAs<DetailDto>()
        val chapterMode = preferences.getString(PREF_CHAPTER_MODE, PREF_CHAPTER_MODE_CHAPTER)
            ?: PREF_CHAPTER_MODE_CHAPTER
        val filtered = when (chapterMode) {
            PREF_CHAPTER_MODE_ALL -> detail.chapters
            PREF_CHAPTER_MODE_VOLUME -> detail.chapters.filter { it.type != 1 }
            else -> detail.chapters.filter { it.type != 3 }
        }.ifEmpty { detail.chapters }

        val mapped = filtered.map { chapter ->
            chapter.type to chapter.toSChapter(::resolveImageUrl, ::parseChapterDate)
        }
        // 按章节类型分组排序（单话 -> 番外 -> 单行本），避免单行本/番外的序号穿插到单话中间
        val typePriority = mapOf(1 to 0, 2 to 1, 3 to 2)
        val ordered = mapped.groupBy { it.first }
            .entries
            .sortedBy { typePriority[it.key] ?: Int.MAX_VALUE }
            .flatMap { (_, group) ->
                val list = group.map { it.second }
                val hasOrder = list.any { (it.memo["order"]?.intOrNull ?: 0) > 0 }
                if (hasOrder) {
                    list.sortedByDescending { it.memo["order"]?.intOrNull ?: 0 }
                } else {
                    list.asReversed()
                }
            }
        return SMangaUpdate(detail.toSManga(::resolveImageUrl), ordered)
    }

    override suspend fun getRelatedMangaList(manga: SManga): List<SManga> {
        ensureImageHosts()
        val detail = apiCall("/app/api/v2/detail/${manga.url}").parseAs<DetailDto>()
        return detail.moreComics.map { it.toSManga(::resolveImageUrl) }
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        ensureImageHosts()
        val chapterId = chapter.url
        val cover = chapter.memo["cover"]?.stringOrNull.orEmpty()
        val parsedCover = parseImageValue(cover)
        val isLegacy = !parsedCover.jp &&
            parsedCover.absolute == null &&
            LEGACY_PATH_REGEX.matches(parsedCover.path)

        var token: String? = null
        var officialError: Throwable? = null
        try {
            token = ensureToken(forceRefresh = false)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            officialError = e
        }

        if (token != null) {
            try {
                return officialPages(chapterId, token)
            } catch (e: CancellationException) {
                throw e
            } catch (e: ApiAuthException) {
                officialError = e
                clearCachedToken()
                if (hasCredentials()) {
                    try {
                        val refreshed = ensureToken(forceRefresh = true)
                        if (refreshed != null) return officialPages(chapterId, refreshed)
                    } catch (retry: CancellationException) {
                        throw retry
                    } catch (retry: Exception) {
                        officialError = retry
                    }
                }
            } catch (e: Exception) {
                officialError = e
            }
        }

        if (!isLegacy) {
            val reason = officialError?.message?.takeIf(String::isNotBlank)
            throw IOException(
                "该章节使用新版图片清单，需在扩展设置中填写栗子漫画账号登录。" +
                    (reason?.let { "失败原因：$it。" } ?: "") +
                    "若提示阅读时长不足，请开启自动领取广告奖励或在官方 App 中解锁。",
            )
        }

        val match = LEGACY_PATH_REGEX.matchEntire(parsedCover.path)
            ?: throw IOException("该章节缺少可用于游客探测的封面目录信息，请登录官方账号后重试")
        val probedPages = probeLegacyPages(match.groupValues[1], match.groupValues[3])
        if (probedPages.isNotEmpty()) {
            return probedPages.mapIndexed { index, url -> Page(index, imageUrl = url) }
        }

        val reason = officialError?.message?.takeIf(String::isNotBlank)
        throw IOException(
            "旧格式章节游客探测失败，图床可能暂时不可用或章节已下架。" +
                (reason?.let { "官方接口错误：$it" } ?: "请稍后重试或登录官方账号阅读。"),
        )
    }

    override fun getImageRequest(page: Page): Request {
        val url = checkNotNull(page.imageUrl) { "图片地址为空" }
        return Request.Builder()
            .url(url)
            .header("User-Agent", IMAGE_USER_AGENT)
            .header("Referer", IMAGE_REFERER)
            .build()
    }

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        // KSP 会自动在此之前插入 Keiyoushi 原生的「自定义域名」配置项
        ListPreference(screen.context).apply {
            key = PREF_MIRROR
            title = "镜像站点"
            entries = arrayOf(
                "自动选择（主站 / 自定义优先，失败切换备用）",
                "主站：mh.lizimh.net",
                "备用站：cdn.xn--49sp21ev1t.com",
            )
            entryValues = arrayOf(PREF_MIRROR_AUTO, PREF_MIRROR_PRIMARY, PREF_MIRROR_BACKUP)
            summary = "%s"
            setDefaultValue(PREF_MIRROR_AUTO)
            setOnPreferenceChangeListener { _, newValue ->
                activeApiBase = when (newValue) {
                    PREF_MIRROR_BACKUP -> BACKUP_API
                    PREF_MIRROR_PRIMARY -> DEFAULT_API
                    else -> configuredCustomApi() ?: DEFAULT_API
                }
                lastDiscoveryAt = 0L
                true
            }
        }.let(screen::addPreference)

        EditTextPreference(screen.context).apply {
            key = PREF_EMAIL
            title = "用户名（邮箱）"
            summary = "新版 \$jp\$ 章节需要登录；旧格式章节支持免登录探测阅读"
            setDefaultValue("")
            setOnPreferenceChangeListener { _, _ ->
                clearCachedToken()
                true
            }
        }.let(screen::addPreference)

        EditTextPreference(screen.context).apply {
            key = PREF_PASSWORD
            title = "密码"
            summary = "仅保存在本机扩展设置中，登录时直接发送至栗子官方 HTTPS 接口"
            setDefaultValue("")
            setOnBindEditTextListener {
                it.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            }
            setOnPreferenceChangeListener { _, _ ->
                clearCachedToken()
                true
            }
        }.let(screen::addPreference)

        EditTextPreference(screen.context).apply {
            key = PREF_TOKEN
            title = "官方凭证 authorization（选填）"
            summary = "已有官方 JWT 时可直接填写（优先于账号密码）；留空则由账号密码自动登录维护"
            setDefaultValue("")
            setOnBindEditTextListener {
                it.inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            }
        }.let(screen::addPreference)

        SwitchPreferenceCompat(screen.context).apply {
            key = PREF_AUTO_AD_UNLOCK
            title = "阅读时长不足时自动领取广告奖励"
            summary = "开启后遇到阅读时长不足提示会自动登记官方广告奖励并重试；每日次数与冷却受服务端限制"
            setDefaultValue(true)
        }.let(screen::addPreference)

        ListPreference(screen.context).apply {
            key = PREF_IMAGE_HOST
            title = "图片线路"
            summary = "%s"
            entries = arrayOf(
                "自动（\$jp\$ 走 t2 主力线路并本地无损解码）",
                "\$jp\$ 走 fmimg 明文直连（备用）",
                "强制全部走普通图片域名（排障用）",
            )
            entryValues = arrayOf(PREF_IMAGE_AUTO, PREF_IMAGE_FMIMG, PREF_IMAGE_MEDIA)
            setDefaultValue(PREF_IMAGE_AUTO)
        }.let(screen::addPreference)

        ListPreference(screen.context).apply {
            key = PREF_CHAPTER_MODE
            title = "章节列表显示"
            summary = "%s"
            entries = arrayOf(
                "单话 + 番外（无单话时显示全部）",
                "全部（单话 + 番外 + 单行本）",
                "单行本 + 番外",
            )
            entryValues = arrayOf(
                PREF_CHAPTER_MODE_CHAPTER,
                PREF_CHAPTER_MODE_ALL,
                PREF_CHAPTER_MODE_VOLUME,
            )
            setDefaultValue(PREF_CHAPTER_MODE_CHAPTER)
        }.let(screen::addPreference)
    }

    private suspend fun popularComics(): List<SManga> {
        val data = apiCall("/app/api/rank/list").parseAs<RankDataDto>()
        return data.groups.asSequence()
            .flatMap { it.comics.asSequence() }
            .distinctBy { it.id }
            .map { it.toSManga(::resolveImageUrl) }
            .toList()
    }

    private suspend fun categoryPage(
        page: Int,
        classId: String?,
        status: String?,
        tag: String?,
    ): MangasPage {
        ensureImageHosts()
        val params = buildList {
            add("page" to page.coerceAtLeast(1).toString())
            classId?.let { add("class" to it) }
            status?.let { add("isend" to it) }
            tag?.let { add("tag" to it) }
        }
        val data = apiCall("/app/api/category/list", params).parseAs<CategoryDataDto>()
        val comics = data.comics.map { it.toSManga(::resolveImageUrl) }
        return MangasPage(comics, comics.size >= PAGE_SIZE)
    }

    private suspend fun officialPages(chapterId: String, token: String): List<Page> {
        val data = try {
            apiCall("/app/api/chapter/v3/$chapterId", token = token).parseAs<ChapterPagesDto>()
        } catch (e: ApiBusinessException) {
            val autoUnlock = preferences.getBoolean(PREF_AUTO_AD_UNLOCK, true)
            if (!autoUnlock || !isReadingTimeError(e)) throw e
            val unlockError = autoUnlockReading(token)
            if (unlockError != null) {
                throw ApiBusinessException("${e.message}（自动领取广告奖励未成功：$unlockError）")
            }
            apiCall("/app/api/chapter/v3/$chapterId", token = token).parseAs<ChapterPagesDto>()
        }
        val pages = data.pics.mapNotNull(::resolveImageUrl).filter(String::isNotBlank)
        if (pages.isEmpty()) {
            throw ApiBusinessException("官方接口未返回图片清单，该章节可能需要 VIP 或尚未解锁")
        }
        return pages.mapIndexed { index, url -> Page(index, imageUrl = url) }
    }

    private fun isReadingTimeError(error: ApiBusinessException): Boolean {
        val message = error.message.orEmpty()
        return "阅读时间" in message || "阅读时长" in message || "观看广告" in message
    }

    // 返回 null 表示解锁成功，返回非空字符串表示具体失败原因
    private suspend fun autoUnlockReading(token: String): String? {
        val progress = runCatching {
            apiCall("/app/api/ad/reward/progress", token = token).parseAs<AdProgressDto>()
        }.getOrNull() ?: return "查询广告奖励进度失败"
        if (progress.remainingSeconds > 0L) return null
        if (progress.remainingCount <= 0) return "今日广告奖励次数已用完"

        val waitSeconds = progress.cooldownUntil - Clock.System.now().epochSeconds
        if (waitSeconds > 0L) {
            if (waitSeconds > MAX_AD_CLAIM_WAIT_SECONDS) {
                return "奖励冷却中，还需等待 $waitSeconds 秒"
            }
            delay((waitSeconds + 1L) * 1000L)
        }

        val nonce = Random.nextBytes(16).toHexString()
        val rand = Random.nextInt(10_000_000, 100_000_000)
        val nowMs = Clock.System.now().toEpochMilliseconds()
        val transId = "${nonce}_${rand}_$nowMs"
        if (!claimAdReward(transId, token)) return "提交广告奖励登记失败"

        repeat(5) { attempt ->
            val latest = runCatching {
                apiCall("/app/api/ad/reward/progress", token = token).parseAs<AdProgressDto>()
            }.getOrNull()
            if (latest != null && latest.remainingSeconds > 0L) return null
            if (attempt < 4) delay(500L)
        }
        return "奖励未到账，请稍后重试"
    }

    private suspend fun claimAdReward(transId: String, token: String): Boolean {
        for (base in preferredApiBases()) {
            try {
                val request = buildApiRequest(
                    base = base,
                    path = "/app/api/ad/reward/query",
                    params = listOf("transId" to transId),
                    token = token,
                )
                val claimed = client.call(request, ensureSuccess = false).use { response ->
                    if (!response.isSuccessful) {
                        false
                    } else {
                        val root = runCatching {
                            jsonInstance.parseToJsonElement(response.body.string()).jsonObject
                        }.getOrNull()
                        val code = root?.get("code")?.intOrNull
                        code == 200 || code == 201
                    }
                }
                if (claimed) {
                    activeApiBase = base
                    return true
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // 继续尝试下一个候选入口
            }
        }
        return false
    }

    private suspend fun ensureToken(forceRefresh: Boolean): String? {
        val manual = normalizeToken(preferences.getString(PREF_TOKEN, "").orEmpty())
        if (manual.isNotEmpty() && (!forceRefresh || !hasCredentials())) return manual

        val email = preferences.getString(PREF_EMAIL, "").orEmpty().trim()
        val password = preferences.getString(PREF_PASSWORD, "").orEmpty()
        if (email.isEmpty() || password.isEmpty()) return null

        if (!forceRefresh) {
            val cached = normalizeToken(preferences.getString(PREF_CACHED_TOKEN, "").orEmpty())
            val cachedEmail = preferences.getString(PREF_CACHED_EMAIL, "").orEmpty()
            if (cached.isNotEmpty() && cachedEmail == email) return cached
        }

        val token = login(email, password)
        preferences.edit().apply {
            putString(PREF_CACHED_TOKEN, token)
            putString(PREF_CACHED_EMAIL, email)
            // 若用户此前手动填写了过期凭证且配置了账号密码，一并更新避免下次重复 401
            if (manual.isNotEmpty()) {
                putString(PREF_TOKEN, token)
            }
        }.apply()
        return token
    }

    private fun clearCachedToken() {
        preferences.edit()
            .remove(PREF_CACHED_TOKEN)
            .remove(PREF_CACHED_EMAIL)
            .apply()
    }

    private fun hasCredentials(): Boolean = !preferences.getString(PREF_EMAIL, "").isNullOrBlank() &&
        !preferences.getString(PREF_PASSWORD, "").isNullOrEmpty()

    private fun normalizeToken(value: String): String = value.trim()
        .replace(TOKEN_PREFIX_REGEX, "")
        .trim()

    private fun configuredCustomApi(): String? {
        val normalized = baseUrl.trim().trimEnd('/')
        val parsed = normalized.toHttpUrlOrNull() ?: return null
        if (parsed.scheme != "https" && parsed.scheme != "http") return null
        return normalized
    }

    private fun preferredApiBases(): List<String> {
        val mirror = preferences.getString(PREF_MIRROR, PREF_MIRROR_AUTO) ?: PREF_MIRROR_AUTO
        val custom = configuredCustomApi()
        // 当用户主动修改了「自定义域名」时，立即刷新 activeApiBase 使其生效，
        // 平时则优先沿用上次容灾切出的健康 activeApiBase，避免每次请求重复等待失效主站超时
        if (custom != null && custom != lastObservedCustomApi) {
            lastObservedCustomApi = custom
            if (mirror == PREF_MIRROR_AUTO) {
                activeApiBase = custom
            }
        }
        val ordered = when (mirror) {
            PREF_MIRROR_PRIMARY -> listOfNotNull(DEFAULT_API, BACKUP_API, custom)
            PREF_MIRROR_BACKUP -> listOfNotNull(BACKUP_API, DEFAULT_API, custom)
            else -> listOfNotNull(activeApiBase, custom, DEFAULT_API, BACKUP_API)
        }
        return ordered.distinct()
    }

    private suspend fun login(email: String, password: String): String {
        var candidates = preferredApiBases()
        var index = 0
        var lastError: IOException? = null
        var discoveryTried = false

        while (true) {
            if (index >= candidates.size) {
                if (!discoveryTried) {
                    discoveryTried = true
                    val recovered = discoverApiWithCooldown()
                    if (recovered != null && recovered !in candidates) {
                        candidates = candidates + recovered
                        continue
                    }
                }
                throw IOException(
                    "栗子漫画登录失败：${lastError?.message ?: lastError?.javaClass?.simpleName}",
                    lastError,
                )
            }

            val base = candidates[index++]
            try {
                val request = buildApiRequest(
                    base = base,
                    path = "/app/api/user/login",
                    params = emptyList(),
                    token = null,
                    postBody = LoginRequestDto(email, password).toJsonRequestBody(),
                )
                client.call(request, ensureSuccess = false).use { response ->
                    val body = response.body.string()
                    val root = runCatching { jsonInstance.parseToJsonElement(body).jsonObject }.getOrNull()
                    val message = root?.get("msg")?.stringOrNull?.takeIf(String::isNotBlank)
                    val token = root?.get("data")
                        ?.let { runCatching { it.jsonObject }.getOrNull() }
                        ?.get("token")?.stringOrNull?.takeIf(String::isNotBlank)
                    if (response.isSuccessful && token != null) {
                        activeApiBase = base
                        return normalizeToken(token)
                    }
                    if (response.code in 400..499) {
                        throw ApiBusinessException("登录失败：${message ?: "HTTP ${response.code}"}")
                    }
                    throw IOException(message ?: "HTTP ${response.code}")
                }
            } catch (e: ApiException) {
                throw e
            } catch (e: IOException) {
                lastError = e
            }
        }
    }

    private suspend fun apiCall(
        path: String,
        params: List<Pair<String, String>> = emptyList(),
        token: String? = null,
    ): JsonElement {
        var candidates = preferredApiBases()
        var index = 0
        var lastError: IOException? = null
        var discoveryTried = false

        while (true) {
            if (index >= candidates.size) {
                if (!discoveryTried) {
                    discoveryTried = true
                    val recovered = discoverApiWithCooldown()
                    if (recovered != null && recovered !in candidates) {
                        candidates = candidates + recovered
                        continue
                    }
                }
                throw IOException(
                    "栗子漫画接口请求失败：${lastError?.message ?: lastError?.javaClass?.simpleName}",
                    lastError,
                )
            }

            val base = candidates[index++]
            try {
                val request = buildApiRequest(base, path, params, token)
                client.call(request, ensureSuccess = false).use { response ->
                    val body = response.body.string()
                    val root = runCatching { jsonInstance.parseToJsonElement(body).jsonObject }.getOrNull()
                    val message = root?.get("msg")?.stringOrNull?.takeIf(String::isNotBlank)
                    if (response.code == 401) {
                        throw ApiAuthException(message ?: "无权限")
                    }
                    // HTTP 403 在携带凭证且返回业务 JSON 时视作鉴权拒绝；否则按站点/CDN 拦截走备用站重试
                    if (response.code == 403 && token != null && root != null) {
                        throw ApiAuthException(message ?: "无权限")
                    }
                    if (response.code == 400) {
                        throw ApiBusinessException(message ?: "服务器拒绝了请求")
                    }
                    if (!response.isSuccessful) {
                        throw IOException("HTTP ${response.code}${message?.let { "：$it" }.orEmpty()}")
                    }
                    if (root == null) throw IOException("接口返回了无法解析的数据")
                    val code = root["code"]?.intOrNull
                    if (code != 200 && code != 201) {
                        val text = message ?: "业务码 $code"
                        if (code == 401 || code == 403) throw ApiAuthException(text)
                        throw ApiBusinessException(text)
                    }
                    activeApiBase = base
                    return root["data"] ?: throw IOException("接口返回空数据")
                }
            } catch (e: ApiException) {
                throw e
            } catch (e: IOException) {
                lastError = e
            }
        }
    }

    // 请求签名规则：lzsign = md5(固定前缀 + 接口路径 + Unix秒)，查询参数不参与签名
    private fun buildApiRequest(
        base: String,
        path: String,
        params: List<Pair<String, String>>,
        token: String?,
        postBody: RequestBody? = null,
    ): Request {
        val timestamp = Clock.System.now().epochSeconds.toString()
        val signature = (SIGN_PREFIX + path + timestamp).md5().toHexString()
        val url = (base.trimEnd('/') + path).toHttpUrl().newBuilder().apply {
            params.forEach { (key, value) -> addQueryParameter(key, value) }
            addQueryParameter("lzsign", signature)
            addQueryParameter("t", timestamp)
        }.build()
        return Request.Builder()
            .url(url)
            .header("User-Agent", API_USER_AGENT)
            .header("Accept", "application/json")
            .apply {
                token?.let { header("authorization", it) }
                if (postBody != null) post(postBody) else get()
            }
            .build()
    }

    private fun configParams(): List<Pair<String, String>> = listOf(
        "platform" to "android",
        "packname" to PACKAGE_NAME,
        "appsign256" to APP_SIGNATURE,
    )

    private suspend fun discoverApiWithCooldown(): String? {
        val now = Clock.System.now().toEpochMilliseconds()
        if (now - lastDiscoveryAt < DISCOVERY_COOLDOWN_MS) return null
        return discoveryMutex.withLock {
            val lockedNow = Clock.System.now().toEpochMilliseconds()
            if (lockedNow - lastDiscoveryAt < DISCOVERY_COOLDOWN_MS) return@withLock null
            lastDiscoveryAt = lockedNow
            val discovered = discoverApiBases(client)
            discovered.firstOrNull()?.also { activeApiBase = it }
        }
    }

    private suspend fun discoverApiBases(httpClient: OkHttpClient): List<String> {
        val candidates = mutableListOf<String>()
        for (name in TXT_NAMES) {
            for (provider in DOH_PROVIDERS) {
                for (answer in fetchDohTxt(httpClient, provider, name).orEmpty()) {
                    val decoded = decodeApiTxt(answer) ?: continue
                    if (decoded !in candidates) candidates += decoded
                }
            }
        }
        return candidates.filter { validateApiBase(httpClient, it) }
    }

    private suspend fun fetchDohTxt(
        httpClient: OkHttpClient,
        provider: String,
        name: String,
    ): List<String>? {
        val url = provider.toHttpUrl().newBuilder()
            .addQueryParameter("name", name)
            .addQueryParameter("type", "TXT")
            .build()
        val request = Request.Builder()
            .url(url)
            .header("Accept", "application/dns-json")
            .header("User-Agent", API_USER_AGENT)
            .build()
        return try {
            httpClient.call(request, ensureSuccess = false).use { response ->
                if (!response.isSuccessful) return null
                val root = runCatching {
                    jsonInstance.parseToJsonElement(response.body.string()).jsonObject
                }.getOrNull() ?: return null
                if (root["Status"]?.intOrNull != 0) return null
                root["Answer"]?.jsonArray?.mapNotNull { entry ->
                    val item = entry.jsonObject
                    if (item["type"]?.intOrNull == 16) item["data"]?.stringOrNull else null
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun validateApiBase(httpClient: OkHttpClient, base: String): Boolean {
        return try {
            val request = buildApiRequest(base, "/app/api/configv3", configParams(), null)
            httpClient.call(request, ensureSuccess = false).use { response ->
                if (!response.isSuccessful) return false
                val root = runCatching {
                    jsonInstance.parseToJsonElement(response.body.string()).jsonObject
                }.getOrNull() ?: return false
                val code = root["code"]?.intOrNull
                (code == 200 || code == 201) &&
                    root["data"]?.let {
                        runCatching { it.jsonObject["cfg_general"] != null }.getOrDefault(false)
                    } == true
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
    }

    private fun decodeApiTxt(value: String): String? {
        val encoded = value.replace(TXT_STRIP_REGEX, "")
        if (!BASE64_REGEX.matches(encoded)) return null
        val input = runCatching { Base64.decode(encoded, Base64.DEFAULT) }.getOrNull() ?: return null
        if (input.isEmpty() || input.size % 16 != 0) return null
        val key = TXT_KEY.encodeToByteArray()
        val plain = runCatching {
            input.aesDecrypt(aesEcb(key))
        }.getOrElse {
            runCatching {
                input.aesDecrypt(aesEcb(key, padding = false))
            }.getOrNull()
        } ?: return null
        val base = plain.decodeToString()
            .trim { it <= ' ' || it.code in 1..31 }
            .trimEnd('/')
        return base.takeIf(::isValidHttpsBase)
    }

    private fun isValidHttpsBase(value: String): Boolean = HTTPS_BASE_REGEX.matches(value)

    // 从本地缓存恢复上次解析的图片域名，并在每个会话中同步一次远程配置（失败时支持冷却后重试）
    private suspend fun ensureImageHosts() {
        loadCachedImageHosts()
        if (imageHostsSynced) return
        val now = Clock.System.now().toEpochMilliseconds()
        if (now - lastConfigAttemptAt < CONFIG_RETRY_COOLDOWN_MS) return

        configMutex.withLock {
            if (imageHostsSynced) return
            val lockedNow = Clock.System.now().toEpochMilliseconds()
            if (lockedNow - lastConfigAttemptAt < CONFIG_RETRY_COOLDOWN_MS) return
            lastConfigAttemptAt = lockedNow
            val data = runCatching {
                apiCall("/app/api/configv3", configParams())
            }.getOrNull() ?: return
            applyRemoteConfig(data)
        }
    }

    private fun loadCachedImageHosts() {
        if (imageHostsLoaded) return
        imageHostsLoaded = true
        preferences.getString(PREF_CACHED_PLAIN_HOST, null)?.takeIf(String::isNotBlank)?.let {
            plainImageHost = it
            addImageHost(it)
        }
        preferences.getString(PREF_CACHED_JP_OBFUSCATED_HOST, null)?.takeIf(String::isNotBlank)?.let {
            jpObfuscatedHost = it
            addImageHost(it)
        }
        preferences.getString(PREF_CACHED_JP_PLAIN_HOST, null)?.takeIf(String::isNotBlank)?.let {
            jpPlainImageHost = it
            addImageHost(it)
        }
        preferences.getString(PREF_CACHED_CF_HOST, null)?.takeIf(String::isNotBlank)?.let {
            cfImageHost = it
            addImageHost(it)
        }
    }

    private fun applyRemoteConfig(data: JsonElement) {
        val general = runCatching { data.jsonObject["cfg_general"]?.jsonObject }.getOrNull() ?: return
        val encodedJs = general["img_generator"]?.let {
            runCatching { it.jsonObject["code"]?.jsonPrimitive?.contentOrNull }.getOrNull()
        }
        val script = encodedJs?.takeIf(String::isNotBlank)?.let {
            runCatching { Base64.decode(it, Base64.DEFAULT).decodeToString() }.getOrNull()
        }

        val plain = general["pic_domain"]?.stringOrNull?.let(::extractProxySrcHost)
            ?: script?.let { extractJsDomain(it, MEDIA_DOMAIN_REGEX) }
        val jpObfuscated = script?.let { extractJsDomain(it, R2_DOMAIN_REGEX) }
        val jpPlain = general["new_app_cover_img_domain"]?.stringOrNull?.let(::extractProxySrcHost)
        val cf = script?.let { extractJsDomain(it, CF_DOMAIN_REGEX) }

        plain?.let {
            plainImageHost = it
            addImageHost(it)
        }
        jpObfuscated?.let {
            jpObfuscatedHost = it
            addImageHost(it)
        }
        jpPlain?.let {
            jpPlainImageHost = it
            addImageHost(it)
        }
        cf?.let {
            cfImageHost = it
            addImageHost(it)
        }

        preferences.edit()
            .putString(PREF_CACHED_PLAIN_HOST, plainImageHost)
            .putString(PREF_CACHED_JP_OBFUSCATED_HOST, jpObfuscatedHost)
            .putString(PREF_CACHED_JP_PLAIN_HOST, jpPlainImageHost)
            .putString(PREF_CACHED_CF_HOST, cfImageHost)
            .apply()
        imageHostsSynced = true
    }

    private fun extractProxySrcHost(proxyUrl: String): String? {
        val src = proxyUrl.toHttpUrlOrNull()?.queryParameter("src") ?: return null
        val url = src.toHttpUrlOrNull() ?: return null
        // 服务端下发的明文 jp 域名为 http，实测 https 同路径可用，统一升级为 https 避免明文拦截
        return "https://${url.host}${url.encodedPath.trimEnd('/')}"
    }

    private fun extractJsDomain(script: String, regex: Regex): String? = regex.find(script)
        ?.groupValues
        ?.getOrNull(1)
        ?.trimEnd('/')
        ?.takeIf(::isValidHttpsBase)

    private fun addImageHost(base: String) {
        val host = base.toHttpUrlOrNull()?.host ?: return
        if (host !in imageHosts) {
            imageHosts = imageHosts + host
        }
    }

    private fun parseImageValue(value: String): ParsedImage {
        var text = value.trim()
        var jp = false
        val marker = IMAGE_MARKER_REGEX.find(text)
        if (marker != null) {
            jp = true
            text = text.substring(marker.value.length)
        }
        if (ABSOLUTE_URL_REGEX.matches(text)) {
            return ParsedImage(path = "", jp = jp, absolute = text)
        }
        val path = if (text.isNotEmpty() && !text.startsWith('/')) "/$text" else text
        return ParsedImage(path = path, jp = jp, absolute = null)
    }

    private fun resolveImageUrl(value: String?): String? {
        val raw = value?.trim().orEmpty()
        if (raw.isEmpty()) return null
        loadCachedImageHosts()
        val image = parseImageValue(raw)
        val lineMode = preferences.getString(PREF_IMAGE_HOST, PREF_IMAGE_AUTO) ?: PREF_IMAGE_AUTO

        image.absolute?.let { absolute ->
            val parsed = absolute.toHttpUrlOrNull() ?: return absolute
            if (parsed.host in currentObfuscatedHosts()) {
                val targetHost = when (lineMode) {
                    PREF_IMAGE_FMIMG -> jpPlainImageHost
                    PREF_IMAGE_MEDIA -> plainImageHost
                    else -> jpObfuscatedHost
                }
                addImageHost(targetHost)
                return targetHost.trimEnd('/') + parsed.encodedPath
            }
            addImageHost(absolute)
            return absolute
        }

        if (image.path.isEmpty()) return null
        val host = when (lineMode) {
            PREF_IMAGE_MEDIA -> plainImageHost
            PREF_IMAGE_FMIMG -> if (image.jp) jpPlainImageHost else plainImageHost
            else -> if (image.jp) jpObfuscatedHost else plainImageHost
        }
        addImageHost(host)
        return host.trimEnd('/') + image.path
    }

    private fun currentObfuscatedHosts(): Set<String> = buildSet {
        addAll(OBFUSCATED_IMAGE_HOSTS)
        jpObfuscatedHost.toHttpUrlOrNull()?.host?.let(::add)
        cfImageHost.toHttpUrlOrNull()?.host?.let(::add)
    }

    // 针对旧格式无 $jp$ 章节，使用 Range: bytes=0-0 并发探测完整页数
    private suspend fun probeLegacyPages(directory: String, extension: String): List<String> {
        var lineError: Throwable? = null
        val hosts = linkedSetOf(plainImageHost, jpPlainImageHost)
        for (host in hosts) {
            try {
                val result = probeOnHost(host, directory, extension)
                if (result != null) return result
            } catch (e: CancellationException) {
                throw e
            } catch (e: LineException) {
                lineError = e
            }
        }
        if (lineError != null) {
            throw IOException("图片线路加载失败（${lineError.message}），已尝试备用图床")
        }
        return emptyList()
    }

    private suspend fun probeOnHost(host: String, directory: String, extension: String): List<String>? {
        val grid = buildList {
            var page = 1
            while (page < MAX_PROBE_PAGES) {
                add(page)
                page += PROBE_STEP
            }
            add(MAX_PROBE_PAGES)
        }
        val gridResult = probeBatch(grid.map { legacyPageUrl(host, directory, it, extension) })
        var lastGridOk = 0
        for (index in grid.indices) {
            if (gridResult[index]) {
                lastGridOk = grid[index]
            } else if (lastGridOk > 0) {
                break
            }
        }
        if (lastGridOk == 0) {
            val head = (1..10).toList()
            for (candidate in linkedSetOf(extension, "jpg", "webp", "png", "jpeg")) {
                val result = probeBatch(head.map { legacyPageUrl(host, directory, it, candidate) })
                val first = head.firstOrNull { result[it - 1] } ?: continue
                return probeOnHostExt(host, directory, candidate, first)
            }
            return null
        }
        return probeOnHostExt(host, directory, extension, lastGridOk)
    }

    private suspend fun probeOnHostExt(
        host: String,
        directory: String,
        extension: String,
        anchor: Int,
    ): List<String>? {
        fun url(page: Int) = legacyPageUrl(host, directory, page, extension)

        var last = anchor
        val inner = ((anchor + 1)..minOf(anchor + PROBE_STEP - 1, MAX_PROBE_PAGES)).toList()
        if (inner.isNotEmpty()) {
            val result = probeBatch(inner.map(::url))
            inner.forEachIndexed { index, page -> if (result[index]) last = page }
        }
        for (guard in 0 until 40) {
            if (last >= MAX_PROBE_PAGES) break
            val result = probeBatch(listOf(url(last + 1), url(last + 2)))
            when {
                result[0] -> last += 1
                result[1] -> last += 2
                else -> break
            }
        }
        if (last >= MAX_PROBE_PAGES && imageExists(url(MAX_PROBE_PAGES + 1))) {
            throw IOException("该章节超过 $MAX_PROBE_PAGES 页，请登录官方账号读取完整清单")
        }

        val headMax = minOf(10, last)
        val head = (1..headMax).toList()
        val headResult = probeBatch(head.map(::url))
        val first = head.firstOrNull { headResult[it - 1] } ?: return null
        return (first..last).map(::url)
    }

    private fun legacyPageUrl(
        host: String,
        directory: String,
        page: Int,
        extension: String,
    ): String = "${host.trimEnd('/')}$directory/$page.$extension"

    private suspend fun probeBatch(urls: List<String>): List<Boolean> = coroutineScope {
        val semaphore = Semaphore(6)
        urls.map { url ->
            async { semaphore.withPermit { imageExists(url) } }
        }.awaitAll()
    }

    private suspend fun imageExists(url: String): Boolean {
        val request = Request.Builder()
            .url(url)
            .header("User-Agent", IMAGE_USER_AGENT)
            .header("Referer", IMAGE_REFERER)
            .header("Range", "bytes=0-0")
            .build()
        return try {
            client.call(request, ensureSuccess = false).use { response ->
                if (response.code == 404 || response.code == 410) return false
                if (response.code == 403 || response.code == 429 || response.code >= 500) {
                    throw LineException("图片线路返回 HTTP ${response.code}")
                }
                if (response.code != 200 && response.code != 206) {
                    throw LineException("图片线路返回 HTTP ${response.code}")
                }
                val type = response.header("Content-Type").orEmpty()
                if (type.isNotEmpty() && !type.startsWith("image/", ignoreCase = true)) return false
                val range = CONTENT_RANGE_REGEX.find(response.header("Content-Range").orEmpty())
                val size = range?.groupValues?.get(1)?.toLongOrNull()
                    ?: response.header("Content-Length")?.toLongOrNull()
                    ?: 0L
                size > 128L
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: LineException) {
            throw e
        } catch (e: IOException) {
            throw LineException("图片线路连接失败：${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun parseChapterDate(value: JsonElement?): Long {
        val primitive = value as? JsonPrimitive ?: return 0L
        if (primitive.isString) {
            val text = primitive.content.trim()
            if (text.isEmpty()) return 0L
            text.toLongOrNull()?.let { return epochMillis(it) }
            return Instant.tryParse(text)
        }
        return epochMillis(primitive.longOrNull ?: 0L)
    }

    private fun epochMillis(value: Long): Long = when {
        value <= 0L -> 0L
        value < 10_000_000_000L -> value * 1000L
        else -> value
    }

    // 为封面和章节图统一附加移动端浏览器头，避免图床防盗链拦截
    private inner class ImageRequestHeaderInterceptor : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            loadCachedImageHosts()
            val request = chain.request()
            if (request.url.host in imageHosts) {
                return chain.proceed(
                    request.newBuilder()
                        .header("User-Agent", IMAGE_USER_AGENT)
                        .header("Referer", IMAGE_REFERER)
                        .build(),
                )
            }
            return chain.proceed(request)
        }
    }

    // 拦截混淆图床（如 t2.yuhao.asia）的响应并在本地无损还原前 64 KiB
    private inner class ImageDecodeInterceptor : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            loadCachedImageHosts()
            val request = chain.request()
            if (request.url.host !in currentObfuscatedHosts()) {
                return chain.proceed(request)
            }
            // 分段 Range 响应无法从文件头起完整解码，仅对混淆域名移除 Range 头
            val fullRequest = request.newBuilder().removeHeader("Range").build()
            val response = chain.proceed(fullRequest)
            if (!response.isSuccessful) return response
            val body = response.body
            val contentType = body.contentType()
            val bytes = body.bytes()

            // 已是明文图片直接返回
            if (ImageDecoder.isValidImageHeader(bytes)) {
                return response.newBuilder()
                    .code(200)
                    .removeHeader("Content-Range")
                    .removeHeader("Content-Length")
                    .body(bytes.toResponseBody(contentType))
                    .build()
            }

            // 优先使用响应头下发的种子，缺失时按候选格式反解
            val headerSeed = response.header("x-image-enc-seed")?.toLongOrNull()
                ?: response.header("x-amz-meta-image-enc-seed")?.toLongOrNull()
            val decoded = ImageDecoder.decode(bytes, headerSeed)
            if (decoded != null) {
                return response.newBuilder()
                    .code(200)
                    .removeHeader("Content-Range")
                    .removeHeader("Content-Length")
                    .body(decoded.toResponseBody(contentType))
                    .build()
            }

            // 所有候选反解均失败时，改从明文域名（fmimg）同路径兜底取图并校验文件头
            val fallback = fetchPlainImageFallback(chain, request.url.encodedPath)
            if (fallback != null) return fallback

            return response.newBuilder()
                .removeHeader("Content-Length")
                .body(bytes.toResponseBody(contentType))
                .build()
        }

        private fun fetchPlainImageFallback(chain: Interceptor.Chain, encodedPath: String): Response? {
            for (host in linkedSetOf(jpPlainImageHost, DEFAULT_JP_PLAIN_IMAGE_HOST)) {
                val fallbackUrl = "${host.trimEnd('/')}$encodedPath".toHttpUrlOrNull() ?: continue
                val fallbackRequest = Request.Builder()
                    .url(fallbackUrl)
                    .header("User-Agent", IMAGE_USER_AGENT)
                    .header("Referer", IMAGE_REFERER)
                    .build()
                try {
                    val fallbackResponse = chain.proceed(fallbackRequest)
                    if (!fallbackResponse.isSuccessful) {
                        fallbackResponse.close()
                        continue
                    }
                    val fallbackBody = fallbackResponse.body
                    val fallbackContentType = fallbackBody.contentType()
                    val fallbackBytes = fallbackBody.bytes()
                    if (!ImageDecoder.isValidImageHeader(fallbackBytes)) continue
                    return fallbackResponse.newBuilder()
                        .code(200)
                        .removeHeader("Content-Range")
                        .removeHeader("Content-Length")
                        .body(fallbackBytes.toResponseBody(fallbackContentType))
                        .build()
                } catch (_: IOException) {
                    // 继续尝试下一个明文备用域名
                }
            }
            return null
        }
    }

    private class ParsedImage(
        val path: String,
        val jp: Boolean,
        val absolute: String?,
    )

    private open class ApiException(message: String) : IOException(message)

    private class ApiAuthException(message: String) : ApiException(message)

    private class ApiBusinessException(message: String) : ApiException(message)

    private class LineException(message: String) : IOException(message)

    companion object {
        private const val HOME_PAGE = "https://lizimh.com/"
        private const val DEFAULT_API = "https://mh.lizimh.net"
        private const val BACKUP_API = "https://cdn.xn--49sp21ev1t.com"

        // 来自官方应用包的协议常量
        private const val SIGN_PREFIX = "q2sIObYXCp2uBZgCNBlY93J3z67hK0wS"
        private const val TXT_KEY = "f8d992c74b29491d8a3e3fd5f07389d8"
        private const val PACKAGE_NAME = "com.rexvcs.vip"
        private const val APP_SIGNATURE = "20B59075C649E453EE8559612641B0014F26BAAD3BCC36F38C1301B82F3B34BD"

        private const val API_USER_AGENT = "Dart/3.5 (dart:io)"
        private const val IMAGE_USER_AGENT =
            "Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Mobile/15E148"
        private const val IMAGE_REFERER = "https://www.lizimh.com/"

        private const val DEFAULT_PLAIN_IMAGE_HOST = "https://media.imgo.buzz"
        private const val DEFAULT_JP_OBFUSCATED_HOST = "https://t2.yuhao.asia"
        private const val DEFAULT_JP_PLAIN_IMAGE_HOST = "https://fmimg.lizimh.net/jp"
        private const val DEFAULT_CF_IMAGE_HOST = "https://pic.lizimh.net"

        private val OBFUSCATED_IMAGE_HOSTS = setOf(
            "t2.yuhao.asia",
            "img.xn--49sp21ev1t.com",
            "pic.lizimh.net",
            "t1.imge.store",
        )

        private val BUILTIN_IMAGE_HOSTS = setOf(
            "media.imgo.buzz",
            "t2.yuhao.asia",
            "pic.lizimh.net",
            "fmimg.lizimh.net",
            "img.xn--49sp21ev1t.com",
            "t1.imge.store",
        )

        private val TXT_NAMES = listOf("adnet.lizimh.com", "adnet.lizi.lat")
        private val DOH_PROVIDERS = listOf("https://dns.google/resolve", "https://dns.alidns.com/resolve")
        private const val DISCOVERY_COOLDOWN_MS = 30_000L
        private const val CONFIG_RETRY_COOLDOWN_MS = 30_000L
        private const val MAX_AD_CLAIM_WAIT_SECONDS = 70L

        private const val PAGE_SIZE = 15
        private const val MAX_PROBE_PAGES = 600
        private const val PROBE_STEP = 25

        private const val PREF_MIRROR = "api_mirror"
        private const val PREF_MIRROR_AUTO = "auto"
        private const val PREF_MIRROR_PRIMARY = "primary"
        private const val PREF_MIRROR_BACKUP = "backup"

        private const val PREF_EMAIL = "official_email"
        private const val PREF_PASSWORD = "official_password"
        private const val PREF_TOKEN = "auth_token"
        private const val PREF_CACHED_TOKEN = "cached_auth_token"
        private const val PREF_CACHED_EMAIL = "cached_auth_email"
        private const val PREF_AUTO_AD_UNLOCK = "auto_ad_unlock"

        private const val PREF_IMAGE_HOST = "image_host_mode"
        private const val PREF_IMAGE_AUTO = "auto"
        private const val PREF_IMAGE_FMIMG = "fmimg"
        private const val PREF_IMAGE_MEDIA = "media"

        private const val PREF_CHAPTER_MODE = "chapter_mode"
        private const val PREF_CHAPTER_MODE_CHAPTER = "chapter"
        private const val PREF_CHAPTER_MODE_ALL = "all"
        private const val PREF_CHAPTER_MODE_VOLUME = "volume"

        private const val PREF_CACHED_PLAIN_HOST = "cached_plain_image_host"
        private const val PREF_CACHED_JP_OBFUSCATED_HOST = "cached_jp_obfuscated_host"
        private const val PREF_CACHED_JP_PLAIN_HOST = "cached_jp_plain_image_host"
        private const val PREF_CACHED_CF_HOST = "cached_cf_image_host"

        private val HTTPS_BASE_REGEX = Regex(
            """^https://(?:[a-z0-9](?:[a-z0-9-]*[a-z0-9])?\.)+[a-z]{2,63}$""",
            RegexOption.IGNORE_CASE,
        )
        private val BASE64_REGEX = Regex("""^[A-Za-z0-9+/]+={0,2}$""")
        private val IMAGE_MARKER_REGEX = Regex("""^\${'$'}jp\${'$'}(cf)?""")
        private val ABSOLUTE_URL_REGEX = Regex("""^https?://""", RegexOption.IGNORE_CASE)
        private val LEGACY_PATH_REGEX = Regex("""^(.+)/(\d+)\.([A-Za-z0-9]+)$""")
        private val CONTENT_RANGE_REGEX = Regex("""/(\d+)\s*$""")
        private val TOKEN_PREFIX_REGEX = Regex("""^(?:jwt:\s*|Bearer\s+)""", RegexOption.IGNORE_CASE)
        private val TXT_STRIP_REGEX = Regex("""["'\s]""")
        private val MEDIA_DOMAIN_REGEX = Regex("""MEDIA_DOMAIN\s*=\s*"(https://[^"]+)"""")
        private val R2_DOMAIN_REGEX = Regex("""R2_PUBLIC\s*=\s*"(https://[^"]+)"""")
        private val CF_DOMAIN_REGEX = Regex("""CF_DOMAIN\s*=\s*"(https://[^"]+)"""")
    }
}
