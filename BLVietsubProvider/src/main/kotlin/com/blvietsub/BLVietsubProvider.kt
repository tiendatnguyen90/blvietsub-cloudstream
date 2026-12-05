package com.blvietsub

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.utils.*
import kotlinx.coroutines.sync.Mutex
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import java.net.URLDecoder
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap

class BLVietsubProvider : MainAPI() {
    override var mainUrl = "https://www.blvietsub.vip"
    override var name = "BLVietsub"
    override val hasMainPage = true
    override var lang = "vi"
    override val hasDownloadSupport = true
    override val supportedTypes = setOf(
        TvType.AsianDrama,
        TvType.TvSeries,
        TvType.Movie
    )

    private val v19Api = "https://blvietsub-v19-api.yaoivn.workers.dev"
    private val jsonMediaType = "application/json; charset=utf-8".toMediaType()
    private val cfKiller by lazy { CloudflareKiller() }

    // Cache session_token theo movieId -> (token, expiryMs) và khóa chống mở trùng WebView
    private val sessionCache = ConcurrentHashMap<String, Pair<String, Long>>()
    private val sessionMutex = Mutex()

    override val mainPage = run {
        val pages = mutableListOf<Pair<String, String>>()

        // 1. Mới cập nhật
        pages.add("$mainUrl/feeds/posts/default?alt=json&max-results=20" to "Mới Cập Nhật")

        // 2. Phim theo Quốc gia
        pages.addAll(
            listOf(
                "$mainUrl/feeds/posts/default/-/thai-lan?alt=json&max-results=20" to "Quốc Gia - Thái Lan",
                "$mainUrl/feeds/posts/default/-/my?alt=json&max-results=20" to "Quốc Gia - Mỹ",
                "$mainUrl/feeds/posts/default/-/han-quoc?alt=json&max-results=20" to "Quốc Gia - Hàn Quốc",
                "$mainUrl/feeds/posts/default/-/nhat-ban?alt=json&max-results=20" to "Quốc Gia - Nhật Bản",
                "$mainUrl/feeds/posts/default/-/trung-quoc?alt=json&max-results=20" to "Quốc Gia - Trung Quốc",
                "$mainUrl/feeds/posts/default/-/dai-loan?alt=json&max-results=20" to "Quốc Gia - Đài Loan"
            )
        )

        // 3. Phim theo năm (từ 2026 đến 2007)
        for (year in 2026 downTo 2007) {
            pages.add("$mainUrl/feeds/posts/default/-/$year?alt=json&max-results=20" to "Phim Năm $year")
        }

        mainPageOf(*pages.toTypedArray())
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val startIndex = (page - 1) * 20 + 1
        val url = "${request.data}&start-index=$startIndex"
        val json = app.get(url).text
        val items = parseBloggerFeed(json)
        return newHomePageResponse(request.name, items, hasNext = items.size >= 20)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val url = "$mainUrl/feeds/posts/default?alt=json&q=$encoded&max-results=25"
        return parseBloggerFeed(app.get(url).text)
    }

    private fun parseBloggerFeed(jsonText: String): List<SearchResponse> {
        if (jsonText.trim().startsWith("<")) return emptyList()

        val results = mutableListOf<SearchResponse>()
        val root = JSONObject(jsonText)
        val entries = root.optJSONObject("feed")?.optJSONArray("entry") ?: return results

        for (i in 0 until entries.length()) {
            val entry = entries.getJSONObject(i)
            val rawTitle = entry.optJSONObject("title")?.optString("\$t") ?: continue
            val title = cleanTitle(rawTitle)

            var postUrl = ""
            val links = entry.optJSONArray("link")
            if (links != null) {
                for (j in 0 until links.length()) {
                    val linkObj = links.getJSONObject(j)
                    if (linkObj.optString("rel") == "alternate") {
                        postUrl = linkObj.optString("href")
                        break
                    }
                }
            }
            if (postUrl.isBlank()) continue

            val bodyHtml = entry.optJSONObject("content")?.optString("\$t")
                ?: entry.optJSONObject("summary")?.optString("\$t")
                ?: ""

            val poster = extractBestPoster(
                bodyHtml = bodyHtml,
                fallbackThumb = entry.optJSONObject("media\$thumbnail")?.optString("url")
            )

            results.add(
                newTvSeriesSearchResponse(title, postUrl, TvType.AsianDrama) {
                    this.posterUrl = poster
                }
            )
        }
        return results
    }

