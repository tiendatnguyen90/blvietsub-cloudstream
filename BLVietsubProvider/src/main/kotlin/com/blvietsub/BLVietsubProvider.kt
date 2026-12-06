package com.blvietsub

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.network.CloudflareKiller
import com.lagradost.cloudstream3.network.WebViewResolver
import com.lagradost.cloudstream3.utils.*
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.Jsoup
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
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
    private val desktopUa =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    private val cfKiller by lazy { CloudflareKiller() }

    private data class V19Session(
        val token: String,
        val expiryMs: Long,
        val userAgent: String?
    )

    private val sessionCache = ConcurrentHashMap<String, V19Session>()
    private val nextPageCache = ConcurrentHashMap<String, String>()

    override val mainPage = run {
        val pages = mutableListOf<Pair<String, String>>()

        pages.add("$mainUrl/search?max-results=20" to "Mới Cập Nhật")

        pages.addAll(
            listOf(
                "$mainUrl/search/label/thai-lan?max-results=20" to "Quốc Gia - Thái Lan",
                "$mainUrl/search/label/my?max-results=20" to "Quốc Gia - Mỹ",
                "$mainUrl/search/label/han-quoc?max-results=20" to "Quốc Gia - Hàn Quốc",
                "$mainUrl/search/label/nhat-ban?max-results=20" to "Quốc Gia - Nhật Bản",
                "$mainUrl/search/label/trung-quoc?max-results=20" to "Quốc Gia - Trung Quốc",
                "$mainUrl/search/label/dai-loan?max-results=20" to "Quốc Gia - Đài Loan"
            )
        )

        for (year in 2026 downTo 2007) {
            pages.add("$mainUrl/search/label/$year?max-results=20" to "Phim Năm $year")
        }

        mainPageOf(*pages.toTypedArray())
    }

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        val targetUrl = if (page == 1) {
            request.data
        } else {
            nextPageCache["${request.name}:$page"]
                ?: return newHomePageResponse(request.name, emptyList(), hasNext = false)
        }

        var doc = app.get(targetUrl, interceptor = cfKiller).document
        var items = parseHtmlCards(doc)

        if (page == 1 && items.isEmpty() && targetUrl == "$mainUrl/search?max-results=20") {
            doc = app.get("$mainUrl/", interceptor = cfKiller).document
            items = parseHtmlCards(doc)
        }

        val nextLinkEl: Element? = doc.selectFirst("#blog-pager-older-link a")
            ?: doc.selectFirst("a.blog-pager-older-link")
            ?: doc.selectFirst("#blog-pager a[href*=updated-max]")
        val nextHref = nextLinkEl?.attr("href")?.trim().orEmpty()

        val hasNext = if (nextHref.isNotBlank()) {
            nextPageCache["${request.name}:${page + 1}"] = fixUrl(nextHref)
            true
        } else {
            false
        }

        return newHomePageResponse(request.name, items, hasNext = hasNext)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val doc = app.get("$mainUrl/search?q=$encoded&max-results=24", interceptor = cfKiller).document
        val htmlItems = parseHtmlCards(doc)
        if (htmlItems.isNotEmpty()) return htmlItems

        val feedUrl = "$mainUrl/feeds/posts/default?alt=json&q=$encoded&max-results=25"
        return parseBloggerFeed(app.get(feedUrl).text)
    }

    private fun parseHtmlCards(doc: Document): List<SearchResponse> {
        val results = mutableListOf<SearchResponse>()
        val seenUrls = HashSet<String>()

        val mainBlog: Element? = doc.selectFirst("#main-blog")
        val cards = if (mainBlog != null) {
            mainBlog.select(".phimitem")
        } else {
            doc.select(".phimitem")
        }

        for (card: Element in cards) {
            val linkEl: Element? = card.selectFirst("a.lable-about[href]") ?: card.selectFirst("a[href]")
            val rawHref = linkEl?.attr("href")?.trim().orEmpty()
            if (rawHref.isBlank()) continue

            val postUrl = fixUrl(rawHref)
            if (!seenUrls.add(postUrl)) continue

            val titleViEl: Element? = card.selectFirst(".title-vi")
            val titleHomeEl: Element? = card.selectFirst(".lable-home")
            val rawTitle = when {
                titleViEl != null && titleViEl.text().isNotBlank() -> titleViEl.text()
                titleHomeEl != null && titleHomeEl.text().isNotBlank() -> titleHomeEl.text()
                else -> linkEl?.attr("title").orEmpty()
            }
            val title = cleanTitle(rawTitle)
            if (title.isBlank()) continue

            val poster = extractCardPoster(card)

            results.add(
                newTvSeriesSearchResponse(title, postUrl, TvType.AsianDrama) {
                    this.posterUrl = poster
                    this.posterHeaders = mapOf("Referer" to "$mainUrl/")
                }
            )
        }
        return results
    }

    private fun extractCardPoster(card: Element): String? {
        val cardHtml = card.outerHtml()

        val tmdbMatch = Regex("""https?://image\.tmdb\.org/t/p/(?:original|w\d+)/[A-Za-z0-9._-]+""")
            .find(cardHtml)?.value
        if (tmdbMatch != null) {
            return normalizePosterUrl(tmdbMatch)
        }

        val updateEl: Element? = card.selectFirst(".lable-update")
        val firstAttr = updateEl?.attr("data-blv-first-image")?.trim().orEmpty()
        if (firstAttr.startsWith("http") && !firstAttr.contains("blogger_img_proxy")) {
            return normalizePosterUrl(firstAttr)
        }

        val imgEl: Element? = card.selectFirst(".lable-img img") ?: card.selectFirst("img")
        if (imgEl != null) {
            val candidates = listOf(
                imgEl.attr("data-blv-direct"),
                imgEl.attr("data-original"),
                imgEl.attr("data-src"),
                imgEl.attr("src")
            )
            for (c in candidates) {
                val u = c.trim()
                if (u.startsWith("http")) return normalizePosterUrl(u)
                if (u.startsWith("//")) return normalizePosterUrl("https:$u")
            }
        }

        if (firstAttr.startsWith("http")) return normalizePosterUrl(firstAttr)
        return null
    }

    private fun normalizePosterUrl(rawUrl: String): String {
        val url = rawUrl.trim()
        if (url.contains("image.tmdb.org")) {
            return url.replace(Regex("""/t/p/(?:original|w\d+)/"""), "/t/p/w500/")
        }
        if (url.contains("blogger_img_proxy")) {
            return url.replace(Regex("""=s72[^&]*$"""), "")
        }
        return url
            .replace(Regex("""/s\d+(-c)?/"""), "/s720/")
            .replace(Regex("""=(?:s\d+|w\d+-h\d+)[^&]*$"""), "=w500")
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
                    this.posterHeaders = mapOf("Referer" to "$mainUrl/")
                }
            )
        }
        return results
    }

    override suspend fun load(url: String): LoadResponse {
        val cleanUrl = url.substringBefore("#")
        val doc = app.get(cleanUrl, interceptor = cfKiller).document
        val contentEl: Element? = doc.selectFirst(".movie-content-1")
        val contentHtml = contentEl?.html().orEmpty()

        val ogTitleEl: Element? = doc.selectFirst("meta[property=og:title]")
        val h1El: Element? = doc.selectFirst("h1.movie-title")
        val rawTitle = ogTitleEl?.attr("content")?.takeIf { it.isNotBlank() }
            ?: h1El?.text()?.takeIf { it.isNotBlank() }
            ?: "Không rõ tên"
        val title = cleanTitle(rawTitle)

        val year = Regex("""\((\d{4})\)""").find(rawTitle)?.groupValues?.get(1)?.toIntOrNull()

        val ogImgEl: Element? = doc.selectFirst("meta[property=og:image]")
        val poster = extractBestPoster(
            bodyHtml = contentHtml,
            fallbackThumb = ogImgEl?.attr("content")
        )

        val coverImg: Element? = doc.selectFirst(".page-cover img")
        val backdrop = if (coverImg != null) {
            coverImg.attr("data-src").ifBlank { coverImg.attr("src") }
                .takeIf { it.startsWith("http") }
        } else {
            null
        }

        val ogDescEl: Element? = doc.selectFirst("meta[property=og:description]")
        val basePlot = Regex("""\[nd]([\s\S]*?)\[/nd]""", RegexOption.IGNORE_CASE)
            .find(contentHtml)?.groupValues?.get(1)?.let { Jsoup.parse(it).text().trim() }
            ?.takeIf { it.isNotBlank() }
            ?: ogDescEl?.attr("content").orEmpty()

        val tags = mutableListOf<String>()
        for (tagEl: Element in doc.select(".theloai a.the-loai")) {
            val slug = tagEl.attr("title").ifBlank { tagEl.text() }
            val mapped = mapLabelToVietnamese(slug)
            if (mapped != null && !tags.contains(mapped)) {
                tags.add(mapped)
            }
        }

        val actorsEl: Element? = contentEl?.selectFirst("#thong-tin-phim [data-field=dien-vien]")
        val actors = actorsEl?.text()
            ?.split(",")
            ?.map { it.trim() }
            ?.filter { it.isNotBlank() }
            .orEmpty()

        val episodes = mutableListOf<Episode>()
        var techInfo = ""

        val cloudPlayerEl: Element? = doc.selectFirst(".blv-cloud-player[data-blv-movie]")
        val cloudMovieId = cloudPlayerEl?.attr("data-blv-movie")?.trim()

        if (!cloudMovieId.isNullOrBlank()) {
            val v19Result = loadV19Episodes(cleanUrl, cloudMovieId)
            episodes.addAll(v19Result.first)
            techInfo = v19Result.second
        }

        if (episodes.isEmpty()) {
            val legacyResult = loadLegacyEpisodes(contentHtml)
            episodes.addAll(legacyResult.first)
            if (techInfo.isBlank()) techInfo = legacyResult.second
        }

        val fullPlot = if (techInfo.isNotBlank()) {
            "$basePlot\n\n[$techInfo]"
        } else {
            basePlot
        }

        val isMovie = tags.any { it.equals("Phim lẻ", ignoreCase = true) } && episodes.size <= 1
        return newTvSeriesLoadResponse(
            name = title,
            url = cleanUrl,
            type = if (isMovie) TvType.Movie else TvType.AsianDrama,
            episodes = episodes
        ) {
            this.posterUrl = poster
            this.posterHeaders = mapOf("Referer" to "$mainUrl/")
            this.backgroundPosterUrl = backdrop ?: poster
            this.year = year
            this.plot = fullPlot
            this.tags = tags
            if (actors.isNotEmpty()) {
                this.actors = actors.map { ActorData(Actor(it)) }
            }
        }
    }

    private suspend fun loadV19Episodes(pageUrl: String, movieId: String): Pair<List<Episode>, String> {
        val manifestUrl = "$v19Api/api/v1/movies/${URLEncoder.encode(movieId, "UTF-8")}/manifest"
        val res = app.get(
            url = manifestUrl,
            headers = mapOf(
                "Origin" to mainUrl,
                "Referer" to "$mainUrl/"
            )
        )
        val resText = res.text
        if (resText.trim().startsWith("<")) {
            return emptyList<Episode>() to "BLV V19: Manifest HTTP ${res.code} (HTML)"
        }

        val root = runCatching { JSONObject(resText) }.getOrNull()
            ?: return emptyList<Episode>() to "BLV V19: Manifest JSON lỗi"
        val servers = root.optJSONArray("servers")
            ?: return emptyList<Episode>() to "BLV V19: Không có server"

        val grouped = LinkedHashMap<String, Pair<String, MutableList<JSONObject>>>()
        val serverNames = mutableListOf<String>()

        for (i in 0 until servers.length()) {
            val server = servers.getJSONObject(i)
            val serverName = server.optString("name", "Server ${i + 1}").trim()
            serverNames.add(serverName)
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

        val epsList = grouped.values.mapIndexed { idx, (label, sources) ->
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

        val cfgInfo = runCatching {
            val cfg = JSONObject(
                app.get(
                    url = "$v19Api/api/v1/config",
                    headers = mapOf("Origin" to mainUrl, "Referer" to "$mainUrl/")
                ).text
            )
            "Turnstile=${cfg.optBoolean("enforce")}"
        }.getOrDefault("Turnstile=?")

        return epsList to "BLV V19 | SV: ${serverNames.joinToString(", ")} | $cfgInfo"
    }

    private fun loadLegacyEpisodes(contentHtml: String): Pair<List<Episode>, String> {
        val cleanText = Jsoup.parse(contentHtml.replace("<br>", "\n", ignoreCase = true)).text()
        val grouped = LinkedHashMap<String, Pair<String, MutableList<JSONObject>>>()
        val serverNames = LinkedHashSet<String>()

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
                serverNames.add(currentServer)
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

        val epsList = grouped.values.mapIndexed { idx, (label, sources) ->
            val payload = JSONObject().apply {
                put("type", "legacy")
                put("sources", JSONArray(sources))
            }.toString()

            newEpisode(payload) {
                this.name = if (label.matches(Regex("""^\d+.*"""))) "Tập $label" else label
                this.episode = Regex("""\d+""").find(label)?.value?.toIntOrNull() ?: (idx + 1)
            }
        }

        return epsList to "BLV Legacy | SV: ${serverNames.joinToString(", ")}"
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

        var foundAnyLink = false
        val debugLogs = mutableListOf<String>()
        val trackingCallback: (ExtractorLink) -> Unit = { link ->
            foundAnyLink = true
            callback(link)
        }

        if (type == "legacy") {
            for (i in 0 until sources.length()) {
                val src = sources.getJSONObject(i)
                val rawUrl = src.optString("url")
                val mode = src.optString("mode", "VIP")
                val serverName = src.optString("server", name)
                val ok = resolvePlayableUrl(rawUrl, mode, serverName, subtitleCallback, trackingCallback, debugLogs)
                if (!ok) debugLogs.add("$serverName:${shortHost(rawUrl)}")
            }
            if (!foundAnyLink) {
                emitDiagnosticLink("LEGACY ${debugLogs.joinToString(" | ")}", callback)
            }
            return true
        }

        if (type == "v19") {
            val pageUrl = payload.optString("pageUrl")
            val movieId = payload.optString("movieId")

            val cfgRes = app.get(
                url = "$v19Api/api/v1/config",
                headers = mapOf(
                    "Origin" to mainUrl,
                    "Referer" to "$mainUrl/"
                )
            )
            val enforce = runCatching { JSONObject(cfgRes.text).optBoolean("enforce", true) }.getOrDefault(true)
            debugLogs.add("cfg=${cfgRes.code}/enf=$enforce")

            var activeSession: V19Session? = null
            var directFallback: Pair<String, String>? = null

            if (enforce) {
                val captured = getOrFetchTurnstileSession(pageUrl, movieId, forceRefresh = false)
                activeSession = captured.first
                directFallback = captured.second
                debugLogs.add("tok=${if (activeSession != null) "OK" else "NULL"}")
            }

            for (i in 0 until sources.length()) {
                val src = sources.getJSONObject(i)
                val serverName = src.optString("server", name)
                val episodeId = src.optString("id")

                try {
                    var resolved = callV19Resolve(
                        movieId = movieId,
                        episodeId = episodeId,
                        sessionToken = activeSession?.token,
                        userAgent = activeSession?.userAgent
                    )

                    if (resolved.first == 401 && enforce) {
                        val refreshed = getOrFetchTurnstileSession(pageUrl, movieId, forceRefresh = true)
                        activeSession = refreshed.first
                        if (directFallback == null) directFallback = refreshed.second
                        resolved = callV19Resolve(
                            movieId = movieId,
                            episodeId = episodeId,
                            sessionToken = activeSession?.token,
                            userAgent = activeSession?.userAgent
                        )
                    }

                    val json = resolved.second
                    val rawUrl = json?.optString("url").orEmpty()
                    val mode = json?.optString("mode", "VIP").orEmpty().ifBlank { "VIP" }

                    if (rawUrl.isNotBlank()) {
                        val ok = resolvePlayableUrl(rawUrl, mode, serverName, subtitleCallback, trackingCallback, debugLogs)
                        if (!ok) debugLogs.add("$serverName:${shortHost(rawUrl)}")
                    } else {
                        val errMsg = json?.optString("error").orEmpty().take(20)
                        debugLogs.add("$serverName:HTTP${resolved.first}($errMsg)")
                    }
                } catch (e: Exception) {
                    debugLogs.add("$serverName:${e.javaClass.simpleName}")
                }
            }

            if (!foundAnyLink && directFallback != null) {
                val ok = resolvePlayableUrl(
                    rawUrl = directFallback.first,
                    mode = directFallback.second,
                    serverName = "Web",
                    subtitleCallback = subtitleCallback,
                    callback = trackingCallback,
                    debugLogs = debugLogs
                )
                if (!ok) debugLogs.add("Web:${shortHost(directFallback.first)}")
            }

            if (!foundAnyLink) {
                emitDiagnosticLink("V19 ${debugLogs.joinToString(" | ")}", callback)
            }
            return true
        }

        return false
    }

    private suspend fun emitDiagnosticLink(
        reason: String,
        callback: (ExtractorLink) -> Unit
    ) {
        callback(
            newExtractorLink(
                source = "DEBUG",
                name = "[DEBUG] ${reason.take(140)}",
                url = "https://127.0.0.1/blv-debug.mp4",
                type = ExtractorLinkType.VIDEO
            ) {
                this.quality = Qualities.Unknown.value
            }
        )
    }

    private suspend fun getOrFetchTurnstileSession(
        pageUrl: String,
        movieId: String,
        forceRefresh: Boolean
    ): Pair<V19Session?, Pair<String, String>?> {
        if (!forceRefresh) {
            val cached = sessionCache[movieId]
            if (cached != null && System.currentTimeMillis() < cached.expiryMs - 30_000L) {
                return cached to null
            }
        } else {
            sessionCache.remove(movieId)
        }

        val hookScript = """
            (function() {
              if (window.__blvSessionHooked) return;
              window.__blvSessionHooked = true;
              var sent = false;
              function emit(params) {
                if (sent) return;
                sent = true;
                var ua = encodeURIComponent(navigator.userAgent || '');
                var img = new Image();
                img.src = 'https://blv-session.local/?' + params + '&ua=' + ua;
              }
              var origFetch = window.fetch;
              window.fetch = function(input, init) {
                var url = (typeof input === 'string') ? input : (input && input.url ? input.url : '');
                try {
                  if (url.indexOf('/api/v1/resolve') !== -1 && init && init.body) {
                    var req = JSON.parse(init.body);
                    if (req && req.session_token) {
                      emit('token=' + encodeURIComponent(req.session_token) + '&exp=600');
                    }
                  }
                } catch(e) {}
                var p = origFetch.apply(this, arguments);
                if (url.indexOf('/api/v1/session') !== -1) {
                  p.then(function(res) {
                    return res.clone().json().then(function(d) {
                      if (d && d.session_token) {
                        emit('token=' + encodeURIComponent(d.session_token) + '&exp=' + (d.expires_in || 600));
                      }
                    });
                  }).catch(function(){});
                }
                return p;
              };
              var origTap = window.tap;
              window.tap = function(l, d) {
                if (l && !sent) {
                  emit('direct=' + encodeURIComponent(l) + '&mode=' + encodeURIComponent(d || 'VIP'));
                }
                if (typeof origTap === 'function') return origTap.apply(this, arguments);
              };
              function trigger() {
                if (sent) return;
                var list = document.querySelector('.movie-list');
                if (list) list.style.display = 'block';
                var wrap = document.querySelector('.blv19-turnstile-wrap');
                if (wrap) {
                  wrap.style.display = 'block';
                  wrap.style.minWidth = '300px';
                  wrap.style.minHeight = '70px';
                  try { wrap.scrollIntoView(); } catch(e) {}
                }
                var watch = document.querySelector('.xemvideo');
                if (watch && !window.__blvWatched) {
                  window.__blvWatched = true;
                  try { watch.click(); } catch(e) {}
                }
                var btn = document.querySelector('.blv-cloud-player button.episode');
                if (btn && !btn.disabled) {
                  try { btn.click(); } catch(e) {}
                }
              }
              trigger();
              var tries = 0;
              var iv = setInterval(function() {
                tries++;
                if (sent || tries > 35) { clearInterval(iv); return; }
                trigger();
              }, 800);
            })();
        """.trimIndent()

        return try {
            // Không ép userAgent để WebView dùng UA thật của thiết bị, tránh bị Turnstile gắn cờ bot
            val resolver = WebViewResolver(
                interceptUrl = Regex("""blv-session\.local"""),
                useOkhttp = false,
                script = hookScript,
                timeout = 35_000L
            )
            val res = app.get(pageUrl, interceptor = resolver)
            val capturedUrl = res.url

            val uaMatch = Regex("""[?&]ua=([^&]+)""").find(capturedUrl)?.groupValues?.get(1)
            val realUa = uaMatch?.let { URLDecoder.decode(it, "UTF-8") }?.takeIf { it.isNotBlank() }

            val tokenMatch = Regex("""[?&]token=([^&]+)""").find(capturedUrl)?.groupValues?.get(1)
            val expSec = Regex("""[?&]exp=(\d+)""").find(capturedUrl)?.groupValues?.get(1)?.toLongOrNull() ?: 600L

            if (!tokenMatch.isNullOrBlank()) {
                val decoded = URLDecoder.decode(tokenMatch, "UTF-8")
                val sess = V19Session(
                    token = decoded,
                    expiryMs = System.currentTimeMillis() + expSec * 1000L,
                    userAgent = realUa
                )
                sessionCache[movieId] = sess
                return sess to null
            }

            val directMatch = Regex("""[?&]direct=([^&]+)""").find(capturedUrl)?.groupValues?.get(1)
            val modeMatch = Regex("""[?&]mode=([^&]+)""").find(capturedUrl)?.groupValues?.get(1) ?: "VIP"
            if (!directMatch.isNullOrBlank()) {
                val decodedUrl = URLDecoder.decode(directMatch, "UTF-8")
                val decodedMode = URLDecoder.decode(modeMatch, "UTF-8")
                return null to (decodedUrl to decodedMode)
            }

            null to null
        } catch (_: Exception) {
            null to null
        }
    }

    private suspend fun callV19Resolve(
        movieId: String,
        episodeId: String,
        sessionToken: String?,
        userAgent: String?
    ): Pair<Int, JSONObject?> {
        val bodyJson = JSONObject().apply {
            put("movie_id", movieId)
            put("episode_id", episodeId)
            if (!sessionToken.isNullOrBlank()) put("session_token", sessionToken)
        }.toString()

        val headers = mutableMapOf(
            "Content-Type" to "application/json",
            "Origin" to mainUrl,
            "Referer" to "$mainUrl/"
        )
        if (!userAgent.isNullOrBlank()) {
            headers["User-Agent"] = userAgent
        }

        val response = app.post(
            url = "$v19Api/api/v1/resolve",
            headers = headers,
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
        callback: (ExtractorLink) -> Unit,
        debugLogs: MutableList<String>
    ): Boolean {
        val url = rawUrl.trim()
        if (url.isBlank()) return false

        var emitted = false
        val localCallback: (ExtractorLink) -> Unit = {
            emitted = true
            callback(it)
        }

        // 1. Luồng HLS (.m3u8) hoặc MP4 trực tiếp
        if (mode.equals("M3U8", ignoreCase = true) || url.contains(".m3u8", ignoreCase = true)) {
            M3u8Helper.generateM3u8(
                source = "$name - $serverName",
                streamUrl = url,
                referer = "$mainUrl/"
            ).forEach(localCallback)
            return emitted
        }
        if (url.contains(".mp4", ignoreCase = true) && !url.contains("embed")) {
            localCallback(
                newExtractorLink(
                    source = "$name - $serverName",
                    name = "$name ($serverName)",
                    url = url,
                    type = ExtractorLinkType.VIDEO
                ) {
                    this.referer = "$mainUrl/"
                    this.quality = Qualities.Unknown.value
                }
            )
            return true
        }

        val embedUrl = if (mode.equals("VIP", ignoreCase = true)) transformApiPlayerUrl(url) else url

        // 2. Giải mã trực tiếp OK.ru
        if (embedUrl.contains("ok.ru", ignoreCase = true) || embedUrl.contains("odnoklassniki.ru", ignoreCase = true)) {
            if (runCatching { extractOkRu(embedUrl, serverName, localCallback) }.getOrDefault(false)) {
                return true
            }
        }

        // 3. Giải mã trực tiếp Dailymotion
        if (embedUrl.contains("dailymotion.com", ignoreCase = true) || embedUrl.contains("dai.ly", ignoreCase = true)) {
            if (runCatching { extractDailymotion(embedUrl, serverName, localCallback) }.getOrDefault(false)) {
                return true
            }
        }

        // 4. Giải mã trực tiếp VK / VKVideo
        if (embedUrl.contains("vkvideo.ru", ignoreCase = true) || embedUrl.contains("vk.com", ignoreCase = true)) {
            if (runCatching { extractVk(embedUrl, serverName, localCallback) }.getOrDefault(false)) {
                return true
            }
        }

        // 5. Giải mã trực tiếp Dzen.ru
        if (embedUrl.contains("dzen.ru", ignoreCase = true)) {
            if (runCatching { extractDzen(embedUrl, serverName, localCallback) }.getOrDefault(false)) {
                return true
            }
        }

        // 6. Giải mã trực tiếp Blogger Video
        if (embedUrl.contains("blogger.com/video.g", ignoreCase = true)) {
            if (runCatching { extractBloggerVideo(embedUrl, serverName, localCallback) }.getOrDefault(false)) {
                return true
            }
        }

        // 7. Bộ giải mã tích hợp sẵn của Cloudstream
        val extractorCandidate = if (embedUrl.contains("vkvideo.ru", ignoreCase = true)) {
            embedUrl.replace("vkvideo.ru", "vk.com", ignoreCase = true)
        } else {
            embedUrl
        }
        runCatching {
            loadExtractor(extractorCandidate, "$mainUrl/", subtitleCallback, localCallback)
        }
        if (emitted) return true

        // 8. Dự phòng: WebView chạy ngầm bắt luồng .m3u8 / .mp4
        if (sniffStreamWithWebView(embedUrl, serverName, localCallback)) {
            return true
        }

        debugLogs.add("fail(${shortHost(embedUrl)})")
        return false
    }

    private suspend fun extractOkRu(
        embedUrl: String,
        serverName: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        var found = false
        val headers = mapOf(
            "User-Agent" to desktopUa,
            "Referer" to "https://ok.ru/"
        )
        val res = app.get(url = embedUrl, headers = headers)
        val doc = res.document
        val optionsEl: Element? = doc.selectFirst("div[data-options]")
        val optionsStr = optionsEl?.attr("data-options").orEmpty()
        if (optionsStr.isBlank()) return false

        val optionsJson = runCatching { JSONObject(optionsStr) }.getOrNull() ?: return false
        val metadataStr = optionsJson.optJSONObject("flashvars")?.optString("metadata").orEmpty()
        if (metadataStr.isBlank()) return false

        val meta = runCatching { JSONObject(metadataStr) }.getOrNull() ?: return false

        val hlsUrl = meta.optString("hlsManifestUrl")
            .ifBlank { meta.optString("hlsMasterPlaylistUrl") }
            .ifBlank { meta.optString("ondemandHls") }
        if (hlsUrl.startsWith("http")) {
            M3u8Helper.generateM3u8(
                source = "$name - $serverName (OK)",
                streamUrl = hlsUrl,
                referer = "https://ok.ru/",
                headers = headers
            ).forEach {
                found = true
                callback(it)
            }
        }

        val videos = meta.optJSONArray("videos")
        if (videos != null) {
            for (i in 0 until videos.length()) {
                val v = videos.optJSONObject(i) ?: continue
                val vUrl = v.optString("url")
                val qName = v.optString("name")
                if (!vUrl.startsWith("http")) continue
                val quality = when (qName.lowercase()) {
                    "mobile" -> 144
                    "lowest" -> 240
                    "low" -> 360
                    "sd" -> 480
                    "hd" -> 720
                    "full" -> 1080
                    "quad" -> 1440
                    "ultra" -> 2160
                    else -> Qualities.Unknown.value
                }
                found = true
                callback(
                    newExtractorLink(
                        source = "$name - $serverName (OK)",
                        name = "$name - $serverName (OK ${qName.uppercase()})",
                        url = vUrl,
                        type = ExtractorLinkType.VIDEO
                    ) {
                        this.referer = "https://ok.ru/"
                        this.headers = headers
                        this.quality = quality
                    }
                )
            }
        }
        return found
    }

    private suspend fun extractDailymotion(
        rawUrl: String,
        serverName: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        var found = false
        val id = Regex("""(?:dailymotion\.com/(?:embed/)?video/|dai\.ly/|[?&]video=)([A-Za-z0-9]+)""", RegexOption.IGNORE_CASE)
            .find(rawUrl)?.groupValues?.get(1) ?: return false

        val headers = mapOf(
            "User-Agent" to desktopUa,
            "Referer" to "https://www.dailymotion.com/"
        )
        val metaText = app.get(
            url = "https://www.dailymotion.com/player/metadata/video/$id",
            headers = headers
        ).text
        val root = runCatching { JSONObject(metaText) }.getOrNull() ?: return false
        val qualities = root.optJSONObject("qualities") ?: return false

        val m3u8Urls = LinkedHashSet<String>()
        val keys = qualities.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val arr = qualities.optJSONArray(k) ?: continue
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val type = item.optString("type")
                val u = item.optString("url")
                if (u.startsWith("http") && (type.contains("mpegURL", ignoreCase = true) || u.contains(".m3u8"))) {
                    m3u8Urls.add(u)
                }
            }
        }

        for (m3u8 in m3u8Urls) {
            M3u8Helper.generateM3u8(
                source = "$name - $serverName (DM)",
                streamUrl = m3u8,
                referer = "https://www.dailymotion.com/",
                headers = headers
            ).forEach {
                found = true
                callback(it)
            }
        }
        return found
    }

    private suspend fun extractVk(
        embedUrl: String,
        serverName: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        var found = false
        val headers = mapOf(
            "User-Agent" to desktopUa,
            "Referer" to "https://vkvideo.ru/"
        )
        val rawText = app.get(url = embedUrl, headers = headers).text
        val text = rawText
            .replace("&quot;", "\"")
            .replace("\\\"", "\"")
            .replace("\\/", "/")
            .replace("\\u0026", "&")

        val hlsRegex = Regex(""""(?:hls|hls_ondemand|hls_live)"\s*:\s*"(https?:[^"]+)"""")
        val hlsMatch = hlsRegex.find(text)?.groupValues?.get(1)
        if (!hlsMatch.isNullOrBlank()) {
            M3u8Helper.generateM3u8(
                source = "$name - $serverName (VK)",
                streamUrl = hlsMatch,
                referer = "https://vkvideo.ru/",
                headers = headers
            ).forEach {
                found = true
                callback(it)
            }
        }

        val mp4Regex = Regex(""""url(\d{3,4})"\s*:\s*"(https?:[^"]+)"""")
        mp4Regex.findAll(text).forEach { m ->
            val q = m.groupValues[1].toIntOrNull() ?: Qualities.Unknown.value
            val mp4Url = m.groupValues[2]
            if (mp4Url.startsWith("http")) {
                found = true
                callback(
                    newExtractorLink(
                        source = "$name - $serverName (VK)",
                        name = "$name - $serverName (VK ${q}p)",
                        url = mp4Url,
                        type = ExtractorLinkType.VIDEO
                    ) {
                        this.referer = "https://vkvideo.ru/"
                        this.headers = headers
                        this.quality = q
                    }
                )
            }
        }
        return found
    }

    private suspend fun extractDzen(
        embedUrl: String,
        serverName: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        var found = false
        val headers = mapOf(
            "User-Agent" to desktopUa,
            "Referer" to "https://dzen.ru/"
        )
        val text = app.get(url = embedUrl, headers = headers).text
            .replace("\\/", "/")
            .replace("\\u0026", "&")

        val m3u8Matches = Regex("""https?://[^\s"'<>]+\.m3u8[^\s"'<>]*""")
            .findAll(text)
            .map { it.value }
            .distinct()
            .toList()

        for (m3u8 in m3u8Matches) {
            M3u8Helper.generateM3u8(
                source = "$name - $serverName (Dzen)",
                streamUrl = m3u8,
                referer = "https://dzen.ru/",
                headers = headers
            ).forEach {
                found = true
                callback(it)
            }
        }
        return found
    }

    private suspend fun extractBloggerVideo(
        embedUrl: String,
        serverName: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        var found = false
        val text = app.get(url = embedUrl, headers = mapOf("Referer" to "$mainUrl/")).text
        val match = Regex("""VIDEO_CONFIG\s*=\s*(\{[\s\S]*?\})\s*;""").find(text)?.groupValues?.get(1)
            ?: return false
        val json = runCatching { JSONObject(match) }.getOrNull() ?: return false
        val streams = json.optJSONArray("streams") ?: return false

        for (i in 0 until streams.length()) {
            val s = streams.optJSONObject(i) ?: continue
            val playUrl = s.optString("play_url")
            if (playUrl.startsWith("http")) {
                found = true
                callback(
                    newExtractorLink(
                        source = "$name - $serverName (Blogger)",
                        name = "$name - $serverName (Blogger)",
                        url = playUrl,
                        type = ExtractorLinkType.VIDEO
                    ) {
                        this.referer = "https://www.blogger.com/"
                        this.quality = Qualities.Unknown.value
                    }
                )
            }
        }
        return found
    }

    private fun transformApiPlayerUrl(raw: String): String {
        val link = raw
        return when {
            link.contains("vkvideo.ru", ignoreCase = true) || link.contains("vk.com", ignoreCase = true) -> {
                val m = Regex("""video(-?\d+)_(\d+)""").find(link)
                if (m != null) {
                    val host = if (link.contains("vkvideo.ru", ignoreCase = true)) "vkvideo.ru" else "vk.com"
                    "https://$host/video_ext.php?oid=${m.groupValues[1]}&id=${m.groupValues[2]}&hd=3&autoplay=1"
                } else if (link.contains("video_ext.php") && !link.contains("autoplay=")) {
                    "$link&autoplay=1"
                } else {
                    link
                }
            }
            link.contains("ok.ru", ignoreCase = true) -> {
                val converted = link.replace("/video/editor/", "/videoembed/", ignoreCase = true)
                    .replace("/video/", "/videoembed/", ignoreCase = true)
                if (converted.contains("?")) "$converted&autoplay=1" else "$converted?autoplay=1"
            }
            link.contains("dzen.ru", ignoreCase = true) -> {
                if (link.contains("?")) "$link&autoplay=1" else "$link?autoplay=1"
            }
            link.contains("dailymotion.com", ignoreCase = true) || link.contains("dai.ly", ignoreCase = true) -> {
                val id = Regex("""(?:dailymotion\.com/(?:embed/)?video/|dai\.ly/|[?&]video=)([A-Za-z0-9]+)""", RegexOption.IGNORE_CASE)
                    .find(link)?.groupValues?.get(1)
                if (id != null) "https://geo.dailymotion.com/player/xiyr1.html?video=$id" else link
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
    ): Boolean {
        val autoPlayScript = """
            (function() {
              function tryPlay() {
                var sels = ['.vjs-big-play-button', '.jw-display-icon-container', '.plyr__control--overlaid', '[aria-label*="Play"]', 'button.play', '#play', 'video'];
                for (var i = 0; i < sels.length; i++) {
                  var el = document.querySelector(sels[i]);
                  if (el) {
                    try { el.click(); } catch(e) {}
                    if (el.tagName === 'VIDEO') { try { el.muted = true; el.play(); } catch(e) {} }
                  }
                }
              }
              tryPlay();
              setTimeout(tryPlay, 1200);
              setTimeout(tryPlay, 2800);
            })();
        """.trimIndent()

        return try {
            val resolver = WebViewResolver(
                interceptUrl = Regex("""(\.m3u8|\.mp4|master\.txt|playlist\.m3u8|videoplayback|googlevideo\.com)""", RegexOption.IGNORE_CASE),
                useOkhttp = false,
                script = autoPlayScript,
                timeout = 18_000L
            )
            val resolved = app.get(embedUrl, referer = "$mainUrl/", interceptor = resolver)
            val streamUrl = resolved.url
            if (streamUrl.isBlank() || streamUrl == embedUrl || streamUrl.contains("cloudflare")) return false

            var found = false
            if (streamUrl.contains(".m3u8", ignoreCase = true)) {
                M3u8Helper.generateM3u8(
                    source = "$name - $serverName",
                    streamUrl = streamUrl,
                    referer = embedUrl
                ).forEach {
                    found = true
                    callback(it)
                }
            } else {
                found = true
                callback(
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
            found
        } catch (_: Exception) {
            false
        }
    }

    private fun shortHost(url: String): String {
        return Regex("""https?://([^/]+)""").find(url)?.groupValues?.get(1) ?: url.take(25)
    }

    private fun extractBestPoster(bodyHtml: String, fallbackThumb: String?): String? {
        val tmdbMatch = Regex("""https?://image\.tmdb\.org/t/p/(?:original|w\d+)/[A-Za-z0-9._-]+""")
            .find(bodyHtml)?.value
        if (tmdbMatch != null) {
            return normalizePosterUrl(tmdbMatch)
        }

        val imgs = Jsoup.parse(bodyHtml).select("img:not(#thumbnail-phim)")
        val firstImgEl: Element? = if (imgs.isNotEmpty()) imgs[0] else null
        if (firstImgEl != null) {
            val src = firstImgEl.attr("data-src").ifBlank { firstImgEl.attr("src") }.trim()
            if (src.startsWith("http") && !src.contains("blogger_img_proxy")) {
                return normalizePosterUrl(src)
            }
        }

        return fallbackThumb?.takeIf { it.isNotBlank() }?.let { normalizePosterUrl(it) }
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
