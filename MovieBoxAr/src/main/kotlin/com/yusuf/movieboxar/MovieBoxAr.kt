package com.yusuf.movieboxar

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.databind.ObjectMapper
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.Score
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SearchResponseList
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.app
import com.lagradost.cloudstream3.mainPageOf
import com.lagradost.cloudstream3.newEpisode
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newMovieLoadResponse
import com.lagradost.cloudstream3.newMovieSearchResponse
import com.lagradost.cloudstream3.newSearchResponseList
import com.lagradost.cloudstream3.newSubtitleFile
import com.lagradost.cloudstream3.newTvSeriesLoadResponse
import com.lagradost.cloudstream3.newTvSeriesSearchResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * MovieBox (movieboxwatch.com) بالعربية.
 * يستخدم نفس واجهة JSON التي يستخدمها مشغّل الموقع نفسه
 * (h5-api.aoneroom.com/wefeed-h5api-bff) مع لغة عربية،
 * فتظهر الأقسام والعناوين والوصف بالعربية حيث يوفّرها الموقع.
 */
class MovieBoxAr : MainAPI() {
    override var mainUrl = "https://movieboxwatch.com"
    override var name = "MovieBox عربي"
    override var lang = "ar"
    override val hasMainPage = true
    override val hasQuickSearch = false
    override val supportedTypes = setOf(
        TvType.Movie,
        TvType.TvSeries,
        TvType.Anime,
        TvType.AsianDrama,
    )

    private val apiBase = "https://h5-api.aoneroom.com/wefeed-h5api-bff"
    private val host = "movieboxwatch.com"
    private val mapper = ObjectMapper()

    @Volatile
    private var bearerToken: String? = null

    private fun baseHeaders(): MutableMap<String, String> = mutableMapOf(
        "User-Agent" to "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/148.0.0.0 Safari/537.36",
        "Referer" to "$mainUrl/",
        "Origin" to mainUrl,
        "X-Client-Info" to "{\"timezone\":\"Asia/Baghdad\"}",
        "X-Request-Lang" to "ar",
        "Accept" to "application/json",
        "Content-Type" to "application/json",
    )

    private fun captureToken(headers: Map<String, List<String>>?) {
        val xUser = headers?.entries
            ?.firstOrNull { it.key.equals("x-user", ignoreCase = true) }
            ?.value?.firstOrNull() ?: return
        runCatching {
            val token = mapper.readTree(xUser).path("token").asText(null)
            if (!token.isNullOrBlank()) bearerToken = token
        }
    }

    // نفس X-Client-Token الذي يرسله مشغّل الموقع قبل حصوله على
    // توكن: "<unix>,<md5(unix معكوسًا)>". بدونه قد ترد الواجهة
    // «invalid token» أو محتوى عامًا مكررًا لبعض الشبكات/المناطق.
    private fun clientToken(): String {
        val unix = (System.currentTimeMillis() / 1000).toString()
        val digest = MessageDigest.getInstance("MD5")
            .digest(unix.reversed().toByteArray(Charsets.UTF_8))
        val hex = digest.joinToString("") { "%02x".format(it) }
        return "$unix,$hex"
    }

    /** طلب واحد للواجهة مع تجديد التوكن عند الحاجة. يعيد عقدة data. */
    private suspend fun api(
        path: String,
        payload: Map<String, Any>? = null,
        extraHeaders: Map<String, String> = emptyMap(),
        retry: Boolean = true,
    ): JsonNode {
        val headers = baseHeaders()
        val token = bearerToken
        if (token != null) {
            headers["Authorization"] = "Bearer $token"
        } else {
            headers["X-Client-Token"] = clientToken()
        }
        headers.putAll(extraHeaders)
        val url = "$apiBase$path"
        // مهلة طويلة وإعادة محاولة واحدة: رد الرئيسية كبير (~1.2MB)
        // والشبكات البطيئة كانت تقطع الطلب قبل اكتماله.
        val response = try {
            if (payload == null) {
                app.get(url, headers = headers, cacheTime = 0, timeout = 60)
            } else {
                app.post(url, headers = headers, json = payload, cacheTime = 0, timeout = 60)
            }
        } catch (e: Exception) {
            if (payload == null) {
                app.get(url, headers = headers, cacheTime = 0, timeout = 60)
            } else {
                app.post(url, headers = headers, json = payload, cacheTime = 0, timeout = 60)
            }
        }
        captureToken(response.headers.toMultimap())
        val root = mapper.readTree(response.text)
        val message = root.path("message").asText("")
        if (retry && message.contains("invalid token", ignoreCase = true)) {
            bearerToken = null
            return api(path, payload, extraHeaders, retry = false)
        }
        return root.path("data")
    }

