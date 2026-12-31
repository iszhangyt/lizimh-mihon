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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import okhttp3.Headers
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okhttp3.ResponseBody.Companion.asResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.Timeout
import okio.buffer
import java.io.IOException
import java.net.UnknownServiceException
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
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
    private var apiBasesLoaded: Boolean = false

    @Volatile
    private var lastDiscoveryAt: Long = 0L

    @Volatile
    private var lastDiscoverySucceededAt: Long = 0L

    // 图片域名均由 /app/api/configv3 动态下发，以下常量仅在首次拉取前作兜底
    @Volatile
    private var plainImageHost: String = DEFAULT_PLAIN_IMAGE_HOST

    @Volatile
    private var jpObfuscatedHost: String = DEFAULT_JP_OBFUSCATED_HOST

    @Volatile
    private var jpPlainImageHost: String = DEFAULT_JP_PLAIN_IMAGE_HOST

    @Volatile
    private var cfImageHost: String = DEFAULT_CF_IMAGE_HOST

    @Volatile
    private var activeGeneratorLines: List<GeneratorLine> = emptyList()

    @Volatile
    private var extraObfuscatedHosts: Set<String> = emptySet()

    @Volatile
    private var imageHosts: Set<String> = BUILTIN_IMAGE_HOSTS

    @Volatile
    private var imageHostsLoaded: Boolean = false

    @Volatile
    private var lastConfigSyncedAt: Long = 0L

    @Volatile
    private var lastConfigAttemptAt: Long = 0L

    @Volatile
    private var configRetryCooldownMs: Long = CONFIG_FAIL_INITIAL_COOLDOWN_MS

    private val discoveryMutex = Mutex()
    private val configMutex = Mutex()
    private val authMutex = Mutex()
    private val adUnlockMutex = Mutex()
    private val blockingConfigRefreshLock = Any()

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
        addInterceptor(ImageFallbackInterceptor())
        addInterceptor(ImageDecodeInterceptor())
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
        loadApiBaseState()
        val knownHosts = buildSet {
            add("lizimh.com")
            add("www.lizimh.com")
            availableApiHosts().mapNotNull { it.toHttpUrlOrNull()?.host }.forEach(::add)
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
            chapter.type to chapter.toSChapter(::resolveChapterImageUrl, ::parseChapterDate)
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
            token = ensureToken()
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
                if (hasCredentials()) {
                    try {
                        val refreshed = ensureToken(failedToken = token)
                        if (refreshed != null) return officialPages(chapterId, refreshed)
                    } catch (retry: CancellationException) {
                        throw retry
                    } catch (retry: Exception) {
                        officialError = retry
                    }
                } else {
                    clearCachedToken()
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
        loadApiBaseState()
        loadCachedImageHosts()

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

        // 四个核心域名设置：默认均由程序按服务端响应自动选择，其余选项根据服务端最新响应动态加载
        val discoveredApiSet = loadDiscoveredApiBases().toSet()
        val apiOptions = availableApiHosts().map { host ->
            val tag = when {
                host == DEFAULT_API -> "默认主站"
                host == BACKUP_API -> "备用站"
                host in discoveredApiSet -> "DoH 发现"
                else -> "已保存"
            }
            host to "$host（$tag）"
        }
        addDynamicHostPreference(
            screen = screen,
            prefKey = PREF_API_HOST_MODE,
            prefTitle = "接口域名（API）",
            autoLabel = "自动（当前：${autoApiBase()}）",
            dynamicOptions = apiOptions,
            onChanged = { selected ->
                activeApiBase = if (selected == PREF_HOST_AUTO) {
                    loadDiscoveredApiBases().firstOrNull() ?: DEFAULT_API
                } else {
                    selected
                }
            },
        )

        val coverOptions = buildList {
            add(plainImageHost to "$plainImageHost（服务端封面 pic_domain）")
            add(jpPlainImageHost to "$jpPlainImageHost（服务端明文备用）")
            activeGeneratorLines.forEach { line ->
                add(line.url to "${line.url}（${line.displayLabel()}）")
            }
            add(jpObfuscatedHost to "$jpObfuscatedHost（章节主力）")
        }
        addDynamicHostPreference(
            screen = screen,
            prefKey = PREF_COVER_HOST_MODE,
            prefTitle = "封面图片域名",
            autoLabel = "自动（当前：$plainImageHost）",
            dynamicOptions = coverOptions,
            onChanged = { selected ->
                if (selected != PREF_HOST_AUTO) addImageHost(selected)
            },
        )

        val chapterOptions = buildList {
            if (activeGeneratorLines.isNotEmpty()) {
                activeGeneratorLines.forEach { line ->
                    add(line.url to "${line.displayLabel()} · ${line.url}")
                }
            } else {
                add(jpObfuscatedHost to "默认章节线路 · $jpObfuscatedHost")
            }
            add(PREF_IMAGE_FMIMG to "明文直连 · $jpPlainImageHost")
            add(PREF_IMAGE_MEDIA to "封面域名 · $plainImageHost（排障用）")
        }
        addDynamicHostPreference(
            screen = screen,
            prefKey = PREF_IMAGE_HOST,
            prefTitle = "章节图片域名",
            autoLabel = "自动（当前：$jpObfuscatedHost）",
            dynamicOptions = chapterOptions,
            onChanged = { selected ->
                if (selected != PREF_IMAGE_AUTO && selected != PREF_IMAGE_FMIMG && selected != PREF_IMAGE_MEDIA) {
                    addImageHost(selected)
                }
            },
        )

        val fallbackOptions = buildList {
            add(jpPlainImageHost to "$jpPlainImageHost（服务端明文备用）")
            add(plainImageHost to "$plainImageHost（服务端封面 pic_domain）")
            activeGeneratorLines.filter { !it.encrypt }.forEach { line ->
                add(line.url to "${line.url}（${line.displayLabel()}）")
            }
        }
        addDynamicHostPreference(
            screen = screen,
            prefKey = PREF_FALLBACK_HOST_MODE,
            prefTitle = "明文兜底域名",
            autoLabel = "自动（当前：$jpPlainImageHost）",
            dynamicOptions = fallbackOptions,
            onChanged = { selected ->
                if (selected != PREF_HOST_AUTO) addImageHost(selected)
            },
        )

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

    private fun addDynamicHostPreference(
        screen: PreferenceScreen,
        prefKey: String,
        prefTitle: String,
        autoLabel: String,
        dynamicOptions: List<Pair<String, String>>,
        onChanged: ((String) -> Unit)? = null,
    ) {
        val options = buildList {
            add(PREF_HOST_AUTO to autoLabel)
            val seen = mutableSetOf(PREF_HOST_AUTO)
            for ((value, label) in dynamicOptions) {
                if (value.isNotBlank() && seen.add(value)) {
                    add(value to label)
                }
            }
            val saved = preferences.getString(prefKey, PREF_HOST_AUTO)?.trim().orEmpty()
            if (saved.isNotEmpty() && seen.add(saved)) {
                add(saved to "$saved（已保存，服务端当前未下发）")
            }
        }
        val optionValues = options.map { it.first }
        val optionEntries = options.map { it.second }
        val current = preferences.getString(prefKey, PREF_HOST_AUTO)?.trim()
            ?.takeIf(String::isNotEmpty)
            ?: PREF_HOST_AUTO

        ListPreference(screen.context).apply {
            key = prefKey
            title = prefTitle
            entries = optionEntries.toTypedArray()
            entryValues = optionValues.toTypedArray()
            setDefaultValue(PREF_HOST_AUTO)
            val updateSummary: (String) -> Unit = { selected ->
                val idx = optionValues.indexOf(selected)
                summary = if (idx >= 0) optionEntries[idx] else selected
            }
            updateSummary(current)
            setOnPreferenceChangeListener { _, newValue ->
                val next = (newValue as? String)?.trim().orEmpty().ifEmpty { PREF_HOST_AUTO }
                updateSummary(next)
                onChanged?.invoke(next)
                true
            }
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
        val pages = data.pics.mapNotNull(::resolveChapterImageUrl).filter(String::isNotBlank)
        if (pages.isEmpty()) {
            throw ApiBusinessException("官方接口未返回图片清单，该章节可能需要 VIP 或尚未解锁")
        }
        return pages.mapIndexed { index, url -> Page(index, imageUrl = url) }
    }

    private fun isReadingTimeError(error: ApiBusinessException): Boolean {
        val message = error.message.orEmpty()
        return "阅读时间" in message || "阅读时长" in message || "观看广告" in message
    }

    // 返回 null 表示解锁成功，返回非空字符串表示具体失败原因；互斥加锁避免并发预加载重复消耗广告额度
    private suspend fun autoUnlockReading(token: String): String? = adUnlockMutex.withLock {
        val progress = try {
            apiCall("/app/api/ad/reward/progress", token = token).parseAs<AdProgressDto>()
        } catch (e: CancellationException) {
            throw e
        } catch (e: ApiAuthException) {
            throw e
        } catch (_: Exception) {
            null
        } ?: return@withLock "查询广告奖励进度失败"
        if (progress.remainingSeconds > 0L) return@withLock null
        if (progress.remainingCount <= 0) return@withLock "今日广告奖励次数已用完"

        val waitSeconds = progress.cooldownUntil - Clock.System.now().epochSeconds
        if (waitSeconds > 0L) {
            if (waitSeconds > MAX_AD_CLAIM_WAIT_SECONDS) {
                return@withLock "奖励冷却中，还需等待 $waitSeconds 秒"
            }
            delay((waitSeconds + 1L) * 1000L)
        }

        val nonce = Random.nextBytes(16).toHexString()
        val rand = Random.nextInt(10_000_000, 100_000_000)
        val nowMs = Clock.System.now().toEpochMilliseconds()
        val transId = "${nonce}_${rand}_$nowMs"
        if (!claimAdReward(transId, token)) return@withLock "提交广告奖励登记失败"

        repeat(5) { attempt ->
            val latest = try {
                apiCall("/app/api/ad/reward/progress", token = token).parseAs<AdProgressDto>()
            } catch (e: CancellationException) {
                throw e
            } catch (e: ApiAuthException) {
                throw e
            } catch (_: Exception) {
                null
            }
            if (latest != null && latest.remainingSeconds > 0L) return@withLock null
            if (attempt < 4) delay(500L)
        }
        "奖励未到账，请稍后重试"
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

    // 互斥加锁防并发重复登录；failedToken 非空表示该旧凭证刚触发 401，若其他协程已刷新则直接复用新凭证
    private suspend fun ensureToken(failedToken: String? = null): String? = authMutex.withLock {
        val manual = normalizeToken(preferences.getString(PREF_TOKEN, "").orEmpty())
        val isManualFailed = failedToken != null && manual == failedToken
        if (manual.isNotEmpty() && (!isManualFailed || !hasCredentials())) return@withLock manual

        val email = preferences.getString(PREF_EMAIL, "").orEmpty().trim()
        val password = preferences.getString(PREF_PASSWORD, "").orEmpty()
        if (email.isEmpty() || password.isEmpty()) return@withLock null

        val cached = normalizeToken(preferences.getString(PREF_CACHED_TOKEN, "").orEmpty())
        val cachedEmail = preferences.getString(PREF_CACHED_EMAIL, "").orEmpty()
        if (cached.isNotEmpty() && cachedEmail == email && cached != failedToken) {
            return@withLock cached
        }

        if (failedToken != null) {
            clearCachedToken()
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
        token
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

    // 加载持久化的 DoH 发现域名，并将旧版「镜像站点」或原「自定义基础 URL」平滑迁移至「接口域名（API）」
    private fun loadApiBaseState() {
        if (apiBasesLoaded) return
        apiBasesLoaded = true
        val legacyMirror = preferences.getString(PREF_LEGACY_MIRROR, null)
        val rawLegacyCustom = preferences.getString(PREF_OVERRIDE_BASE_URL, null)
        val legacyCustom = rawLegacyCustom
            ?.trim()
            ?.trimEnd('/')
            ?.takeIf { raw ->
                val parsed = raw.toHttpUrlOrNull()
                parsed != null && (parsed.scheme == "https" || parsed.scheme == "http")
            }
        val currentMode = preferences.getString(PREF_API_HOST_MODE, PREF_HOST_AUTO)?.trim().orEmpty()
        val editor = preferences.edit()
        var dirty = false
        if (legacyMirror != null) {
            editor.remove(PREF_LEGACY_MIRROR)
            dirty = true
        }
        if (rawLegacyCustom != null) {
            editor.remove(PREF_OVERRIDE_BASE_URL)
            dirty = true
        }
        if (currentMode.isEmpty() || currentMode == PREF_HOST_AUTO) {
            val migrated = when {
                legacyCustom != null && legacyCustom != DEFAULT_API -> legacyCustom
                legacyMirror == PREF_MIRROR_BACKUP -> BACKUP_API
                else -> null
            }
            if (migrated != null) {
                editor.putString(PREF_API_HOST_MODE, migrated)
                activeApiBase = migrated
                dirty = true
            }
        }
        if (dirty) {
            editor.apply()
        }
        if (activeApiBase == DEFAULT_API) {
            loadDiscoveredApiBases().firstOrNull()?.let { activeApiBase = it }
        }
    }

    private fun selectedApiOverride(): String? {
        val raw = preferences.getString(PREF_API_HOST_MODE, PREF_HOST_AUTO)?.trim().orEmpty()
        if (raw.isEmpty() || raw == PREF_HOST_AUTO) return null
        val normalized = raw.trimEnd('/')
        val parsed = normalized.toHttpUrlOrNull() ?: return null
        if (parsed.scheme != "https" && parsed.scheme != "http") return null
        return normalized
    }

    private fun autoApiBase(): String {
        loadApiBaseState()
        if (selectedApiOverride() != null) {
            return loadDiscoveredApiBases().firstOrNull() ?: DEFAULT_API
        }
        return activeApiBase
    }

    private fun loadDiscoveredApiBases(): List<String> = preferences.getString(PREF_DISCOVERED_API_HOSTS, null)
        ?.split(',')
        ?.map { it.trim().trimEnd('/') }
        ?.filter(::isValidHttpsBase)
        ?.distinct()
        .orEmpty()

    private fun recordDiscoveredApiBase(base: String) {
        val normalized = base.trim().trimEnd('/')
        if (!isValidHttpsBase(normalized)) return
        synchronized(blockingConfigRefreshLock) {
            val existing = loadDiscoveredApiBases()
            if (normalized in existing) return
            val merged = (listOf(normalized) + existing).distinct().take(MAX_HISTORICAL_IMAGE_HOSTS)
            preferences.edit().putString(PREF_DISCOVERED_API_HOSTS, merged.joinToString(",")).apply()
        }
    }

    private fun availableApiHosts(): List<String> = buildList {
        addAll(loadDiscoveredApiBases())
        add(activeApiBase)
        add(DEFAULT_API)
        add(BACKUP_API)
    }.map { it.trim().trimEnd('/') }
        .filter { it.toHttpUrlOrNull() != null }
        .distinct()

    private fun preferredApiBases(): List<String> {
        loadApiBaseState()
        return buildList {
            selectedApiOverride()?.let(::add)
            add(activeApiBase)
            addAll(loadDiscoveredApiBases())
            add(DEFAULT_API)
            add(BACKUP_API)
        }.distinct()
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

    private suspend fun discoverApiWithCooldown(timeoutMs: Long = DISCOVERY_TIMEOUT_MS): String? {
        val now = Clock.System.now().toEpochMilliseconds()
        if (now - lastDiscoveryAt < DISCOVERY_COOLDOWN_MS) return null
        return discoveryMutex.withLock {
            val lockedNow = Clock.System.now().toEpochMilliseconds()
            if (lockedNow - lastDiscoveryAt < DISCOVERY_COOLDOWN_MS) return@withLock null
            val previousDiscoveryAt = lastDiscoveryAt
            lastDiscoveryAt = lockedNow
            val discovered = try {
                withTimeoutOrNull(timeoutMs) {
                    discoverApiBases(client)
                }.orEmpty()
            } catch (e: CancellationException) {
                lastDiscoveryAt = previousDiscoveryAt
                throw e
            }
            discovered.firstOrNull()?.also {
                lastDiscoverySucceededAt = lockedNow
                if (selectedApiOverride() == null) {
                    activeApiBase = it
                }
            }
        }
    }

    // AliDNS 优先 + 四路 DoH 并发查询 + 候选并发验活，拿到首个验证通过的域名后立即取消其余慢查询
    private suspend fun discoverApiBases(httpClient: OkHttpClient): List<String> = coroutineScope {
        val winner = CompletableDeferred<String?>()
        val seen = mutableSetOf<String>()
        val seenMutex = Mutex()
        val pending = AtomicInteger(TXT_NAMES.size * DOH_PROVIDERS.size)

        val jobs = buildList {
            for (provider in DOH_PROVIDERS) {
                for (name in TXT_NAMES) {
                    add(
                        launch {
                            try {
                                val answers = fetchDohTxt(httpClient, provider, name).orEmpty()
                                for (answer in answers) {
                                    val decoded = decodeApiTxt(answer) ?: continue
                                    val isNew = seenMutex.withLock { seen.add(decoded) }
                                    if (!isNew) continue
                                    pending.incrementAndGet()
                                    launch {
                                        try {
                                            if (validateApiBase(httpClient, decoded)) {
                                                recordDiscoveredApiBase(decoded)
                                                winner.complete(decoded)
                                            }
                                        } finally {
                                            if (pending.decrementAndGet() == 0) {
                                                winner.complete(null)
                                            }
                                        }
                                    }
                                }
                            } finally {
                                if (pending.decrementAndGet() == 0) {
                                    winner.complete(null)
                                }
                            }
                        },
                    )
                }
            }
        }

        val resolved = winner.await()
        jobs.forEach { it.cancel() }
        listOfNotNull(resolved)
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

    // 从本地缓存恢复上次解析的图片域名，并按 TTL 定期同步远程配置与 DoH 接口域名
    private suspend fun ensureImageHosts() {
        loadApiBaseState()
        loadCachedImageHosts()
        val now = Clock.System.now().toEpochMilliseconds()
        val needConfigSync = (lastConfigSyncedAt == 0L || now - lastConfigSyncedAt >= CONFIG_SYNC_TTL_MS) &&
            now - lastConfigAttemptAt >= configRetryCooldownMs
        if (needConfigSync) {
            configMutex.withLock {
                val lockedNow = Clock.System.now().toEpochMilliseconds()
                if (lastConfigSyncedAt > 0L && lockedNow - lastConfigSyncedAt < CONFIG_SYNC_TTL_MS) return@withLock
                if (lockedNow - lastConfigAttemptAt < configRetryCooldownMs) return@withLock
                val previousAttemptAt = lastConfigAttemptAt
                lastConfigAttemptAt = lockedNow
                val data = try {
                    apiCall("/app/api/configv3", configParams())
                } catch (e: CancellationException) {
                    // 仅被外部取消时回退冷却时间，不影响下次正常同步
                    lastConfigAttemptAt = previousAttemptAt
                    throw e
                } catch (_: Exception) {
                    configRetryCooldownMs = (configRetryCooldownMs * 2L).coerceAtMost(CONFIG_RETRY_COOLDOWN_MS)
                    null
                }
                if (data != null) {
                    applyRemoteConfig(data)
                }
            }
        }
        // 仅在远程配置已同步成功（网络通畅）时按 6 小时 TTL 定期通过 DoH 刷新最新接口域名，短超时保护不卡首屏
        val afterSync = Clock.System.now().toEpochMilliseconds()
        if (lastConfigSyncedAt > 0L &&
            (lastDiscoverySucceededAt == 0L || afterSync - lastDiscoverySucceededAt >= CONFIG_SYNC_TTL_MS)
        ) {
            discoverApiWithCooldown(PROACTIVE_DISCOVERY_TIMEOUT_MS)
        }
    }

    private fun loadCachedImageHosts() {
        if (imageHostsLoaded) return
        imageHostsLoaded = true
        preferences.getString(PREF_CACHED_PLAIN_HOST, null)?.let(::normalizeImageBase)?.let {
            plainImageHost = it
            addImageHost(it)
        }
        preferences.getString(PREF_CACHED_JP_OBFUSCATED_HOST, null)?.let(::normalizeImageBase)?.let {
            jpObfuscatedHost = it
            addImageHost(it)
        }
        preferences.getString(PREF_CACHED_JP_PLAIN_HOST, null)?.let(::normalizeImageBase)?.let {
            jpPlainImageHost = it
            addImageHost(it)
        }
        preferences.getString(PREF_CACHED_CF_HOST, null)?.let(::normalizeImageBase)?.let {
            cfImageHost = it
            addImageHost(it)
        }
        preferences.getString(PREF_CACHED_GENERATOR_LINES, null)?.let(::decodeGeneratorLines)?.let { lines ->
            if (lines.isNotEmpty()) {
                activeGeneratorLines = lines
                val dynamicHosts = lines.filter { it.encrypt }
                    .mapNotNull { it.url.toHttpUrlOrNull()?.host }
                    .toSet()
                if (dynamicHosts.isNotEmpty()) {
                    extraObfuscatedHosts = extraObfuscatedHosts + dynamicHosts
                }
                lines.forEach { addImageHost(it.url) }
            }
        }
        preferences.getString(PREF_HISTORICAL_IMAGE_HOSTS, null)
            ?.split(',')
            ?.map(String::trim)
            ?.filter(IMAGE_HOST_REGEX::matches)
            ?.forEach { host ->
                if (host !in imageHosts) {
                    imageHosts = imageHosts + host
                }
            }
        addImageHost(effectiveCoverHost())
        addImageHost(effectiveFallbackPlainHost())
        addImageHost(effectiveChapterHost(currentChapterLineMode()))
    }

    private fun applyRemoteConfig(data: JsonElement) {
        val general = runCatching { data.jsonObject["cfg_general"]?.jsonObject }.getOrNull() ?: return
        val generatorObj = runCatching { general["img_generator"]?.jsonObject }.getOrNull()
        val encodedJs = runCatching { generatorObj?.get("code")?.jsonPrimitive?.contentOrNull }.getOrNull()
        val script = encodedJs?.takeIf(String::isNotBlank)?.let {
            runCatching { Base64.decode(it, Base64.DEFAULT).decodeToString() }.getOrNull()
        }
        val generatorEntries = runCatching { generatorObj?.get("generators")?.jsonArray }.getOrNull().orEmpty()
        val activeLines = script?.let { extractActiveGeneratorLines(it, generatorEntries) }.orEmpty()

        val plain = general["pic_domain"]?.stringOrNull?.let(::extractProxySrcHost)
            ?: script?.let { extractJsDomain(it, MEDIA_DOMAIN_REGEX) }
        val jpObfuscated = script?.let { extractJsDomain(it, R2_DOMAIN_REGEX) }
            ?: activeLines.firstOrNull()?.url
        val jpPlain = general["new_app_cover_img_domain"]?.stringOrNull?.let(::extractProxySrcHost)
        val cf = script?.let { extractJsDomain(it, CF_DOMAIN_REGEX) }

        val editor = preferences.edit()
        var parsedCount = 0
        val replacedHosts = mutableListOf<String>()

        plain?.let {
            if (plainImageHost != it) {
                plainImageHost.toHttpUrlOrNull()?.host?.let(replacedHosts::add)
            }
            plainImageHost = it
            addImageHost(it)
            editor.putString(PREF_CACHED_PLAIN_HOST, it)
            parsedCount++
        }
        jpObfuscated?.let {
            if (jpObfuscatedHost != it) {
                jpObfuscatedHost.toHttpUrlOrNull()?.host?.let(replacedHosts::add)
            }
            jpObfuscatedHost = it
            addImageHost(it)
            editor.putString(PREF_CACHED_JP_OBFUSCATED_HOST, it)
            parsedCount++
        }
        jpPlain?.let {
            if (jpPlainImageHost != it) {
                jpPlainImageHost.toHttpUrlOrNull()?.host?.let(replacedHosts::add)
            }
            jpPlainImageHost = it
            addImageHost(it)
            editor.putString(PREF_CACHED_JP_PLAIN_HOST, it)
            parsedCount++
        }
        cf?.let {
            if (cfImageHost != it) {
                cfImageHost.toHttpUrlOrNull()?.host?.let(replacedHosts::add)
            }
            cfImageHost = it
            addImageHost(it)
            editor.putString(PREF_CACHED_CF_HOST, it)
            parsedCount++
        }
        if (activeLines.isNotEmpty()) {
            activeGeneratorLines = activeLines
            editor.putString(PREF_CACHED_GENERATOR_LINES, encodeGeneratorLines(activeLines))
            val dynamicHosts = activeLines.filter { it.encrypt }
                .mapNotNull { it.url.toHttpUrlOrNull()?.host }
                .toSet()
            extraObfuscatedHosts = dynamicHosts
            activeLines.forEach { addImageHost(it.url) }
            parsedCount++
        }
        if (replacedHosts.isNotEmpty()) {
            val mergedHistory = buildList {
                addAll(replacedHosts)
                preferences.getString(PREF_HISTORICAL_IMAGE_HOSTS, null)
                    ?.split(',')
                    ?.map(String::trim)
                    ?.filter(IMAGE_HOST_REGEX::matches)
                    ?.let(::addAll)
            }.distinct().take(MAX_HISTORICAL_IMAGE_HOSTS)
            editor.putString(PREF_HISTORICAL_IMAGE_HOSTS, mergedHistory.joinToString(","))
            mergedHistory.forEach { host ->
                if (host !in imageHosts) {
                    imageHosts = imageHosts + host
                }
            }
        }

        if (parsedCount > 0) {
            editor.apply()
        }

        val now = Clock.System.now().toEpochMilliseconds()
        val hasCoreDomains = plain != null && (jpObfuscated != null || jpPlain != null || activeLines.isNotEmpty())
        if (hasCoreDomains) {
            lastConfigSyncedAt = now
            configRetryCooldownMs = CONFIG_FAIL_INITIAL_COOLDOWN_MS
        } else {
            // 仅部分解析成功时拉长重试间隔，全失败时按标准冷却重试，避免高频刷配置接口
            configRetryCooldownMs = if (parsedCount > 0) {
                CONFIG_PARTIAL_RETRY_COOLDOWN_MS
            } else {
                CONFIG_RETRY_COOLDOWN_MS
            }
        }
    }

    // 根据 generators 中启用的函数名（如 img2）从 JS 脚本动态提取对应线路元信息与域名，跳过已下线线路
    private fun extractActiveGeneratorLines(
        script: String,
        generatorEntries: List<JsonElement>,
    ): List<GeneratorLine> {
        if (generatorEntries.isEmpty()) return emptyList()
        val vars = buildMap {
            JS_VAR_URL_REGEX.findAll(script).forEach { match ->
                val name = match.groupValues[1]
                val rawUrl = match.groupValues[3]
                normalizeImageBase(rawUrl)?.let { put(name, it) }
            }
        }
        val seenUrls = mutableSetOf<String>()
        return buildList {
            for (entry in generatorEntries) {
                val obj = runCatching { entry.jsonObject }.getOrNull() ?: continue
                val func = obj["func"]?.stringOrNull?.trim().orEmpty()
                if (func.isEmpty()) continue
                val body = extractJsFunctionBody(script, func) ?: continue
                val name = obj["name"]?.stringOrNull?.trim().orEmpty()
                val text = obj["text"]?.stringOrNull?.trim().orEmpty()
                val encrypt = runCatching {
                    obj["encrypt"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull()
                }.getOrNull() ?: true
                val matchedUrls = buildList {
                    vars.forEach { (varName, url) ->
                        if (Regex("""\b${Regex.escape(varName)}\b""").containsMatchIn(body)) {
                            add(url)
                        }
                    }
                    JS_LITERAL_URL_REGEX.findAll(body).forEach { match ->
                        normalizeImageBase(match.groupValues[2])?.let(::add)
                    }
                }.distinct()
                for (url in matchedUrls) {
                    if (seenUrls.add(url)) {
                        add(GeneratorLine(name = name, text = text, url = url, encrypt = encrypt))
                    }
                }
            }
        }
    }

    private fun encodeGeneratorLines(lines: List<GeneratorLine>): String = buildJsonArray {
        lines.forEach { line ->
            add(
                buildJsonObject {
                    put("name", line.name)
                    put("text", line.text)
                    put("url", line.url)
                    put("encrypt", line.encrypt)
                },
            )
        }
    }.toString()

    private fun decodeGeneratorLines(raw: String): List<GeneratorLine> = runCatching {
        jsonInstance.parseToJsonElement(raw).jsonArray.mapNotNull { entry ->
            val obj = runCatching { entry.jsonObject }.getOrNull() ?: return@mapNotNull null
            val url = obj["url"]?.stringOrNull?.let(::normalizeImageBase) ?: return@mapNotNull null
            GeneratorLine(
                name = obj["name"]?.stringOrNull?.trim().orEmpty(),
                text = obj["text"]?.stringOrNull?.trim().orEmpty(),
                url = url,
                encrypt = runCatching {
                    obj["encrypt"]?.jsonPrimitive?.contentOrNull?.toBooleanStrictOrNull()
                }.getOrNull() ?: true,
            )
        }
    }.getOrDefault(emptyList())

    // 提取指定 JS 函数的函数体，支持嵌套花括号
    private fun extractJsFunctionBody(script: String, funcName: String): String? {
        val header = Regex("""function\s+${Regex.escape(funcName)}\s*\([^)]*\)\s*\{""")
        val match = header.find(script) ?: return null
        val start = match.range.last + 1
        var depth = 1
        var index = start
        while (index < script.length && depth > 0) {
            when (script[index]) {
                '{' -> depth++
                '}' -> depth--
            }
            index++
        }
        return if (depth == 0) script.substring(start, index - 1) else null
    }

    // 拦截器遇到 403/404/410 时按需同步刷新一次远程配置（加锁与退避冷却保证并发图片只触发一次配置请求）
    private fun refreshRemoteConfigBlocking(chain: Interceptor.Chain) {
        val now = Clock.System.now().toEpochMilliseconds()
        if (lastConfigSyncedAt > 0L && now - lastConfigSyncedAt < CONFIG_RETRY_COOLDOWN_MS) return
        if (now - lastConfigAttemptAt < configRetryCooldownMs) return
        synchronized(blockingConfigRefreshLock) {
            val lockedNow = Clock.System.now().toEpochMilliseconds()
            if (lastConfigSyncedAt > 0L && lockedNow - lastConfigSyncedAt < CONFIG_RETRY_COOLDOWN_MS) return
            if (lockedNow - lastConfigAttemptAt < configRetryCooldownMs) return
            lastConfigAttemptAt = lockedNow
            for (base in preferredApiBases().take(2)) {
                try {
                    val configRequest = buildApiRequest(base, "/app/api/configv3", configParams(), null)
                    val applied = chain.proceed(configRequest).use { configResponse ->
                        if (!configResponse.isSuccessful) return@use false
                        val body = configResponse.body.string()
                        val root = runCatching {
                            jsonInstance.parseToJsonElement(body).jsonObject
                        }.getOrNull() ?: return@use false
                        val code = root["code"]?.intOrNull
                        if (code != 200 && code != 201) return@use false
                        val data = root["data"] ?: return@use false
                        activeApiBase = base
                        applyRemoteConfig(data)
                        true
                    }
                    if (applied) return
                } catch (_: Exception) {
                    // 尝试下一个 API 入口；全失败时继续使用现有配置候选域名
                }
            }
            configRetryCooldownMs = (configRetryCooldownMs * 2L).coerceAtMost(CONFIG_RETRY_COOLDOWN_MS)
        }
    }

    // 兼容标准 ?src=... 代理、无 ? 的百度路径式代理（.../app=2001&...&src=...）以及纯直连图床地址
    private fun extractProxySrcHost(proxyUrl: String): String? {
        val trimmed = proxyUrl.trim()
        if (trimmed.isEmpty()) return null
        val querySrc = trimmed.toHttpUrlOrNull()?.queryParameter("src")
        if (querySrc != null) {
            return normalizeImageBase(querySrc)
        }
        val pathSrc = PROXY_SRC_REGEX.find(trimmed)?.groupValues?.getOrNull(1)
        if (pathSrc != null) {
            val decoded = "https://placeholder.invalid/?src=${pathSrc.replace("+", "%2B")}"
                .toHttpUrlOrNull()
                ?.queryParameter("src")
                ?: return null
            return normalizeImageBase(decoded)
        }
        if ('=' in trimmed) return null
        return normalizeImageBase(trimmed)
    }

    private fun extractJsDomain(script: String, regex: Regex): String? {
        val raw = regex.find(script)?.groupValues?.getOrNull(2) ?: return null
        return normalizeImageBase(raw)
    }

    // 校验图片域名合法性，原样保留服务端返回的协议（http/https）、非默认端口与路径，防止将坏值写入缓存
    private fun normalizeImageBase(rawUrl: String): String? {
        val url = rawUrl.trim().toHttpUrlOrNull() ?: return null
        if (url.scheme != "https" && url.scheme != "http") return null
        if (url.username.isNotEmpty() || url.password.isNotEmpty()) return null
        if (url.query != null || url.fragment != null) return null
        if (!IMAGE_HOST_REGEX.matches(url.host)) return null
        val isDefaultPort = (url.scheme == "http" && url.port == 80) ||
            (url.scheme == "https" && url.port == 443)
        val portSuffix = if (isDefaultPort) "" else ":${url.port}"
        val path = url.encodedPath.trimEnd('/')
        return "${url.scheme}://${url.host}$portSuffix$path"
    }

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

    private fun currentChapterLineMode(): String = preferences.getString(PREF_IMAGE_HOST, PREF_IMAGE_AUTO)
        ?.trim()
        ?.takeIf(String::isNotEmpty)
        ?: PREF_IMAGE_AUTO

    private fun effectiveCoverHost(): String {
        val selected = preferences.getString(PREF_COVER_HOST_MODE, PREF_HOST_AUTO)?.trim().orEmpty()
        if (selected.isEmpty() || selected == PREF_HOST_AUTO) return plainImageHost
        return normalizeImageBase(selected) ?: plainImageHost
    }

    private fun effectiveFallbackPlainHost(): String {
        val selected = preferences.getString(PREF_FALLBACK_HOST_MODE, PREF_HOST_AUTO)?.trim().orEmpty()
        if (selected.isEmpty() || selected == PREF_HOST_AUTO) return jpPlainImageHost
        return normalizeImageBase(selected) ?: jpPlainImageHost
    }

    private fun effectiveChapterHost(lineMode: String): String = when (lineMode) {
        PREF_IMAGE_AUTO -> jpObfuscatedHost
        PREF_IMAGE_FMIMG -> jpPlainImageHost
        PREF_IMAGE_MEDIA -> plainImageHost
        else -> normalizeImageBase(lineMode) ?: jpObfuscatedHost
    }

    // 解析漫画封面（picY/picX）：无 $jp$ 走封面域名（默认由 configv3.pic_domain 自动选择），不写死任何路径规则
    private fun resolveImageUrl(value: String?): String? = resolveImageUrlInternal(value, chapterImage = false)

    // 解析章节图与章节缩略图：遵循新版 img_generator 逻辑，统一剥 $jp$ 前缀按章节图片域名设置分发
    private fun resolveChapterImageUrl(value: String?): String? = resolveImageUrlInternal(value, chapterImage = true)

    private fun resolveImageUrlInternal(value: String?, chapterImage: Boolean): String? {
        val raw = value?.trim().orEmpty()
        if (raw.isEmpty()) return null
        loadCachedImageHosts()
        val image = parseImageValue(raw)
        val lineMode = currentChapterLineMode()

        image.absolute?.let { absolute ->
            val parsed = absolute.toHttpUrlOrNull() ?: return absolute
            if (parsed.host in currentObfuscatedHosts()) {
                val targetHost = effectiveChapterHost(lineMode)
                addImageHost(targetHost)
                return buildImageUrl(targetHost, parsed)
            }
            addImageHost(absolute)
            return absolute
        }

        if (image.path.isEmpty()) return null
        val useChapterLine = image.jp || chapterImage
        val host = if (useChapterLine) {
            effectiveChapterHost(lineMode)
        } else {
            effectiveCoverHost()
        }
        addImageHost(host)
        return host.trimEnd('/') + image.path
    }

    // 构造规范化的路径与查询串（含 path 与可选 ?query，不含域名与 fragment，避免重复编码）
    private fun normalizedPathAndQuery(url: HttpUrl): String {
        val path = url.encodedPath.ifEmpty { "/" }
        val query = url.encodedQuery?.takeIf(String::isNotEmpty)?.let { "?$it" }.orEmpty()
        return path + query
    }

    // 剥离已知带路径前缀图床（如 fmimg.lizimh.net/jp）的基础路径，避免跨域名切换时重复拼接前缀
    private fun relativeImagePathAndQuery(url: HttpUrl): String {
        var path = url.encodedPath.ifEmpty { "/" }
        val knownBases = buildList {
            add(effectiveCoverHost())
            add(plainImageHost)
            add(effectiveFallbackPlainHost())
            add(jpPlainImageHost)
            add(jpObfuscatedHost)
            add(cfImageHost)
            activeGeneratorLines.forEach { add(it.url) }
        }.distinct()
        for (base in knownBases) {
            val parsedBase = base.toHttpUrlOrNull() ?: continue
            val basePath = parsedBase.encodedPath.trimEnd('/')
            if (basePath.isNotEmpty() && url.host.equals(parsedBase.host, ignoreCase = true)) {
                if (path == basePath) {
                    path = "/"
                    break
                } else if (path.startsWith("$basePath/")) {
                    path = path.substring(basePath.length)
                    break
                }
            }
        }
        val query = url.encodedQuery?.takeIf(String::isNotEmpty)?.let { "?$it" }.orEmpty()
        return path + query
    }

    // 换域名或兜底拼图时保留原 encodedPath 与 encodedQuery，避免重复编码且不携带 fragment
    private fun buildImageUrl(
        baseHost: String,
        originalUrl: HttpUrl,
    ): String = baseHost.trimEnd('/') + relativeImagePathAndQuery(originalUrl)

    private fun currentObfuscatedHosts(): Set<String> = buildSet {
        addAll(OBFUSCATED_IMAGE_HOSTS)
        jpObfuscatedHost.toHttpUrlOrNull()?.host?.let(::add)
        cfImageHost.toHttpUrlOrNull()?.host?.let(::add)
        activeGeneratorLines.filter { it.encrypt }.mapNotNull { it.url.toHttpUrlOrNull()?.host }.forEach(::add)
        addAll(extraObfuscatedHosts)
    }

    private fun currentActiveImageHosts(): Set<String> = buildSet {
        effectiveCoverHost().toHttpUrlOrNull()?.host?.let(::add)
        plainImageHost.toHttpUrlOrNull()?.host?.let(::add)
        effectiveFallbackPlainHost().toHttpUrlOrNull()?.host?.let(::add)
        jpPlainImageHost.toHttpUrlOrNull()?.host?.let(::add)
        effectiveChapterHost(currentChapterLineMode()).toHttpUrlOrNull()?.host?.let(::add)
        jpObfuscatedHost.toHttpUrlOrNull()?.host?.let(::add)
        cfImageHost.toHttpUrlOrNull()?.host?.let(::add)
        addAll(extraObfuscatedHosts)
    }

    private fun selectFallbackImageUrl(originalUrl: HttpUrl, requireHttps: Boolean = false): HttpUrl? {
        val coverHost = effectiveCoverHost()
        val fallbackPlain = effectiveFallbackPlainHost()
        val candidates = if (originalUrl.host in currentObfuscatedHosts()) {
            linkedSetOf(fallbackPlain, jpPlainImageHost, coverHost, plainImageHost)
        } else {
            linkedSetOf(coverHost, plainImageHost, fallbackPlain, jpPlainImageHost)
        }
        for (base in candidates) {
            val candidateUrl = buildImageUrl(base, originalUrl).toHttpUrlOrNull() ?: continue
            if (requireHttps && candidateUrl.scheme != "https") continue
            if (candidateUrl != originalUrl) return candidateUrl
        }
        return null
    }

    private fun isApiOrDohRequest(request: Request): Boolean {
        val url = request.url
        if (url.encodedPath.startsWith("/app/api/")) return true
        if (request.header("User-Agent") == API_USER_AGENT) return true
        if (request.header("Accept") == "application/dns-json") return true
        return DOH_HOSTS.any { it.equals(url.host, ignoreCase = true) }
    }

    // 针对旧格式无 $jp$ 章节，优先使用 0 字节 HEAD（必要时降级小范围字节头校验）并发探测并只返回确认存在页
    private suspend fun probeLegacyPages(directory: String, extension: String): List<String> {
        var lineError: Throwable? = null
        val hosts = linkedSetOf(effectiveFallbackPlainHost(), jpPlainImageHost, effectiveCoverHost(), plainImageHost)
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
        val state = ProbeState(
            semaphore = Semaphore(PROBE_CONCURRENCY),
            budget = AtomicInteger(MAX_PROBE_REQUESTS),
            skipHead = AtomicBoolean(false),
        )
        val grid = buildList {
            var page = 1
            while (page < MAX_PROBE_PAGES) {
                add(page)
                page += PROBE_STEP
            }
            add(MAX_PROBE_PAGES)
        }

        val gridKnown = mutableMapOf<Int, Boolean>()
        probePagesInto(host, directory, extension, grid, gridKnown, state)
        // 取全部网格中最大的命中页，避免中间某个网格点缺页时提前截断后续所有页
        val lastGridOk = grid.lastOrNull { gridKnown[it] == true } ?: 0
        if (lastGridOk > 0) {
            return probeOnHostExt(host, directory, extension, lastGridOk, gridKnown, state)
        }

        val head = (1..10).toList()
        for (candidate in linkedSetOf(extension, "jpg", "webp", "png", "jpeg")) {
            val headKnown = if (candidate == extension) gridKnown else mutableMapOf()
            probePagesInto(host, directory, candidate, head, headKnown, state)
            val anchor = head.lastOrNull { headKnown[it] == true } ?: continue
            return probeOnHostExt(host, directory, candidate, anchor, headKnown, state)
        }
        return null
    }

    private suspend fun probeOnHostExt(
        host: String,
        directory: String,
        extension: String,
        anchor: Int,
        known: MutableMap<Int, Boolean>,
        state: ProbeState,
    ): List<String>? {
        var last = anchor
        val inner = ((anchor + 1)..minOf(anchor + PROBE_STEP - 1, MAX_PROBE_PAGES)).toList()
        if (inner.isNotEmpty()) {
            probePagesInto(host, directory, extension, inner, known, state)
            inner.forEach { page -> if (known[page] == true && page > last) last = page }
        }

        // 向后探测尾部边界，允许连续缺 1~2 页，连续 3 页均缺失时判定到达章节末尾
        while (last < MAX_PROBE_PAGES) {
            val probeNext = ((last + 1)..minOf(last + PROBE_TAIL_GAP, MAX_PROBE_PAGES)).toList()
            if (probeNext.isEmpty()) break
            probePagesInto(host, directory, extension, probeNext, known, state)
            val nextHit = probeNext.lastOrNull { known[it] == true } ?: break
            last = nextHit
        }

        if (last >= MAX_PROBE_PAGES) {
            val overflow = imageExists(legacyPageUrl(host, directory, MAX_PROBE_PAGES + 1, extension), state)
            if (overflow) {
                throw IOException("该章节超过 $MAX_PROBE_PAGES 页，请登录官方账号读取完整清单")
            }
        }

        // 补查 1..last 中尚未探测的页码，确保返回列表只包含真实存在的页、剔除中间缺失页
        val remaining = (1..last).filter { it !in known }
        if (remaining.isNotEmpty()) {
            probePagesInto(host, directory, extension, remaining, known, state)
        }

        val existing = (1..last).filter { known[it] == true }
        if (existing.isEmpty()) return null
        return existing.map { legacyPageUrl(host, directory, it, extension) }
    }

    private suspend fun probePagesInto(
        host: String,
        directory: String,
        extension: String,
        pages: List<Int>,
        known: MutableMap<Int, Boolean>,
        state: ProbeState,
    ) {
        val pending = pages.filter { it !in known }.distinct()
        if (pending.isEmpty()) return
        val results = coroutineScope {
            pending.map { page ->
                async {
                    state.semaphore.withPermit {
                        page to imageExists(legacyPageUrl(host, directory, page, extension), state)
                    }
                }
            }.awaitAll()
        }
        results.forEach { (page, exists) -> known[page] = exists }
    }

    private fun legacyPageUrl(
        host: String,
        directory: String,
        page: Int,
        extension: String,
    ): String = "${host.trimEnd('/')}$directory/$page.$extension"

    private suspend fun imageExists(url: String, state: ProbeState): Boolean {
        if (state.skipHead.get()) {
            return imageExistsByHeaderProbe(url, state)
        }
        if (state.budget.decrementAndGet() < 0) {
            throw IOException("旧格式章节探测请求超过上限，请登录官方账号读取完整清单")
        }
        val headRequest = Request.Builder()
            .url(url)
            .head()
            .header("User-Agent", IMAGE_USER_AGENT)
            .header("Referer", IMAGE_REFERER)
            .header(HEADER_SKIP_FALLBACK, "1")
            .build()
        val headResult: Boolean? = try {
            client.call(headRequest, ensureSuccess = false).use { response ->
                when {
                    response.code == 404 || response.code == 410 -> false
                    response.code == 405 || response.code == 501 -> {
                        state.skipHead.set(true)
                        null
                    }
                    response.code == 403 || response.code == 429 || response.code >= 500 -> {
                        throw LineException("图片线路返回 HTTP ${response.code}")
                    }
                    response.code != 200 -> throw LineException("图片线路返回 HTTP ${response.code}")
                    else -> {
                        val contentType = response.header("Content-Type").orEmpty().lowercase()
                        val contentLength = response.header("Content-Length")?.toLongOrNull()
                        when {
                            contentType.startsWith("image/") -> contentLength == null || contentLength > 0L
                            isNonImageContentType(contentType) -> false
                            // 无 Content-Type 或 application/octet-stream 时，后续页直接采样首字节避免每页双请求
                            else -> {
                                state.skipHead.set(true)
                                null
                            }
                        }
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: LineException) {
            throw e
        } catch (e: IOException) {
            throw LineException("图片线路连接失败：${e.message ?: e.javaClass.simpleName}")
        }
        return headResult ?: imageExistsByHeaderProbe(url, state)
    }

    // 仅在 HEAD 不可用或 Content-Type 不明确（如 octet-stream）时，采样前 16 字节校验图片魔数并立即关闭流
    private suspend fun imageExistsByHeaderProbe(url: String, state: ProbeState): Boolean {
        if (state.budget.decrementAndGet() < 0) {
            throw IOException("旧格式章节探测请求超过上限，请登录官方账号读取完整清单")
        }
        val rangeRequest = Request.Builder()
            .url(url)
            .header("User-Agent", IMAGE_USER_AGENT)
            .header("Referer", IMAGE_REFERER)
            .header("Range", "bytes=0-15")
            .header(HEADER_SKIP_FALLBACK, "1")
            .build()
        return try {
            client.call(rangeRequest, ensureSuccess = false).use { response ->
                when {
                    response.code == 404 || response.code == 410 || response.code == 416 -> false
                    response.code == 403 || response.code == 429 || response.code >= 500 -> {
                        throw LineException("图片线路返回 HTTP ${response.code}")
                    }
                    response.code != 200 && response.code != 206 -> {
                        throw LineException("图片线路返回 HTTP ${response.code}")
                    }
                    else -> {
                        val contentType = response.header("Content-Type").orEmpty().lowercase()
                        if (isNonImageContentType(contentType)) return@use false
                        val source = response.body.source()
                        source.request(16L)
                        val count = minOf(source.buffer.size, 16L).toInt()
                        if (count <= 0) return@use false
                        val sample = source.readByteArray(count.toLong())
                        if (ImageDecoder.isValidImageHeader(sample)) return@use true
                        if (response.code == 206 && contentType.startsWith("image/")) {
                            val total = CONTENT_RANGE_REGEX.find(response.header("Content-Range").orEmpty())
                                ?.groupValues?.getOrNull(1)?.toLongOrNull()
                            return@use total == null || total > 0L
                        }
                        false
                    }
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: LineException) {
            throw e
        } catch (e: IOException) {
            throw LineException("图片线路连接失败：${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun isNonImageContentType(contentType: String): Boolean = contentType.startsWith("text/") ||
        contentType.startsWith("application/json") ||
        contentType.startsWith("application/xml") ||
        contentType.startsWith("application/xhtml")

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

    // 图片请求失败（403/404/410 或已过期域名建连失败）时，按需刷新配置并用其他配置候选域名最多重试一次
    private inner class ImageFallbackInterceptor : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            loadCachedImageHosts()
            val rawRequest = chain.request()
            val skipFallback = rawRequest.header(HEADER_SKIP_FALLBACK) != null
            val request = if (skipFallback) {
                rawRequest.newBuilder().removeHeader(HEADER_SKIP_FALLBACK).build()
            } else {
                rawRequest
            }
            if (skipFallback || request.method != "GET" || isApiOrDohRequest(request)) {
                return chain.proceed(request)
            }

            var originalError: IOException? = null
            var cleartextBlocked = false
            val response = try {
                chain.proceed(request)
            } catch (e: IOException) {
                cleartextBlocked = request.url.scheme == "http" && e is UnknownServiceException
                // 仅在请求已过期/非当前活跃域名，或明文 HTTP 被系统策略禁止时尝试换配置候选域名兜底，避免断网放大请求
                if (!cleartextBlocked && request.url.host in currentActiveImageHosts()) throw e
                originalError = e
                null
            }

            if (response != null) {
                if (response.isSuccessful) return response
                if (response.code != 403 && response.code != 404 && response.code != 410) {
                    return response
                }
            }
            if (chain.call().isCanceled()) {
                if (response != null) return response
                throw checkNotNull(originalError)
            }

            try {
                refreshRemoteConfigBlocking(chain)

                val retryUrl = selectFallbackImageUrl(request.url, requireHttps = cleartextBlocked)
                if (retryUrl != null && !chain.call().isCanceled()) {
                    val retryRequest = request.newBuilder()
                        .url(retryUrl)
                        .removeHeader("Host")
                        .header("User-Agent", IMAGE_USER_AGENT)
                        .header("Referer", IMAGE_REFERER)
                        .build()
                    try {
                        val retryResponse = chain.proceed(retryRequest)
                        val retryContentType = retryResponse.header("Content-Type").orEmpty().lowercase()
                        if (retryResponse.isSuccessful && !isNonImageContentType(retryContentType)) {
                            runCatching { response?.close() }
                            return retryResponse
                        }
                        runCatching { retryResponse.close() }
                    } catch (_: IOException) {
                        // 兜底重试失败时保留原始响应或原始异常，不继续循环重试
                    }
                }
            } catch (e: Throwable) {
                runCatching { response?.close() }
                throw e
            }

            if (response != null) return response
            throw checkNotNull(originalError)
        }
    }

    // 拦截混淆图床（如 img.xn--49sp21ev1t.com / t2.yuhao.asia）的响应，仅缓冲并无损还原前 64 KiB，剩余明文部分流式转发
    private inner class ImageDecodeInterceptor : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            loadCachedImageHosts()
            val request = chain.request()
            if (request.method != "GET" || request.url.host !in currentObfuscatedHosts()) {
                return chain.proceed(request)
            }
            // 分段 Range 响应无法从文件头起完整解码，仅对混淆域名移除 Range 头
            val fullRequest = request.newBuilder().removeHeader("Range").build()
            val response = chain.proceed(fullRequest)
            if (!response.isSuccessful) return response

            val body = response.body
            val contentType = body.contentType()
            val contentLength = if (response.code == 200) body.contentLength() else -1L
            val rawEncBytes = response.header("x-image-enc-bytes")
                ?: response.header("x-amz-meta-image-enc-bytes")
            val encBytes = rawEncBytes?.toIntOrNull()
                ?.takeIf { it > 0 }
                ?.coerceIn(16, MAX_OBFUSCATED_BYTES)
                ?: ImageDecoder.OBFUSCATED_BYTES
            val upstream = body.source()
            return try {
                val prefix = readPrefix(upstream, encBytes)

                // 已是明文图片直接流式拼回返回
                if (ImageDecoder.isValidImageHeader(prefix)) {
                    return buildPrefixedResponse(response, prefix, upstream, contentType, contentLength)
                }

                // 种子优先级：响应头种子 -> 本地 FNV-1a-32 推导种子 -> 文件头 GF(2) 反解；仅处理前段不污染原始 prefix
                val headerSeed = response.header("x-image-enc-seed")?.toLongOrNull()
                    ?: response.header("x-amz-meta-image-enc-seed")?.toLongOrNull()
                val encVersion = response.header("x-image-enc-version")
                    ?: response.header("x-amz-meta-image-enc-version")
                val derivedSeed = ImageDecoder.deriveSeed(normalizedPathAndQuery(request.url), encVersion)
                val decodedPrefix = ImageDecoder.decode(
                    bytes = prefix,
                    headerSeed = headerSeed,
                    derivedSeed = derivedSeed,
                    maxBytes = encBytes,
                )
                if (decodedPrefix != null) {
                    return buildPrefixedResponse(response, decodedPrefix, upstream, contentType, contentLength)
                }

                // 所有候选反解均失败时，改从明文域名（fmimg）同路径及 query 流式兜底取图并校验文件头
                val fallback = fetchPlainImageFallback(chain, request.url)
                if (fallback != null) {
                    runCatching { response.close() }
                    return fallback
                }

                // 兜底也失败时返回未改动的原始响应流
                buildPrefixedResponse(
                    original = response,
                    prefix = prefix,
                    remainder = upstream,
                    contentType = contentType,
                    contentLength = contentLength,
                    forceCode200 = false,
                )
            } catch (e: Throwable) {
                response.close()
                throw e
            }
        }

        private fun fetchPlainImageFallback(chain: Interceptor.Chain, originalUrl: HttpUrl): Response? {
            for (host in linkedSetOf(effectiveFallbackPlainHost(), jpPlainImageHost, DEFAULT_JP_PLAIN_IMAGE_HOST)) {
                val fallbackUrl = buildImageUrl(host, originalUrl).toHttpUrlOrNull() ?: continue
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
                    val fallbackContentLength = if (fallbackResponse.code == 200) fallbackBody.contentLength() else -1L
                    val fallbackSource = fallbackBody.source()
                    val head = try {
                        readPrefix(fallbackSource, FALLBACK_HEADER_BYTES)
                    } catch (e: Throwable) {
                        fallbackResponse.close()
                        throw e
                    }
                    if (!ImageDecoder.isValidImageHeader(head)) {
                        fallbackResponse.close()
                        continue
                    }
                    return buildPrefixedResponse(
                        original = fallbackResponse,
                        prefix = head,
                        remainder = fallbackSource,
                        contentType = fallbackContentType,
                        contentLength = fallbackContentLength,
                    )
                } catch (_: IOException) {
                    // 继续尝试下一个明文备用域名
                }
            }
            return null
        }

        private fun readPrefix(source: BufferedSource, maxBytes: Int): ByteArray {
            val buffer = Buffer()
            while (buffer.size < maxBytes) {
                val read = source.read(buffer, maxBytes - buffer.size)
                if (read == -1L) break
            }
            return buffer.readByteArray()
        }

        private fun buildPrefixedResponse(
            original: Response,
            prefix: ByteArray,
            remainder: BufferedSource,
            contentType: MediaType?,
            contentLength: Long,
            forceCode200: Boolean = true,
        ): Response {
            val streamBody = PrefixSource(prefix, remainder)
                .buffer()
                .asResponseBody(contentType, contentLength)
            return original.newBuilder()
                .apply {
                    if (forceCode200) {
                        code(200)
                        removeHeader("Content-Range")
                    }
                    if (contentLength >= 0L) {
                        header("Content-Length", contentLength.toString())
                    } else {
                        removeHeader("Content-Length")
                    }
                }
                .body(streamBody)
                .build()
        }
    }

    // 将已缓冲的前段字节（已解码头或校验头）与剩余网络流无缝拼接，并在关闭时释放底层响应流
    private class PrefixSource(
        private val prefix: ByteArray,
        private val remainder: BufferedSource,
    ) : okio.Source {
        private var offset = 0
        private var closed = false

        override fun read(sink: Buffer, byteCount: Long): Long {
            require(byteCount >= 0L) { "byteCount < 0: $byteCount" }
            check(!closed) { "closed" }
            if (byteCount == 0L) return 0L
            if (offset < prefix.size) {
                val toCopy = minOf(byteCount, (prefix.size - offset).toLong()).toInt()
                sink.write(prefix, offset, toCopy)
                offset += toCopy
                return toCopy.toLong()
            }
            return remainder.read(sink, byteCount)
        }

        override fun timeout(): Timeout = remainder.timeout()

        override fun close() {
            if (closed) return
            closed = true
            remainder.close()
        }
    }

    private class ProbeState(
        val semaphore: Semaphore,
        val budget: AtomicInteger,
        val skipHead: AtomicBoolean,
    )

    private class ParsedImage(
        val path: String,
        val jp: Boolean,
        val absolute: String?,
    )

    private class GeneratorLine(
        val name: String,
        val text: String,
        val url: String,
        val encrypt: Boolean,
    ) {
        fun displayLabel(): String = when {
            name.isNotEmpty() && text.isNotEmpty() -> "$name - $text"
            name.isNotEmpty() -> name
            text.isNotEmpty() -> text
            else -> "服务端线路"
        }
    }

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

        private const val DEFAULT_PLAIN_IMAGE_HOST = "https://x0.lizimh.net"
        private const val DEFAULT_JP_OBFUSCATED_HOST = "http://img.xn--49sp21ev1t.com"
        private const val DEFAULT_JP_PLAIN_IMAGE_HOST = "https://fmimg.lizimh.net/jp"
        private const val DEFAULT_CF_IMAGE_HOST = "https://pic.lizimh.net"

        private val OBFUSCATED_IMAGE_HOSTS = setOf(
            "t2.yuhao.asia",
            "img.xn--49sp21ev1t.com",
            "pic.lizimh.net",
            "t1.imge.store",
        )

        private val BUILTIN_IMAGE_HOSTS = setOf(
            "x0.lizimh.net",
            "t2.yuhao.asia",
            "pic.lizimh.net",
            "fmimg.lizimh.net",
            "img.xn--49sp21ev1t.com",
            "t1.imge.store",
        )

        private val TXT_NAMES = listOf("adnet.lizimh.com", "adnet.lizi.lat")
        private val DOH_PROVIDERS = listOf("https://dns.alidns.com/resolve", "https://dns.google/resolve")
        private val DOH_HOSTS = setOf("dns.alidns.com", "dns.google")
        private const val DISCOVERY_COOLDOWN_MS = 30_000L
        private const val DISCOVERY_TIMEOUT_MS = 10_000L
        private const val PROACTIVE_DISCOVERY_TIMEOUT_MS = 3_000L
        private const val CONFIG_SYNC_TTL_MS = 6L * 60L * 60L * 1000L
        private const val CONFIG_FAIL_INITIAL_COOLDOWN_MS = 15_000L
        private const val CONFIG_RETRY_COOLDOWN_MS = 60_000L
        private const val CONFIG_PARTIAL_RETRY_COOLDOWN_MS = 300_000L
        private const val MAX_HISTORICAL_IMAGE_HOSTS = 8
        private const val HEADER_SKIP_FALLBACK = "X-Lizimh-Skip-Fallback"
        private const val MAX_AD_CLAIM_WAIT_SECONDS = 70L

        private const val PAGE_SIZE = 15
        private const val MAX_PROBE_PAGES = 600
        private const val PROBE_STEP = 25
        private const val PROBE_CONCURRENCY = 6
        private const val PROBE_TAIL_GAP = 3
        private const val MAX_PROBE_REQUESTS = 800
        private const val FALLBACK_HEADER_BYTES = 16
        private const val MAX_OBFUSCATED_BYTES = 1024 * 1024

        private const val PREF_OVERRIDE_BASE_URL = "overrideBaseUrl"
        private const val PREF_LEGACY_MIRROR = "api_mirror"
        private const val PREF_MIRROR_BACKUP = "backup"

        private const val PREF_EMAIL = "official_email"
        private const val PREF_PASSWORD = "official_password"
        private const val PREF_TOKEN = "auth_token"
        private const val PREF_CACHED_TOKEN = "cached_auth_token"
        private const val PREF_CACHED_EMAIL = "cached_auth_email"
        private const val PREF_AUTO_AD_UNLOCK = "auto_ad_unlock"

        private const val PREF_HOST_AUTO = "auto"
        private const val PREF_API_HOST_MODE = "api_host_mode"
        private const val PREF_COVER_HOST_MODE = "cover_host_mode"
        private const val PREF_FALLBACK_HOST_MODE = "fallback_host_mode"

        private const val PREF_IMAGE_HOST = "image_host_mode"
        private const val PREF_IMAGE_AUTO = "auto"
        private const val PREF_IMAGE_FMIMG = "fmimg"
        private const val PREF_IMAGE_MEDIA = "media"

        private const val PREF_CHAPTER_MODE = "chapter_mode"
        private const val PREF_CHAPTER_MODE_CHAPTER = "chapter"
        private const val PREF_CHAPTER_MODE_ALL = "all"
        private const val PREF_CHAPTER_MODE_VOLUME = "volume"

        private const val PREF_DISCOVERED_API_HOSTS = "discovered_api_hosts"
        private const val PREF_CACHED_PLAIN_HOST = "cached_plain_image_host"
        private const val PREF_CACHED_JP_OBFUSCATED_HOST = "cached_jp_obfuscated_host"
        private const val PREF_CACHED_JP_PLAIN_HOST = "cached_jp_plain_image_host"
        private const val PREF_CACHED_CF_HOST = "cached_cf_image_host"
        private const val PREF_CACHED_GENERATOR_LINES = "cached_generator_lines"
        private const val PREF_HISTORICAL_IMAGE_HOSTS = "historical_image_hosts"

        private val HTTPS_BASE_REGEX = Regex(
            """^https://(?:[a-z0-9](?:[a-z0-9-]*[a-z0-9])?\.)+[a-z]{2,63}$""",
            RegexOption.IGNORE_CASE,
        )
        private val IMAGE_HOST_REGEX = Regex(
            """^(?:[a-z0-9](?:[a-z0-9-]*[a-z0-9])?\.)+[a-z0-9-]{2,63}$|^(?:\d{1,3}\.){3}\d{1,3}$""",
            RegexOption.IGNORE_CASE,
        )
        private val BASE64_REGEX = Regex("""^[A-Za-z0-9+/]+={0,2}$""")
        private val IMAGE_MARKER_REGEX = Regex("""^\${'$'}jp\${'$'}(cf)?""")
        private val ABSOLUTE_URL_REGEX = Regex("""^https?://""", RegexOption.IGNORE_CASE)
        private val LEGACY_PATH_REGEX = Regex("""^(.+)/(\d+)\.([A-Za-z0-9]+)$""")
        private val CONTENT_RANGE_REGEX = Regex("""/(\d+)\s*$""")
        private val TOKEN_PREFIX_REGEX = Regex("""^(?:jwt:\s*|Bearer\s+)""", RegexOption.IGNORE_CASE)
        private val TXT_STRIP_REGEX = Regex("""["'\s]""")
        private val PROXY_SRC_REGEX = Regex("""(?:^|[?&/])src=([^&#?]+)""", RegexOption.IGNORE_CASE)
        private val JS_VAR_URL_REGEX = Regex(
            """(?:var|let|const)\s+([A-Za-z_${'$'}][A-Za-z0-9_${'$'}]*)\s*=\s*(['"])(https?://[^'"]+)\2""",
            RegexOption.IGNORE_CASE,
        )
        private val JS_LITERAL_URL_REGEX = Regex("""(['"])(https?://[^'"]+)\1""", RegexOption.IGNORE_CASE)
        private val MEDIA_DOMAIN_REGEX = Regex("""MEDIA_DOMAIN\s*=\s*(['"])(https?://[^'"]+)\1""", RegexOption.IGNORE_CASE)
        private val R2_DOMAIN_REGEX = Regex("""R2_PUBLIC\s*=\s*(['"])(https?://[^'"]+)\1""", RegexOption.IGNORE_CASE)
        private val CF_DOMAIN_REGEX = Regex("""CF_DOMAIN\s*=\s*(['"])(https?://[^'"]+)\1""", RegexOption.IGNORE_CASE)
    }
}