    override suspend fun load(url: String): LoadResponse {
        val cleanUrl = url.substringBefore("#")
        val doc = app.get(cleanUrl, interceptor = cfKiller).document
        val contentEl = doc.selectFirst(".movie-content-1")
        val contentHtml = contentEl?.html().orEmpty()

        val rawTitle = doc.selectFirst("meta[property=og:title]")?.attr("content")
            ?: doc.selectFirst("h1.movie-title")?.text()
            ?: "Không rõ tên"
        val title = cleanTitle(rawTitle)

        val year = Regex("""\((\d{4})\)""").find(rawTitle)?.groupValues?.get(1)?.toIntOrNull()

        val poster = extractBestPoster(
            bodyHtml = contentHtml,
            fallbackThumb = doc.selectFirst("meta[property=og:image]")?.attr("content")
        )
        val backdrop = doc.selectFirst(".page-cover img")?.let {
            it.attr("data-src").ifBlank { it.attr("src") }
        }?.takeIf { it.startsWith("http") }

        val plot = Regex("""\[nd]([\s\S]*?)\[/nd]""", RegexOption.IGNORE_CASE)
            .find(contentHtml)?.groupValues?.get(1)?.let { Jsoup.parse(it).text().trim() }
            ?.takeIf { it.isNotBlank() }
            ?: doc.selectFirst("meta[property=og:description]")?.attr("content")

        val tags = doc.select(".theloai a.the-loai")
            .mapNotNull { mapLabelToVietnamese(it.attr("title").ifBlank { it.text() }) }
            .distinct()

        val actors = contentEl?.selectFirst("#thong-tin-phim [data-field=dien-vien]")
            ?.text()
            ?.split(",")
            ?.map { it.trim() }
            ?.filter { it.isNotBlank() }
            .orEmpty()

        val episodes = mutableListOf<Episode>()

        // 1. Định dạng mới V19 Cloud Player (Worker/D1)
        val cloudMovieId = doc.selectFirst(".blv-cloud-player[data-blv-movie]")
            ?.attr("data-blv-movie")
            ?.trim()

        if (!cloudMovieId.isNullOrBlank()) {
            episodes.addAll(loadV19Episodes(cleanUrl, cloudMovieId))
        }

        // 2. Định dạng cũ nhúng trực tiếp trong bài Blogger
        if (episodes.isEmpty()) {
            episodes.addAll(loadLegacyEpisodes(contentHtml))
        }

        val isMovie = tags.any { it.equals("Phim lẻ", ignoreCase = true) } && episodes.size <= 1
        return newTvSeriesLoadResponse(
            name = title,
            url = cleanUrl,
            type = if (isMovie) TvType.Movie else TvType.AsianDrama,
            episodes = episodes
        ) {
            this.posterUrl = poster
            this.backgroundPosterUrl = backdrop ?: poster
            this.year = year
            this.plot = plot
            this.tags = tags
            if (actors.isNotEmpty()) {
                this.actors = actors.map { ActorData(Actor(it)) }
            }
        }
    }