    // أقسام الصفحة الرئيسية بأسمائها الإنجليزية كما بالموقع
    // (بطلب المستخدم)، وكل قسم يُجلب على حدة من نقطة نهايته
    // الخاصة بدل تقطيع رد /home الكبير: رد الرئيسية قد يرجع
    // محتوى متشابهًا لأغلب الأقسام ببعض المناطق/الشبكات، بينما
    // ranking-list/content بمعرّف القسم وsubject/filter بالقناة/
    // النوع يعطيان أعمال القسم الفعلية المختلفة (تداخل مقاس حيًا
    // ~0.5% بمتوسطه). كل طلب صغير (~35KB) فلا ترجع مهلة الاتصال.
    // مفتاح البيانات: rank:<id> أو filter:<channelId>[:<genre>].
    override val mainPage = mainPageOf(
        "rank:2529702013798074864" to "New Releases",
        "rank:8109661952110199232" to "Hot Returnings",
        "rank:1232643093049001320" to "Popular Series",
        "filter:1" to "Popular Movie",
        "rank:997144265920760504" to "Hollywood Movies",
        "rank:7269188813871016696" to "Action Movies",
        "rank:8614980535946986176" to "Horror Movies",
        "rank:4380734070238626200" to "K-Drama",
        "rank:173752404280836544" to "C-Drama",
        "filter:1006" to "Anime",
        "rank:8785384881686725944" to "Comedy",
        "rank:6978603205429526968" to "Action & Thriller",
        "filter:1:Romance" to "Romantic Movie",
        "rank:7219449993227633120" to "Epic Fantasy",
        "rank:7317586330186645624" to "Superhero Series",
    )

    // معرّف القسم داخل رد /home احتياطًا فقط إن فشل جلبه على حدة.
    private val homeFallbackIds: Map<String, String> = mapOf(
        "filter:1" to "2:70",
        "filter:1006" to "2:81",
        "filter:1:Romance" to "2:75",
    )

    private fun JsonNode.textOrNull(field: String): String? =
        path(field).takeIf { !it.isMissingNode && !it.isNull }?.asText()?.takeIf { it.isNotBlank() }

    private fun subjectToSearchResponse(subject: JsonNode): SearchResponse? {
        val title = subject.textOrNull("title") ?: return null
        val detailPath = subject.textOrNull("detailPath") ?: return null
        val subjectId = subject.textOrNull("subjectId") ?: return null
        val type = subject.path("subjectType").asInt(1)
        val url = "$mainUrl/detail/$detailPath?id=$subjectId"
        val poster = subject.path("cover").textOrNull("url")
        val year = subject.textOrNull("releaseDate")?.take(4)?.toIntOrNull()
        val score = subject.textOrNull("imdbRatingValue")?.toDoubleOrNull()
        return if (type == 1) {
            newMovieSearchResponse(title, url, TvType.Movie, fix = false) {
                this.posterUrl = poster
                this.year = year
                this.score = score?.let { Score.from10(it) }
            }
        } else {
            newTvSeriesSearchResponse(title, url, TvType.TvSeries, fix = false) {
                this.posterUrl = poster
                this.year = year
                this.score = score?.let { Score.from10(it) }
            }
        }
    }

    // رد /home يبقى احتياطًا فقط (مشترك ومخزّن) إن فشل جلب قسم
    // على حدة؛ ليس المصدر الأساسي بعد الآن.
    private val homeMutex = Mutex()
    @Volatile
    private var homeCache: JsonNode? = null
    @Volatile
    private var homeCacheAt: Long = 0

    private suspend fun homeData(): JsonNode {
        homeCache?.let {
            if (System.currentTimeMillis() - homeCacheAt < 10 * 60 * 1000) return it
        }
        return homeMutex.withLock {
            val cached = homeCache
            if (cached != null && System.currentTimeMillis() - homeCacheAt < 10 * 60 * 1000) {
                cached
            } else {
                val fresh = api("/home?host=$host")
                homeCache = fresh
                homeCacheAt = System.currentTimeMillis()
                fresh
            }
        }
    }

    // كاش لكل قسم على حدة (10 دقائق) وقفل لكل قسم، حتى لا تتكرر
    // الطلبات عند إعادة فتح الرئيسية ولا تتعطل الأقسام ببعضها.
    private val sectionCache = ConcurrentHashMap<String, Pair<Long, List<SearchResponse>>>()
    private val sectionMutexes = ConcurrentHashMap<String, Mutex>()

    private suspend fun fetchSection(dataKey: String): List<SearchResponse> {
        val parts = dataKey.split(":")
        val items: List<JsonNode> = when (parts.getOrNull(0)) {
            "rank" -> api(
                "/ranking-list/content?id=${parts.getOrNull(1)}&page=1&perPage=20"
            ).path("subjectList").toList()
            "filter" -> {
                val payload = mutableMapOf<String, Any>(
                    "channelId" to (parts.getOrNull(1)?.toIntOrNull() ?: 1),
                    "page" to 1,
                    "perPage" to 20,
                )
                parts.getOrNull(2)?.let { payload["genre"] = it }
                api("/subject/filter", payload).path("items").toList()
            }
            else -> emptyList()
        }
        return items.mapNotNull { subjectToSearchResponse(it) }
            .distinctBy { it.url }
    }

    private suspend fun homeFallback(dataKey: String): List<SearchResponse> {
        val homeId = homeFallbackIds[dataKey]
            ?: dataKey.removePrefix("rank:").let { "1:$it" }
        val (wantType, wantId) = homeId.split(":", limit = 2)
            .let { it.getOrNull(0) to it.getOrNull(1) }
        val matched = homeData().path("operatingList").firstOrNull {
            it.path("itemDataType").asText() == wantType &&
                it.path("itemDataId").asText() == wantId &&
                it.path("subjects").size() > 0
        }
        return matched?.path("subjects")
            ?.mapNotNull { subjectToSearchResponse(it) }
            ?.distinctBy { it.url }
            ?: emptyList()
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val key = request.data
        sectionCache[key]?.let { (at, items) ->
            if (System.currentTimeMillis() - at < 10 * 60 * 1000) {
                return newHomePageResponse(request, items, hasNext = false)
            }
        }
        val mutex = sectionMutexes.getOrPut(key) { Mutex() }
        val items = mutex.withLock {
            val cached = sectionCache[key]
            if (cached != null && System.currentTimeMillis() - cached.first < 10 * 60 * 1000) {
                cached.second
            } else {
                val fresh = runCatching { fetchSection(key) }.getOrNull()
                    ?.takeIf { it.isNotEmpty() }
                    ?: runCatching { homeFallback(key) }.getOrNull()
                    ?: emptyList()
                if (fresh.isNotEmpty()) {
                    sectionCache[key] = System.currentTimeMillis() to fresh
                }
                fresh
            }
        }
        return newHomePageResponse(request, items, hasNext = false)
    }

    override suspend fun search(query: String, page: Int): SearchResponseList {
        val payload = mapOf<String, Any>("keyword" to query, "page" to page, "perPage" to 24)
        val data = api("/subject/search?host=$host", payload)
        val items = (data.path("items").takeIf { it.size() > 0 } ?: data.path("list"))
            .mapNotNull { subjectToSearchResponse(it) }
            .distinctBy { it.url }
        val total = data.path("pager").path("totalCount").asInt(items.size)
        return newSearchResponseList(items, hasNext = page * 24 < total)
    }

    override suspend fun search(query: String): List<SearchResponse> =
        search(query, 1).items

    private fun detailPathOf(url: String): String =
        url.substringAfter("/detail/").substringBefore("?").substringBefore("/")