    private suspend fun loadV19Episodes(pageUrl: String, movieId: String): List<Episode> {
        val manifestUrl = "$v19Api/api/v1/movies/${URLEncoder.encode(movieId, "UTF-8")}/manifest"
        val resText = app.get(
            url = manifestUrl,
            headers = mapOf(
                "Origin" to mainUrl,
                "Referer" to "$mainUrl/"
            )
        ).text

        if (resText.trim().startsWith("<")) return emptyList()

        val root = JSONObject(resText)
        val servers = root.optJSONArray("servers") ?: return emptyList()

        val grouped = LinkedHashMap<String, Pair<String, MutableList<JSONObject>>>()

        for (i in 0 until servers.length()) {
            val server = servers.getJSONObject(i)
            val serverName = server.optString("name", "Server ${i + 1}").trim()
            val eps = server.optJSONArray("episodes") ?: continue

            for (j in 0 until eps.length()) {
                val ep = eps.getJSONObject(j)
                val epId = ep.optString("id").ifBlank { continue }
                val epLabel = ep.optString("label", "${j + 1}").trim()
                val key = normalizeEpKey(epLabel)

                val entry = grouped.getOrPut(key) { epLabel to mutableListOf() }
                entry.second.add(
                    JSONObject().apply {
                        put("server", serverName)
                        put("id", epId)
                    }
                )
            }
        }

        return grouped.values.mapIndexed { idx, (label, sources) ->
            val payload = JSONObject().apply {
                put("type", "v19")
                put("pageUrl", pageUrl)
                put("movieId", movieId)
                put("sources", JSONArray(sources))
            }.toString()

            newEpisode(payload) {
                this.name = if (label.matches(Regex("""^\d+.*"""))) "Tập $label" else label
                this.episode = Regex("""\d+""").find(label)?.value?.toIntOrNull() ?: (idx + 1)
            }
        }
    }

    private fun loadLegacyEpisodes(contentHtml: String): List<Episode> {
        val cleanText = Jsoup.parse(contentHtml.replace("<br>", "\n", ignoreCase = true)).text()
        val grouped = LinkedHashMap<String, Pair<String, MutableList<JSONObject>>>()

        var currentServer = "VIP"
        val tokenRegex = Regex("""\[br/([^\]]+)]|\[([^|\*\-\]]+)([|\*\-])(https?://[^\]]+)]""", RegexOption.IGNORE_CASE)

        tokenRegex.findAll(cleanText).forEach { match ->
            val serverGroup = match.groupValues[1]
            if (serverGroup.isNotBlank()) {
                currentServer = serverGroup.trim()
            } else {
                val label = match.groupValues[2].trim()
                val sep = match.groupValues[3]
                val epUrl = match.groupValues[4].trim()
                val mode = when (sep) {
                    "*" -> "ALO"
                    "-" -> "M3U8"
                    else -> "VIP"
                }
                val key = normalizeEpKey(label)
                val entry = grouped.getOrPut(key) { label to mutableListOf() }
                entry.second.add(
                    JSONObject().apply {
                        put("server", currentServer)
                        put("mode", mode)
                        put("url", epUrl)
                    }
                )
            }
        }

        return grouped.values.mapIndexed { idx, (label, sources) ->
            val payload = JSONObject().apply {
                put("type", "legacy")
                put("sources", JSONArray(sources))
            }.toString()

            newEpisode(payload) {
                this.name = if (label.matches(Regex("""^\d+.*"""))) "Tập $label" else label
                this.episode = Regex("""\d+""").find(label)?.value?.toIntOrNull() ?: (idx + 1)
            }
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val payload = JSONObject(data)
        val type = payload.optString("type")
        val sources = payload.optJSONArray("sources") ?: return false

        if (type == "legacy") {
            for (i in 0 until sources.length()) {
                val src = sources.getJSONObject(i)
                try {
                    resolvePlayableUrl(
                        rawUrl = src.optString("url"),
                        mode = src.optString("mode", "VIP"),
                        serverName = src.optString("server", name),
                        subtitleCallback = subtitleCallback,
                        callback = callback
                    )
                } catch (_: Exception) {
                    // Bỏ qua server lỗi để tiếp tục lấy link các server khác
                }
            }
            return true
        }

        if (type == "v19") {
            val pageUrl = payload.optString("pageUrl")
            val movieId = payload.optString("movieId")

            val cfgText = app.get(
                url = "$v19Api/api/v1/config",
                headers = mapOf("Origin" to mainUrl, "Referer" to "$mainUrl/")
            ).text
            val enforce = runCatching { JSONObject(cfgText).optBoolean("enforce", true) }.getOrDefault(true)

            var currentToken: String? = if (enforce) {
                getOrFetchTurnstileSession(pageUrl, movieId, forceRefresh = false)
            } else null

            for (i in 0 until sources.length()) {
                val src = sources.getJSONObject(i)
                val serverName = src.optString("server", name)
                val episodeId = src.optString("id")

                try {
                    var resolved = callV19Resolve(movieId, episodeId, currentToken)

                    if (resolved.first == 401 && enforce) {
                        currentToken = getOrFetchTurnstileSession(pageUrl, movieId, forceRefresh = true)
                        resolved = callV19Resolve(movieId, episodeId, currentToken)
                    }

                    val json = resolved.second ?: continue
                    val rawUrl = json.optString("url")
                    val mode = json.optString("mode", "VIP")
                    if (rawUrl.isNotBlank()) {
                        resolvePlayableUrl(rawUrl, mode, serverName, subtitleCallback, callback)
                    }
                } catch (_: Exception) {
                    // Bỏ qua server lỗi để tiếp tục lấy link các server khác
                }
            }
            return true
        }

        return false
    }

    private suspend fun getOrFetchTurnstileSession(
        pageUrl: String,
        movieId: String,
        forceRefresh: Boolean
    ): String? {
        sessionMutex.lock()
        try {
            if (!forceRefresh) {
                val cached = sessionCache[movieId]
                if (cached != null && System.currentTimeMillis() < cached.second - 30_000L) {
                    return cached.first
                }
            } else {
                sessionCache.remove(movieId)
            }

            val hookScript = """
                (function() {
                  if (window.__blvSessionHooked) return;
                  window.__blvSessionHooked = true;
                  var sent = false;
                  function emit(token, exp) {
                    if (sent || !token) return;
                    sent = true;
                    var img = new Image();
                    img.src = 'https://blv-session.local/?token=' + encodeURIComponent(token) + '&exp=' + (exp || 600);
                  }
                  var origFetch = window.fetch;
                  window.fetch = function(input, init) {
                    var url = (typeof input === 'string') ? input : (input && input.url ? input.url : '');
                    try {
                      if (url.indexOf('/api/v1/resolve') !== -1 && init && init.body) {
                        var req = JSON.parse(init.body);
                        if (req && req.session_token) emit(req.session_token, 600);
                      }
                    } catch(e) {}
                    var p = origFetch.apply(this, arguments);
                    if (url.indexOf('/api/v1/session') !== -1) {
                      p.then(function(res) {
                        return res.clone().json().then(function(d) {
                          if (d && d.session_token) emit(d.session_token, d.expires_in || 600);
                        });
                      }).catch(function(){});
                    }
                    return p;
                  };
                  function trigger() {
                    if (sent) return;
                    var btn = document.querySelector('.blv-cloud-player button.episode');
                    if (btn && !btn.disabled) { btn.click(); return; }
                    var watch = document.querySelector('.xemvideo');
                    if (watch) watch.click();
                  }
                  trigger();
                  var tries = 0;
                  var iv = setInterval(function() {
                    tries++;
                    if (sent || tries > 25) { clearInterval(iv); return; }
                    trigger();
                  }, 800);
                })();
            """.trimIndent()

            return try {
                val resolver = WebViewResolver(
                    interceptUrl = Regex("""blv-session\.local"""),
                    useOkhttp = false,
                    script = hookScript,
                    timeout = 25_000L
                )
                val res = app.get(pageUrl, interceptor = resolver)
                val capturedUrl = res.url
                val tokenMatch = Regex("""[?&]token=([^&]+)""").find(capturedUrl)?.groupValues?.get(1)
                val expSec = Regex("""[?&]exp=(\d+)""").find(capturedUrl)?.groupValues?.get(1)?.toLongOrNull() ?: 600L

                if (!tokenMatch.isNullOrBlank()) {
                    val decoded = URLDecoder.decode(tokenMatch, "UTF-8")
                    sessionCache[movieId] = decoded to (System.currentTimeMillis() + expSec * 1000L)
                    decoded
                } else null
            } catch (_: Exception) {
                null
            }
        } finally {
            sessionMutex.unlock()
        }
    }

    private suspend fun callV19Resolve(
        movieId: String,
        episodeId: String,
        sessionToken: String?
    ): Pair<Int, JSONObject?> {
        val bodyJson = JSONObject().apply {
            put("movie_id", movieId)
            put("episode_id", episodeId)
            if (!sessionToken.isNullOrBlank()) put("session_token", sessionToken)
        }.toString()

        val response = app.post(
            url = "$v19Api/api/v1/resolve",
            headers = mapOf(
                "Content-Type" to "application/json",
                "Origin" to mainUrl,
                "Referer" to "$mainUrl/"
            ),
            requestBody = bodyJson.toRequestBody(jsonMediaType)
        )

        val parsed = runCatching { JSONObject(response.text) }.getOrNull()
        return response.code to parsed
    }

    private suspend fun resolvePlayableUrl(
        rawUrl: String,
        mode: String,
        serverName: String,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ) {
        val url = rawUrl.trim()
        if (url.isBlank()) return

        if (mode.equals("M3U8", ignoreCase = true) || url.contains(".m3u8", ignoreCase = true)) {
            M3u8Helper.generateM3u8(
                source = "$name - $serverName",
                streamUrl = url,
                referer = "$mainUrl/"
            ).forEach(callback)
            return
        }

        val embedUrl = if (mode.equals("VIP", ignoreCase = true)) transformApiPlayerUrl(url) else url

        val extractorCandidate = if (embedUrl.contains("vkvideo.ru", ignoreCase = true)) {
            embedUrl.replace("vkvideo.ru", "vk.com", ignoreCase = true)
        } else {
            embedUrl
        }

        val extracted = loadExtractor(extractorCandidate, "$mainUrl/", subtitleCallback, callback)
        if (!extracted) {
            sniffStreamWithWebView(embedUrl, serverName, callback)
        }
    }

    private fun transformApiPlayerUrl(raw: String): String {
        val link = raw
        return when {
            link.contains("vkvideo.ru", ignoreCase = true) || link.contains("vk.com", ignoreCase = true) -> {
                val m = Regex("""video(-?\d+)_(\d+)""").find(link)
                if (m != null) {
                    val host = if (link.contains("vkvideo.ru", ignoreCase = true)) "vkvideo.ru" else "vk.com"
                    "https://$host/video_ext.php?oid=${m.groupValues[1]}&id=${m.groupValues[2]}&hd=3"
                } else link
            }
            link.contains("ok.ru", ignoreCase = true) -> {
                link.replace("/video/editor/", "/videoembed/", ignoreCase = true)
                    .replace("/video/", "/videoembed/", ignoreCase = true)
            }
            link.contains("dailymotion.com", ignoreCase = true) || link.contains("dai.ly", ignoreCase = true) -> {
                val id = Regex("""(?:dailymotion\.com/(?:embed/)?video/|dai\.ly/)([^/?&#]+)""", RegexOption.IGNORE_CASE)
                    .find(link)?.groupValues?.get(1)
                if (id != null) "https://www.dailymotion.com/embed/video/$id" else link
            }
            link.contains("drive.google.com", ignoreCase = true) || link.contains("docs.google.com", ignoreCase = true) -> {
                link.replace("/view", "/preview", ignoreCase = true)
            }
            link.contains("youtube.com", ignoreCase = true) || link.contains("youtu.be", ignoreCase = true) -> {
                link.replace("watch?v=", "embed/", ignoreCase = true)
                    .replace("youtu.be/", "www.youtube.com/embed/", ignoreCase = true)
            }
            else -> link
        }
    }

    private suspend fun sniffStreamWithWebView(
        embedUrl: String,
        serverName: String,
        callback: (ExtractorLink) -> Unit
    ) {
        try {
            val resolver = WebViewResolver(
                interceptUrl = Regex("""(\.m3u8|\.mp4|master\.txt|playlist\.m3u8|videoplayback)""", RegexOption.IGNORE_CASE),
                useOkhttp = false,
                timeout = 18_000L
            )
            val resolved = app.get(embedUrl, referer = "$mainUrl/", interceptor = resolver)
            val streamUrl = resolved.url
            if (streamUrl.isBlank() || streamUrl == embedUrl || streamUrl.contains("cloudflare")) return

            if (streamUrl.contains(".m3u8", ignoreCase = true)) {
                M3u8Helper.generateM3u8(
                    source = "$name - $serverName",
                    streamUrl = streamUrl,
                    referer = embedUrl
                ).forEach(callback)
            } else {
                callback.invoke(
                    newExtractorLink(
                        source = "$name - $serverName",
                        name = "$name ($serverName)",
                        url = streamUrl,
                        type = ExtractorLinkType.VIDEO
                    ) {
                        this.referer = embedUrl
                        this.quality = Qualities.Unknown.value
                    }
                )
            }
        } catch (_: Exception) {
            // Bỏ qua server lỗi để giữ các server còn lại hoạt động bình thường
        }
    }

    private fun extractBestPoster(bodyHtml: String, fallbackThumb: String?): String? {
        val tmdbMatch = Regex("""https?://image\.tmdb\.org/t/p/(?:original|w\d+)/[A-Za-z0-9._-]+""")
            .find(bodyHtml)?.value
        if (tmdbMatch != null) {
            return tmdbMatch.replace(Regex("""/t/p/(?:original|w\d+)/"""), "/t/p/w500/")
        }

        val firstImg = Jsoup.parse(bodyHtml)
            .select("img:not(#thumbnail-phim)")
            .firstOrNull()
            ?.let { it.attr("data-src").ifBlank { it.attr("src") } }
            ?.takeIf { it.startsWith("http") && !it.contains("blogger_img_proxy") }

        if (firstImg != null) return firstImg

        return fallbackThumb
            ?.replace(Regex("""/s\d+(-c)?/"""), "/s720/")
            ?.replace(Regex("""=(?:s\d+|w\d+-h\d+)[^&]*$"""), "=w500")
    }

    private fun cleanTitle(raw: String): String {
        return raw.trim()
            .removePrefix("[")
            .removeSuffix("]")
            .replace(Regex("""\s+"""), " ")
            .trim()
    }

    private fun normalizeEpKey(label: String): String {
        return label.lowercase()
            .replace(Regex("""^(tập|tap|ep|episode)\s*"""), "")
            .replace(Regex("""\s+"""), " ")
            .trim()
    }

    private fun mapLabelToVietnamese(slug: String): String? {
        val map = mapOf(
            "phim-tinh-cam" to "Tình Cảm",
            "phim-tam-ly" to "Tâm Lý",
            "phim-hai-huoc" to "Hài Hước",
            "phim-thanh-xuan" to "Thanh Xuân",
            "phim-sieu-nhien" to "Siêu Nhiên",
            "phim-bi-an" to "Bí Ẩn",
            "phim-doi-song" to "Đời Sống",
            "phim-co-trang" to "Cổ Trang",
            "phim-hanh-dong" to "Hành Động",
            "phim-the-thao" to "Thể Thao",
            "phim-kinh-di" to "Kinh Dị",
            "phim-truong-hoc" to "Trường Học",
            "phim-am-nhac" to "Âm Nhạc",
            "phim-toi-pham" to "Tội Phạm",
            "phim-am-thuc" to "Ẩm Thực",
            "phim-lich-su" to "Lịch Sử",
            "phim-tinh-ban" to "Tình Bạn",
            "phim-gia-dinh" to "Gia Đình",
            "phim-phieu-luu" to "Phiêu Lưu",
            "phim-y-hoc" to "Y Học",
            "phim-bo" to "Phim Bộ",
            "phim-le" to "Phim Lẻ",
            "thai-lan" to "Thái Lan",
            "han-quoc" to "Hàn Quốc",
            "nhat-ban" to "Nhật Bản",
            "dai-loan" to "Đài Loan",
            "trung-quoc" to "Trung Quốc",
            "viet-nam" to "Việt Nam",
            "my" to "Mỹ"
        )
        return map[slug.lowercase().trim()]
    }
}