    override suspend fun load(url: String): LoadResponse? {
        val detailPath = detailPathOf(url)
        val data = api("/detail?detailPath=${URLEncoder.encode(detailPath, "UTF-8")}&host=$host")
        val subject = data.path("subject")
        val title = subject.textOrNull("title") ?: return null
        val subjectId = subject.textOrNull("subjectId") ?: return null
        val type = subject.path("subjectType").asInt(1)
        val poster = subject.path("cover").textOrNull("url")
        val plot = subject.textOrNull("description")
        val year = subject.textOrNull("releaseDate")?.take(4)?.toIntOrNull()
        val score = subject.textOrNull("imdbRatingValue")?.toDoubleOrNull()
        val tags = subject.textOrNull("genre")
            ?.split(",", "،")?.map { it.trim() }?.filter { it.isNotEmpty() }
        val durationMin = subject.path("duration").asInt(0).takeIf { it > 0 }?.div(60)

        return if (type == 1) {
            newMovieLoadResponse(
                title, url, TvType.Movie,
                dataUrl = "$subjectId|$detailPath|0|0",
            ) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.score = score?.let { Score.from10(it) }
                this.tags = tags
                this.duration = durationMin
            }
        } else {
            val seasons = data.path("resource").path("seasons")
            val episodes = mutableListOf<com.lagradost.cloudstream3.Episode>()
            if (seasons.isArray && seasons.size() > 0) {
                for (season in seasons) {
                    val se = season.path("se").asInt(1)
                    val maxEp = season.path("maxEp").asInt(0)
                    for (ep in 1..maxEp) {
                        episodes += newEpisode("$subjectId|$detailPath|$se|$ep", {
                            this.name = "الحلقة $ep"
                            this.season = se
                            this.episode = ep
                            this.posterUrl = poster
                        }, fix = false)
                    }
                }
            }
            if (episodes.isEmpty()) {
                episodes += newEpisode("$subjectId|$detailPath|1|1", {
                    this.name = "الحلقة 1"
                    this.season = 1
                    this.episode = 1
                    this.posterUrl = poster
                }, fix = false)
            }
            newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
                this.posterUrl = poster
                this.plot = plot
                this.year = year
                this.score = score?.let { Score.from10(it) }
                this.tags = tags
                this.duration = durationMin
            }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit,
    ): Boolean {
        val parts = data.split("|")
        if (parts.size < 4) return false
        val subjectId = parts[0]
        val detailPath = parts[1]
        val se = parts[2].toIntOrNull() ?: 0
        val ep = parts[3].toIntOrNull() ?: 0

        val domain = runCatching {
            api("/media-player/get-domain?host=$host").asText("").trim().trimEnd('/')
        }.getOrNull()?.takeIf { it.startsWith("http") } ?: "https://netfilm.world"
        val referer = "$domain/spa/videoPlayPage/movies/$detailPath" +
            "?id=$subjectId&type=/movie/detail&detailSe=$se&detailEp=$ep&lang=ar"

        val play = api(
            "/subject/play?subjectId=$subjectId&se=$se&ep=$ep" +
                "&detailPath=${URLEncoder.encode(detailPath, "UTF-8")}&host=$host",
            extraHeaders = mapOf("Referer" to referer),
        )
        if (!play.path("hasResource").asBoolean(false)) return false

        var found = false
        var firstStreamId: String? = null
        var firstFormat = "MP4"
        for (stream in play.path("streams")) {
            val streamUrl = stream.textOrNull("url") ?: continue
            val quality = stream.path("resolutions").asInt(0)
            if (firstStreamId == null) {
                firstStreamId = stream.textOrNull("id")
                firstFormat = stream.textOrNull("format") ?: "MP4"
            }
            callback(
                newExtractorLink(
                    source = name,
                    name = "MovieBox ${quality}p",
                    url = streamUrl,
                    type = ExtractorLinkType.VIDEO,
                ) {
                    this.referer = referer
                    this.quality = quality
                    this.headers = mapOf(
                        "Referer" to referer,
                        "User-Agent" to baseHeaders()["User-Agent"].orEmpty(),
                    )
                }
            )
            found = true
        }
        for (dash in play.path("dash")) {
            val dashUrl = dash.textOrNull("url") ?: continue
            if (firstStreamId == null) {
                firstStreamId = dash.textOrNull("id")
                firstFormat = dash.textOrNull("format") ?: "DASH"
            }
            callback(
                newExtractorLink(
                    source = name,
                    name = "MovieBox DASH",
                    url = dashUrl,
                    type = ExtractorLinkType.DASH,
                ) {
                    this.referer = referer
                    this.headers = mapOf("Referer" to referer)
                }
            )
            found = true
        }
        for (hls in play.path("hls")) {
            val hlsUrl = hls.textOrNull("url") ?: continue
            callback(
                newExtractorLink(
                    source = name,
                    name = "MovieBox HLS",
                    url = hlsUrl,
                    type = ExtractorLinkType.M3U8,
                ) {
                    this.referer = referer
                    this.headers = mapOf("Referer" to referer)
                }
            )
            found = true
        }

        // ترجمات إن وفّرها الموقع لهذه الحلقة.
        // العربية أولًا دائمًا وباسم «العربية» الصريح: الموقع يسميها
        // «اَلْعَرَبِيَّةُ» بالتشكيل، والتسمية الصريحة تجعل التطبيق
        // يتعرف عليها كعربية (ar) في الاختيار التلقائي وقائمة
        // الترجمات. بقية اللغات تبقى كلها بترتيب الموقع بعدها.
        val streamId = firstStreamId
        if (streamId != null) {
            runCatching {
                val captions = api(
                    "/subject/caption?format=$firstFormat&id=$streamId" +
                        "&subjectId=$subjectId&detailPath=${URLEncoder.encode(detailPath, "UTF-8")}&host=$host"
                ).path("captions").toList()
                fun isArabic(caption: JsonNode): Boolean {
                    if (caption.textOrNull("lan")?.lowercase() == "ar") return true
                    val name = caption.textOrNull("lanName") ?: return false
                    // إزالة التشكيل العربي قبل المقارنة
                    val stripped = name.replace(Regex("[\\u064B-\\u0652]"), "")
                    return stripped.contains("العربية") ||
                        name.equals("Arabic", ignoreCase = true)
                }
                val ordered = captions.filter { isArabic(it) } +
                    captions.filterNot { isArabic(it) }
                for (caption in ordered) {
                    val captionUrl = caption.textOrNull("url") ?: continue
                    val langName = if (isArabic(caption)) {
                        "العربية"
                    } else {
                        caption.textOrNull("lanName")
                            ?: caption.textOrNull("lan") ?: continue
                    }
                    subtitleCallback(newSubtitleFile(langName, captionUrl))
                }
            }
        }
        return found
    }
}
