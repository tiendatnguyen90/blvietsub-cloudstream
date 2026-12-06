package com.blvietsub

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Dialog
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.ViewGroup
import android.view.Window
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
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
import java.net.URLEncoder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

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
    private val formMediaType = "application/x-www-form-urlencoded; charset=utf-8".toMediaType()
    private val desktopUa =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
    private val cfKiller by lazy { CloudflareKiller() }

    private data class V19Session(
        val token: String,
        val expiryMs: Long,
        val userAgent: String?
    )

    private data class ResolvedSource(
        val server: String,
        val url: String,
        val mode: String
    )

    private data class V19WebResult(
        val session: V19Session?,
        val preResolved: List<ResolvedSource>,
        val status: String
    )

    private class TurnstileBridge(
        private val onStatusCb: (String) -> Unit,
        private val onSuccessCb: (String, String, String, String) -> Unit,
        private val onErrorCb: (String) -> Unit
    ) {
        @JavascriptInterface
        fun onStatus(msg: String) {
            onStatusCb(msg)
        }

        @JavascriptInterface
        fun onSuccess(token: String, expStr: String, resolvedJson: String, userAgent: String) {
            onSuccessCb(token, expStr, resolvedJson, userAgent)
        }

        @JavascriptInterface
        fun onError(reason: String) {
            onErrorCb(reason)
        }
    }

    private val sessionCache = ConcurrentHashMap<String, V19Session>()
    private val nextPageCache = ConcurrentHashMap<String, String>()
    private val lastErrorByPage = ConcurrentHashMap<String, String>()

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

        val tmdbMatch = Regex("https?://image\\.tmdb\\.org/t/p/(?:original|w\\d+)/[A-Za-z0-9._-]+")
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
            return url.replace(Regex("/t/p/(?:original|w\\d+)/"), "/t/p/w500/")
        }
        if (url.contains("blogger_img_proxy")) {
            return url.replace(Regex("=s72[^&]*$"), "")
        }
        return url
            .replace(Regex("/s\\d+(-c)?/"), "/s720/")
            .replace(Regex("=(?:s\\d+|w\\d+-h\\d+)[^&]*$"), "=w500")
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

        val year = Regex("\\((\\d{4})\\)").find(rawTitle)?.groupValues?.get(1)?.toIntOrNull()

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
        val basePlot = Regex("\\[nd]([\\s\\S]*?)\\[/nd]", RegexOption.IGNORE_CASE)
            .find(contentHtml)?.groupValues?.get(1)?.let { Jsoup.parse(it).text().trim() }
            ?.takeIf { it.isNotBlank() }
            ?: ogDescEl?.attr("content").orEmpty()

        val lastErr = lastErrorByPage[cleanUrl]
        val plot = if (!lastErr.isNullOrBlank()) {
            "[CHẨN ĐOÁN: $lastErr]\n$basePlot"
        } else {
            basePlot
        }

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

        val cloudPlayerEl: Element? = doc.selectFirst(".blv-cloud-player[data-blv-movie]")
        val cloudMovieId = cloudPlayerEl?.attr("data-blv-movie")?.trim()

        if (!cloudMovieId.isNullOrBlank()) {
            episodes.addAll(loadV19Episodes(cleanUrl, cloudMovieId))
        }

        if (episodes.isEmpty()) {
            episodes.addAll(loadLegacyEpisodes(cleanUrl, contentHtml))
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
            this.plot = plot
            this.tags = tags
            if (actors.isNotEmpty()) {
                this.actors = actors.map { ActorData(Actor(it)) }
            }
        }
    }

    private suspend fun loadV19Episodes(pageUrl: String, movieId: String): List<Episode> {
        val manifestUrl = "$v19Api/api/v1/movies/${URLEncoder.encode(movieId, "UTF-8")}/manifest"
        val res = app.get(
            url = manifestUrl,
            headers = mapOf(
                "Origin" to mainUrl,
                "Referer" to "$mainUrl/"
            )
        )
        val resText = res.text
        if (resText.trim().startsWith("<")) return emptyList()

        val root = runCatching { JSONObject(resText) }.getOrNull() ?: return emptyList()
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
                this.name = if (label.matches(Regex("^\\d+.*"))) "Tập $label" else label
                this.episode = Regex("\\d+").find(label)?.value?.toIntOrNull() ?: (idx + 1)
            }
        }
    }

    private fun loadLegacyEpisodes(pageUrl: String, contentHtml: String): List<Episode> {
        val cleanText = Jsoup.parse(contentHtml.replace("<br>", "\n", ignoreCase = true)).text()
        val grouped = LinkedHashMap<String, Pair<String, MutableList<JSONObject>>>()

        var currentServer = "VIP"
        val tokenRegex = Regex(
            "\\[br/([^\\]]+)]|\\[([^|*\\-\\]]+)([|*\\-])(https?://[^\\]]+)]",
            RegexOption.IGNORE_CASE
        )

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
                put("pageUrl", pageUrl)
                put("sources", JSONArray(sources))
            }.toString()

            newEpisode(payload) {
                this.name = if (label.matches(Regex("^\\d+.*"))) "Tập $label" else label
                this.episode = Regex("\\d+").find(label)?.value?.toIntOrNull() ?: (idx + 1)
            }
        }
    }

    private fun serverPriority(serverName: String): Int {
        val s = serverName.uppercase()
        return when {
            s.contains("OK") -> 1
            s.contains("DL") || s.contains("DM") || s.contains("DAILY") -> 2
            s.contains("RU") -> 3
            s.contains("VK") -> 4
            s.contains("DZ") || s.contains("DZEN") -> 5
            s.contains("VIP") || s.contains("M3U8") -> 6
            s.contains("HX") || s.contains("HYDRAX") || s.contains("ABYSS") -> 20
            else -> 10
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
        val pageUrl = payload.optString("pageUrl")
        val sources = payload.optJSONArray("sources") ?: return false

        val sortedSources = (0 until sources.length())
            .map { sources.getJSONObject(it) }
            .sortedBy { serverPriority(it.optString("server", "")) }

        var foundLinksCount = 0
        val debugLogs = mutableListOf<String>()
        val trackingCallback: (ExtractorLink) -> Unit = { link ->
            foundLinksCount++
            callback(link)
        }

        if (type == "legacy") {
            for (src in sortedSources) {
                val rawUrl = src.optString("url")
                val mode = src.optString("mode", "VIP")
                val serverName = src.optString("server", name)
                val ok = resolvePlayableUrl(
                    rawUrl = rawUrl,
                    mode = mode,
                    serverName = serverName,
                    allowWebViewSniff = (foundLinksCount == 0),
                    subtitleCallback = subtitleCallback,
                    callback = trackingCallback,
                    debugLogs = debugLogs
                )
                if (!ok) debugLogs.add("$serverName:${shortHost(rawUrl)}")
            }
            if (foundLinksCount == 0) {
                val msg = "LEGACY ${debugLogs.joinToString(" | ")}"
                if (pageUrl.isNotBlank()) lastErrorByPage[pageUrl] = msg
                throw ErrorLoadingException("BLV $msg")
            }
            if (pageUrl.isNotBlank()) lastErrorByPage.remove(pageUrl)
            return true
        }

        if (type == "v19") {
            val movieId = payload.optString("movieId")

            val cfgRes = app.get(
                url = "$v19Api/api/v1/config",
                headers = mapOf(
                    "Origin" to mainUrl,
                    "Referer" to "$mainUrl/"
                )
            )
            val cfgJson = runCatching { JSONObject(cfgRes.text) }.getOrNull()
            val enforce = cfgJson?.optBoolean("enforce", true) ?: true
            val sitekey = cfgJson?.optString("sitekey").orEmpty()
            debugLogs.add("cfg=${cfgRes.code}/enf=$enforce")

            val priorityEps = sortedSources
                .map { it.optString("server", name) to it.optString("id") }
                .filter { it.second.isNotBlank() }

            var activeSession: V19Session? = null
            var preResolved = emptyList<ResolvedSource>()
            var retriedRefresh = false

            if (enforce) {
                val cached = sessionCache[movieId]
                if (cached != null && System.currentTimeMillis() < cached.expiryMs - 30_000L) {
                    activeSession = cached
                    debugLogs.add("ts=CACHED")
                } else {
                    val webRes = getV19ViaVisibleWebView(sitekey, movieId, priorityEps)
                    activeSession = webRes.session
                    preResolved = webRes.preResolved
                    debugLogs.add("vis=${webRes.status}")

                    if (activeSession == null && preResolved.isEmpty()) {
                        val msg = "V19 ${debugLogs.joinToString(" | ")}"
                        if (pageUrl.isNotBlank()) lastErrorByPage[pageUrl] = msg
                        throw ErrorLoadingException("BLV $msg")
                    }
                }
            }

            // 1. Dùng ngay các link đã giải mã trong cùng phiên WebView hiển thị thật
            val handledServers = HashSet<String>()
            for (item in preResolved) {
                handledServers.add(item.server)
                val ok = resolvePlayableUrl(
                    rawUrl = item.url,
                    mode = item.mode,
                    serverName = item.server,
                    allowWebViewSniff = (foundLinksCount == 0),
                    subtitleCallback = subtitleCallback,
                    callback = trackingCallback,
                    debugLogs = debugLogs
                )
                if (!ok) debugLogs.add("${item.server}:${shortHost(item.url)}")
            }

            // 2. Gọi /resolve bằng OkHttp cho các server còn lại (khi dùng session cache từ tập trước)
            if (foundLinksCount == 0 || preResolved.isEmpty()) {
                for (src in sortedSources) {
                    val serverName = src.optString("server", name)
                    if (handledServers.contains(serverName)) continue
                    val episodeId = src.optString("id")

                    try {
                        var resolved = callV19Resolve(
                            movieId = movieId,
                            episodeId = episodeId,
                            sessionToken = activeSession?.token,
                            userAgent = activeSession?.userAgent
                        )

                        if (resolved.first == 401 && enforce && !retriedRefresh) {
                            retriedRefresh = true
                            sessionCache.remove(movieId)
                            val fresh = getV19ViaVisibleWebView(sitekey, movieId, priorityEps)
                            activeSession = fresh.session
                            debugLogs.add("retry=${fresh.status}")

                            for (item in fresh.preResolved) {
                                handledServers.add(item.server)
                                val ok = resolvePlayableUrl(
                                    rawUrl = item.url,
                                    mode = item.mode,
                                    serverName = item.server,
                                    allowWebViewSniff = (foundLinksCount == 0),
                                    subtitleCallback = subtitleCallback,
                                    callback = trackingCallback,
                                    debugLogs = debugLogs
                                )
                                if (!ok) debugLogs.add("${item.server}:${shortHost(item.url)}")
                            }
                            if (handledServers.contains(serverName)) continue

                            if (activeSession != null) {
                                resolved = callV19Resolve(
                                    movieId = movieId,
                                    episodeId = episodeId,
                                    sessionToken = activeSession?.token,
                                    userAgent = activeSession?.userAgent
                                )
                            }
                        }

                        val json = resolved.second
                        val rawUrl = json?.optString("url").orEmpty()
                        val mode = json?.optString("mode", "VIP").orEmpty().ifBlank { "VIP" }

                        if (rawUrl.isNotBlank()) {
                            val ok = resolvePlayableUrl(
                                rawUrl = rawUrl,
                                mode = mode,
                                serverName = serverName,
                                allowWebViewSniff = (foundLinksCount == 0),
                                subtitleCallback = subtitleCallback,
                                callback = trackingCallback,
                                debugLogs = debugLogs
                            )
                            if (!ok) debugLogs.add("$serverName:${shortHost(rawUrl)}")
                        } else {
                            val errMsg = json?.optString("error").orEmpty().take(24)
                            debugLogs.add("$serverName:HTTP${resolved.first}($errMsg)")
                        }
                    } catch (e: Exception) {
                        debugLogs.add("$serverName:${e.javaClass.simpleName}")
                    }
                }
            }

            if (foundLinksCount == 0) {
                val msg = "V19 ${debugLogs.joinToString(" | ")}"
                if (pageUrl.isNotBlank()) lastErrorByPage[pageUrl] = msg
                throw ErrorLoadingException("BLV $msg")
            }
            if (pageUrl.isNotBlank()) lastErrorByPage.remove(pageUrl)
            return true
        }

        return false
    }

    private fun dpToPx(act: Activity, dp: Int): Int {
        return (dp * act.resources.displayMetrics.density).toInt()
    }

    private fun buildEpisodeJsonArray(eps: List<Pair<String, String>>): String {
        val arr = JSONArray()
        for ((sv, id) in eps) {
            arr.put(
                JSONObject().apply {
                    put("s", sv)
                    put("id", id)
                }
            )
        }
        return arr.toString()
    }

    private fun parseResolvedJson(resolvedJson: String): List<ResolvedSource> {
        val list = mutableListOf<ResolvedSource>()
        if (resolvedJson.isBlank()) return list
        val arr = runCatching { JSONArray(resolvedJson) }.getOrNull() ?: return list
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val u = obj.optString("u").trim()
            if (u.startsWith("http")) {
                list.add(
                    ResolvedSource(
                        server = obj.optString("s", name),
                        url = u,
                        mode = obj.optString("m", "VIP").ifBlank { "VIP" }
                    )
                )
            }
        }
        return list
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun getV19ViaVisibleWebView(
        sitekey: String,
        movieId: String,
        priorityEps: List<Pair<String, String>>
    ): V19WebResult {
        if (sitekey.isBlank()) {
            return V19WebResult(null, emptyList(), "NO_SITEKEY")
        }

        val act: Activity = CommonActivity.activity
            ?: return V19WebResult(null, emptyList(), "NO_ACTIVITY")
        if (act.isFinishing || act.isDestroyed) {
            return V19WebResult(null, emptyList(), "ACT_CLOSED")
        }

        val quotedMovieId = JSONObject.quote(movieId)
        val quotedSitekey = JSONObject.quote(sitekey)
        val epArrayJson = buildEpisodeJsonArray(priorityEps)

        val htmlContent = """
            <!DOCTYPE html>
            <html lang='vi'>
            <head>
              <meta charset='utf-8'>
              <meta name='viewport' content='width=device-width,initial-scale=1'>
              <style>
                html, body {
                  margin: 0;
                  padding: 0;
                  width: 100%;
                  height: 100%;
                  background: #181a1c;
                  color: #e5e7eb;
                  font-family: sans-serif;
                  display: flex;
                  flex-direction: column;
                  align-items: center;
                  justify-content: center;
                }
                #ts-box {
                  min-width: 300px;
                  min-height: 70px;
                  display: flex;
                  align-items: center;
                  justify-content: center;
                }
              </style>
            </head>
            <body>
              <div id='ts-box'></div>
              <script>
                (function() {
                  var done = false;
                  var API = 'https://blvietsub-v19-api.yaoivn.workers.dev';
                  var MOVIE_ID = $quotedMovieId;
                  var SITEKEY = $quotedSitekey;
                  var EPS = $epArrayJson;

                  function setStatus(m) {
                    try { if (window.BLVBridge) window.BLVBridge.onStatus(String(m)); } catch(e) {}
                  }
                  function fail(reason) {
                    if (done) return;
                    done = true;
                    try { if (window.BLVBridge) window.BLVBridge.onError(String(reason)); } catch(e) {}
                  }
                  function succeed(token, expSec, list) {
                    if (done) return;
                    done = true;
                    try {
                      if (window.BLVBridge) {
                        window.BLVBridge.onSuccess(
                          String(token || ''),
                          String(expSec || 600),
                          JSON.stringify(list || []),
                          String(navigator.userAgent || '')
                        );
                      }
                    } catch(e) {}
                  }

                  function resolveEpisodes(sessToken, expSec) {
                    setStatus('Đã xác minh! Đang lấy link phim...');
                    if (!EPS || !EPS.length) {
                      succeed(sessToken, expSec, []);
                      return;
                    }
                    var tasks = EPS.map(function(item) {
                      return fetch(API + '/api/v1/resolve', {
                        method: 'POST',
                        mode: 'cors',
                        credentials: 'omit',
                        cache: 'no-store',
                        headers: { 'Content-Type': 'application/json' },
                        body: JSON.stringify({
                          movie_id: MOVIE_ID,
                          episode_id: item.id,
                          session_token: sessToken
                        })
                      }).then(function(r) {
                        if (!r.ok) return null;
                        return r.json().then(function(d) {
                          if (d && d.url) return { s: item.s, u: d.url, m: d.mode || 'VIP' };
                          return null;
                        });
                      }).catch(function() { return null; });
                    });

                    Promise.all(tasks).then(function(resList) {
                      var ok = resList.filter(function(x) { return !!x; });
                      succeed(sessToken, expSec, ok);
                    }).catch(function() {
                      succeed(sessToken, expSec, []);
                    });
                  }

                  setStatus('Đang tải Cloudflare Turnstile...');
                  var s = document.createElement('script');
                  s.src = 'https://challenges.cloudflare.com/turnstile/v0/api.js?render=explicit';
                  s.async = true;
                  s.defer = true;
                  s.onload = function() {
                    if (!window.turnstile) {
                      fail('ts_missing');
                      return;
                    }
                    setStatus('Đang xác minh tự động...');
                    try {
                      window.turnstile.render('#ts-box', {
                        sitekey: SITEKEY,
                        theme: 'dark',
                        size: 'normal',
                        action: 'blv_player',
                        appearance: 'always',
                        callback: function(tsToken) {
                          setStatus('Đang cấp phiên xem phim...');
                          fetch(API + '/api/v1/session', {
                            method: 'POST',
                            mode: 'cors',
                            credentials: 'omit',
                            cache: 'no-store',
                            headers: { 'Content-Type': 'application/json' },
                            body: JSON.stringify({ movie_id: MOVIE_ID, turnstile_token: tsToken })
                          }).then(function(r) {
                            return r.text().then(function(txt) {
                              if (!r.ok) {
                                fail('sess_http_' + r.status);
                                return;
                              }
                              try {
                                var d = JSON.parse(txt);
                                if (d && d.session_token) {
                                  resolveEpisodes(d.session_token, d.expires_in || 600);
                                } else {
                                  fail('sess_no_token');
                                }
                              } catch(pe) {
                                fail('sess_bad_json');
                              }
                            });
                          }).catch(function(fe) {
                            fail('sess_fetch_' + String(fe).slice(0, 24));
                          });
                        },
                        'before-interactive-callback': function() {
                          setStatus('Cần xác nhận thủ công: bấm vào ô vuông bên dưới (hoặc nhấn Back để hủy)');
                        },
                        'error-callback': function(code) {
                          fail('ts_err_' + String(code || 'unknown'));
                        },
                        'expired-callback': function() {
                          fail('ts_expired');
                        }
                      });
                    } catch(re) {
                      fail('render_' + String(re).slice(0, 24));
                    }
                  };
                  s.onerror = function() {
                    fail('ts_script_onerror');
                  };
                  document.head.appendChild(s);
                })();
              </script>
            </body>
            </html>
        """.trimIndent()

        val mainHandler = Handler(Looper.getMainLooper())
        val latch = CountDownLatch(1)
        val done = AtomicBoolean(false)
        val resultRef = AtomicReference<V19WebResult?>(null)
        val dialogRef = AtomicReference<Dialog?>(null)
        val webViewRef = AtomicReference<WebView?>(null)

        fun closeAndFinish(res: V19WebResult) {
            if (!done.compareAndSet(false, true)) return
            resultRef.set(res)
            mainHandler.post {
                val wv = webViewRef.getAndSet(null)
                if (wv != null) {
                    try {
                        wv.stopLoading()
                        wv.removeJavascriptInterface("BLVBridge")
                        wv.loadUrl("about:blank")
                        wv.destroy()
                    } catch (_: Exception) {
                    }
                }
                val dlg = dialogRef.getAndSet(null)
                if (dlg != null) {
                    try {
                        if (dlg.isShowing) dlg.dismiss()
                    } catch (_: Exception) {
                    }
                }
            }
            latch.countDown()
        }

        mainHandler.post {
            try {
                val dialog = Dialog(act)
                dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)
                dialog.setCancelable(true)
                dialog.setCanceledOnTouchOutside(false)
                dialog.setOnCancelListener {
                    closeAndFinish(V19WebResult(null, emptyList(), "USER_CANCELLED"))
                }

                val root = LinearLayout(act).apply {
                    orientation = LinearLayout.VERTICAL
                    setBackgroundColor(Color.parseColor("#181A1C"))
                    val pad = dpToPx(act, 16)
                    setPadding(pad, pad, pad, pad)
                    gravity = Gravity.CENTER_HORIZONTAL
                }

                val titleTv = TextView(act).apply {
                    text = "Xác minh BLVietsub"
                    setTextColor(Color.WHITE)
                    textSize = 18f
                    gravity = Gravity.CENTER
                }

                val statusTv = TextView(act).apply {
                    text = "Đang khởi tạo trình xác minh..."
                    setTextColor(Color.parseColor("#B0BEC5"))
                    textSize = 13f
                    gravity = Gravity.CENTER
                    setPadding(0, dpToPx(act, 6), 0, dpToPx(act, 10))
                }

                val webView = WebView(act).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        dpToPx(act, 360),
                        dpToPx(act, 150)
                    )
                    setBackgroundColor(Color.parseColor("#181A1C"))
                    isFocusable = true
                    isFocusableInTouchMode = true
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    settings.databaseEnabled = true
                    settings.javaScriptCanOpenWindowsAutomatically = true
                    settings.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
                    webChromeClient = WebChromeClient()
                    webViewClient = WebViewClient()
                }

                try {
                    val cm = CookieManager.getInstance()
                    cm.setAcceptCookie(true)
                    cm.setAcceptThirdPartyCookies(webView, true)
                } catch (_: Exception) {
                }

                val bridge = TurnstileBridge(
                    onStatusCb = { msg ->
                        mainHandler.post {
                            try {
                                statusTv.text = msg
                            } catch (_: Exception) {
                            }
                        }
                    },
                    onSuccessCb = { token, expStr, resolvedJson, ua ->
                        val expSec = expStr.toLongOrNull() ?: 600L
                        val realUa = ua.trim().takeIf { it.isNotBlank() }
                        val sess = if (token.isNotBlank()) {
                            V19Session(
                                token = token,
                                expiryMs = System.currentTimeMillis() + expSec * 1000L,
                                userAgent = realUa
                            ).also { sessionCache[movieId] = it }
                        } else {
                            null
                        }
                        val resolvedList = parseResolvedJson(resolvedJson)
                        val st = if (resolvedList.isNotEmpty()) "OK(${resolvedList.size})" else "OK_TOK"
                        closeAndFinish(V19WebResult(sess, resolvedList, st))
                    },
                    onErrorCb = { reason ->
                        closeAndFinish(V19WebResult(null, emptyList(), reason))
                    }
                )
                webView.addJavascriptInterface(bridge, "BLVBridge")

                val cancelBtn = Button(act).apply {
                    text = "Đóng / Hủy"
                    setTextColor(Color.WHITE)
                    setBackgroundColor(Color.parseColor("#37474F"))
                    val lp = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT
                    )
                    lp.topMargin = dpToPx(act, 10)
                    layoutParams = lp
                    setOnClickListener {
                        closeAndFinish(V19WebResult(null, emptyList(), "USER_CANCELLED"))
                    }
                }

                root.addView(titleTv)
                root.addView(statusTv)
                root.addView(webView)
                root.addView(cancelBtn)

                dialog.setContentView(root)
                dialogRef.set(dialog)
                webViewRef.set(webView)
                dialog.show()

                try {
                    dialog.window?.setLayout(dpToPx(act, 420), ViewGroup.LayoutParams.WRAP_CONTENT)
                } catch (_: Exception) {
                }

                webView.requestFocus()
                webView.loadDataWithBaseURL(
                    "https://www.blvietsub.vip/",
                    htmlContent,
                    "text/html",
                    "UTF-8",
                    "https://www.blvietsub.vip/"
                )
            } catch (e: Exception) {
                closeAndFinish(V19WebResult(null, emptyList(), "DLG_${e.javaClass.simpleName}"))
            }
        }

        val completed = try {
            latch.await(45L, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            false
        }
        if (!completed) {
            closeAndFinish(V19WebResult(null, emptyList(), "VIS_TIMEOUT"))
        }

        return resultRef.get() ?: V19WebResult(null, emptyList(), "VIS_EMPTY")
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

    private suspend fun emitHls(
        source: String,
        streamUrl: String,
        referer: String,
        headers: Map<String, String>,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val cleanUrl = streamUrl.replace("&amp;", "&").trim()
        var found = false
        try {
            M3u8Helper.generateM3u8(
                source = source,
                streamUrl = cleanUrl,
                referer = referer,
                headers = headers
            ).forEach {
                found = true
                callback(it)
            }
        } catch (_: Exception) {
        }
        if (!found) {
            callback(
                newExtractorLink(
                    source = source,
                    name = source,
                    url = cleanUrl,
                    type = ExtractorLinkType.M3U8
                ) {
                    this.referer = referer
                    this.headers = headers
                    this.quality = Qualities.Unknown.value
                }
            )
            found = true
        }
        return found
    }

    private suspend fun resolvePlayableUrl(
        rawUrl: String,
        mode: String,
        serverName: String,
        allowWebViewSniff: Boolean,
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

        if (mode.equals("M3U8", ignoreCase = true) || url.contains(".m3u8", ignoreCase = true)) {
            return emitHls(
                source = "$name - $serverName",
                streamUrl = url,
                referer = "$mainUrl/",
                headers = mapOf("User-Agent" to desktopUa, "Referer" to "$mainUrl/"),
                callback = localCallback
            )
        }
        if (url.contains(".mp4", ignoreCase = true) && !url.contains("embed", ignoreCase = true)) {
            localCallback(
                newExtractorLink(
                    source = "$name - $serverName",
                    name = "$name ($serverName)",
                    url = url,
                    type = ExtractorLinkType.VIDEO
                ) {
                    this.referer = "$mainUrl/"
                    this.headers = mapOf("User-Agent" to desktopUa)
                    this.quality = Qualities.Unknown.value
                }
            )
            return true
        }

        val embedUrl = transformApiPlayerUrl(url)

        if (embedUrl.contains("ok.ru", ignoreCase = true) || embedUrl.contains("odnoklassniki.ru", ignoreCase = true)) {
            try {
                if (extractOkRu(embedUrl, serverName, localCallback, debugLogs)) return true
            } catch (_: Exception) {
            }
        }

        if (embedUrl.contains("dailymotion.com", ignoreCase = true) || embedUrl.contains("dai.ly", ignoreCase = true)) {
            try {
                if (extractDailymotion(embedUrl, serverName, localCallback)) return true
            } catch (_: Exception) {
            }
        }

        if (embedUrl.contains("rutube.ru", ignoreCase = true)) {
            try {
                if (extractRutube(embedUrl, serverName, localCallback)) return true
            } catch (_: Exception) {
            }
        }

        if (embedUrl.contains("vkvideo.ru", ignoreCase = true) || embedUrl.contains("vk.com", ignoreCase = true)) {
            try {
                if (extractVk(embedUrl, serverName, localCallback)) return true
            } catch (_: Exception) {
            }
        }

        if (embedUrl.contains("dzen.ru", ignoreCase = true)) {
            try {
                if (extractDzen(embedUrl, serverName, localCallback)) return true
            } catch (_: Exception) {
            }
        }

        if (embedUrl.contains("blogger.com/video.g", ignoreCase = true)) {
            try {
                if (extractBloggerVideo(embedUrl, serverName, localCallback)) return true
            } catch (_: Exception) {
            }
        }

        val extractorCandidate = if (embedUrl.contains("vkvideo.ru", ignoreCase = true)) {
            embedUrl.replace("vkvideo.ru", "vk.com", ignoreCase = true)
        } else {
            embedUrl
        }
        try {
            loadExtractor(extractorCandidate, "$mainUrl/", subtitleCallback, localCallback)
        } catch (_: Exception) {
        }
        if (emitted) return true

        if (allowWebViewSniff && sniffStreamWithWebView(embedUrl, serverName, localCallback)) {
            return true
        }

        debugLogs.add("fail(${shortHost(embedUrl)})")
        return false
    }

    private suspend fun extractOkRu(
        rawUrl: String,
        serverName: String,
        callback: (ExtractorLink) -> Unit,
        debugLogs: MutableList<String>
    ): Boolean {
        val videoId = Regex("(?:videoembed|video/editor|video|live)/(\\d+)", RegexOption.IGNORE_CASE)
            .find(rawUrl)?.groupValues?.get(1)
            ?: Regex("[?&](?:mid|id)=(\\d+)", RegexOption.IGNORE_CASE)
                .find(rawUrl)?.groupValues?.get(1)

        val playHeaders = mapOf(
            "User-Agent" to desktopUa,
            "Referer" to "https://ok.ru/"
        )

        if (!videoId.isNullOrBlank()) {
            val apiHeaders = mapOf(
                "User-Agent" to desktopUa,
                "Origin" to "https://ok.ru",
                "Referer" to "https://ok.ru/videoembed/$videoId",
                "X-Requested-With" to "XMLHttpRequest"
            )
            val apiRes = try {
                app.post(
                    url = "https://ok.ru/dk?cmd=videoPlayerMetadata&mid=$videoId",
                    headers = apiHeaders,
                    requestBody = "".toRequestBody(formMediaType)
                )
            } catch (_: Exception) {
                null
            }
            val apiJson = apiRes?.text?.let { runCatching { JSONObject(it) }.getOrNull() }
            if (apiJson != null) {
                if (parseOkRuMetadataJson(apiJson, serverName, playHeaders, callback)) {
                    return true
                }
                val errCode = apiJson.optString("error")
                if (errCode.isNotBlank()) {
                    debugLogs.add("ok:$errCode")
                    return false
                }
            }
        }

        val cleanEmbed = if (!videoId.isNullOrBlank()) {
            "https://ok.ru/videoembed/$videoId"
        } else {
            rawUrl.substringBefore("?")
        }
        val res = app.get(url = cleanEmbed, headers = playHeaders)
        val doc = res.document
        val optionsEl: Element? = doc.selectFirst("div[data-options]")
        val optionsStr = optionsEl?.attr("data-options").orEmpty()

        if (optionsStr.isNotBlank()) {
            val optionsJson = runCatching { JSONObject(optionsStr) }.getOrNull()
            val flashvars = optionsJson?.optJSONObject("flashvars")
            val metadataStr = flashvars?.optString("metadata").orEmpty()
            if (metadataStr.isNotBlank()) {
                val meta = runCatching { JSONObject(metadataStr) }.getOrNull()
                if (meta != null && parseOkRuMetadataJson(meta, serverName, playHeaders, callback)) {
                    return true
                }
            }
            val metadataUrl = flashvars?.optString("metadataUrl").orEmpty()
            if (metadataUrl.startsWith("http")) {
                val metaResText = try {
                    app.post(
                        url = metadataUrl,
                        headers = playHeaders,
                        requestBody = "".toRequestBody(formMediaType)
                    ).text
                } catch (_: Exception) {
                    ""
                }
                val meta = runCatching { JSONObject(metaResText) }.getOrNull()
                if (meta != null && parseOkRuMetadataJson(meta, serverName, playHeaders, callback)) {
                    return true
                }
            }
        }

        val dq = 34.toChar().toString()
        val bs = 92.toChar().toString()
        val cleanText = res.text
            .replace("&quot;", dq)
            .replace(bs + dq, dq)
            .replace(bs + "/", "/")
            .replace(bs + "u0026", "&")
        val hlsFallback = Regex("${dq}(?:hlsManifestUrl|hlsMasterPlaylistUrl|ondemandHls)${dq}\\s*:\\s*${dq}(https?:[^${dq}]+)${dq}")
            .find(cleanText)?.groupValues?.get(1)
        if (!hlsFallback.isNullOrBlank()) {
            return emitHls(
                source = "$name - $serverName (OK)",
                streamUrl = hlsFallback,
                referer = "https://ok.ru/",
                headers = playHeaders,
                callback = callback
            )
        }

        return false
    }

    private suspend fun parseOkRuMetadataJson(
        meta: JSONObject,
        serverName: String,
        playHeaders: Map<String, String>,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        var found = false

        val hlsUrl = meta.optString("hlsManifestUrl")
            .ifBlank { meta.optString("hlsMasterPlaylistUrl") }
            .ifBlank { meta.optString("ondemandHls") }
        if (hlsUrl.startsWith("http")) {
            if (emitHls("$name - $serverName (OK)", hlsUrl, "https://ok.ru/", playHeaders, callback)) {
                found = true
            }
        }

        val videos = meta.optJSONArray("videos")
        if (videos != null) {
            for (i in 0 until videos.length()) {
                val v = videos.optJSONObject(i) ?: continue
                val vUrl = v.optString("url").replace("&amp;", "&")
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
                        this.headers = playHeaders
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
        val id = Regex(
            "(?:dailymotion\\.com/(?:embed/)?video/|dai\\.ly/|[?&]video=)([A-Za-z0-9]+)",
            RegexOption.IGNORE_CASE
        ).find(rawUrl)?.groupValues?.get(1) ?: return false

        val headers = mapOf(
            "User-Agent" to desktopUa,
            "Origin" to mainUrl,
            "Referer" to "$mainUrl/"
        )
        val embedder = URLEncoder.encode("$mainUrl/", "UTF-8")
        val metaUrl = "https://www.dailymotion.com/player/metadata/video/$id?embedder=$embedder&player=xiyr1"
        val metaText = app.get(url = metaUrl, headers = headers).text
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

        val streamHeaders = mapOf(
            "User-Agent" to desktopUa,
            "Referer" to "https://geo.dailymotion.com/"
        )
        for (m3u8 in m3u8Urls) {
            if (emitHls("$name - $serverName (DM)", m3u8, "https://geo.dailymotion.com/", streamHeaders, callback)) {
                found = true
            }
        }
        return found
    }

    private suspend fun extractRutube(
        rawUrl: String,
        serverName: String,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val id = Regex(
            "rutube\\.ru/(?:play/embed|video(?:/private)?)/([A-Za-z0-9]+)",
            RegexOption.IGNORE_CASE
        ).find(rawUrl)?.groupValues?.get(1) ?: return false
        val pToken = Regex("[?&]p=([^&]+)").find(rawUrl)?.groupValues?.get(1)

        val apiUrl = buildString {
            append("https://rutube.ru/api/play/options/")
            append(id)
            append("/?no_404=true&referer=https://rutube.ru")
            if (!pToken.isNullOrBlank()) {
                append("&p=")
                append(pToken)
            }
        }

        val headers = mapOf(
            "User-Agent" to desktopUa,
            "Referer" to "https://rutube.ru/"
        )
        val text = app.get(url = apiUrl, headers = headers).text
        val root = runCatching { JSONObject(text) }.getOrNull() ?: return false
        val m3u8 = root.optJSONObject("video_balancer")?.optString("m3u8").orEmpty()
        if (!m3u8.startsWith("http")) return false

        return emitHls(
            source = "$name - $serverName (RU)",
            streamUrl = m3u8,
            referer = "https://rutube.ru/",
            headers = headers,
            callback = callback
        )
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
        val dq = 34.toChar().toString()
        val bs = 92.toChar().toString()
        val text = rawText
            .replace("&quot;", dq)
            .replace(bs + dq, dq)
            .replace(bs + "/", "/")
            .replace(bs + "u0026", "&")

        val hlsRegex = Regex("${dq}(?:hls|hls_ondemand|hls_live|hls_fmp4)${dq}\\s*:\\s*${dq}(https?:[^${dq}]+)${dq}")
        val hlsMatch = hlsRegex.find(text)?.groupValues?.get(1)
        if (!hlsMatch.isNullOrBlank()) {
            if (emitHls("$name - $serverName (VK)", hlsMatch, "https://vkvideo.ru/", headers, callback)) {
                found = true
            }
        }

        val mp4Regex = Regex("${dq}url(\\d{3,4})${dq}\\s*:\\s*${dq}(https?:[^${dq}]+)${dq}")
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
        val dq = 34.toChar().toString()
        val bs = 92.toChar().toString()
        val text = app.get(url = embedUrl, headers = headers).text
            .replace(bs + "/", "/")
            .replace(bs + "u0026", "&")

        val m3u8Matches = Regex("https?://[^\\s${dq}'<>]+\\.m3u8[^\\s${dq}'<>]*")
            .findAll(text)
            .map { it.value }
            .distinct()
            .toList()

        for (m3u8 in m3u8Matches) {
            if (emitHls("$name - $serverName (Dzen)", m3u8, "https://dzen.ru/", headers, callback)) {
                found = true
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
        val match = Regex("VIDEO_CONFIG\\s*=\\s*(\\{[\\s\\S]*?\\})\\s*;").find(text)?.groupValues?.get(1)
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
        val link = raw.trim()
        return when {
            link.contains("vkvideo.ru", ignoreCase = true) || link.contains("vk.com", ignoreCase = true) -> {
                if (link.contains("video_ext.php", ignoreCase = true)) {
                    link
                } else {
                    val m = Regex("video(-?\\d+)_(\\d+)").find(link)
                    if (m != null) {
                        val host = if (link.contains("vkvideo.ru", ignoreCase = true)) "vkvideo.ru" else "vk.com"
                        "https://$host/video_ext.php?oid=${m.groupValues[1]}&id=${m.groupValues[2]}&hd=3"
                    } else {
                        link
                    }
                }
            }
            link.contains("ok.ru", ignoreCase = true) || link.contains("odnoklassniki.ru", ignoreCase = true) -> {
                val id = Regex("(?:videoembed|video/editor|video|live)/(\\d+)", RegexOption.IGNORE_CASE)
                    .find(link)?.groupValues?.get(1)
                if (id != null) "https://ok.ru/videoembed/$id" else link
            }
            link.contains("dailymotion.com", ignoreCase = true) || link.contains("dai.ly", ignoreCase = true) -> {
                val id = Regex(
                    "(?:dailymotion\\.com/(?:embed/)?video/|dai\\.ly/|[?&]video=)([A-Za-z0-9]+)",
                    RegexOption.IGNORE_CASE
                ).find(link)?.groupValues?.get(1)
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
        val mediaPattern = Regex(
            "(\\.m3u8(?:\\?|$)|\\.mp4(?:\\?|$)|\\.mpd(?:\\?|$)|master\\.txt|playlist\\.m3u8|videoplayback|googlevideo\\.com/videoplayback)",
            RegexOption.IGNORE_CASE
        )

        val autoPlayScript = """
            (function() {
              function tryPlay() {
                var sels = ['.vjs-big-play-button', '.jw-display-icon-container', '.plyr__control--overlaid', 'button.play', '#play', 'video'];
                for (var i = 0; i < sels.length; i++) {
                  var el = document.querySelector(sels[i]);
                  if (el) {
                    try { el.click(); } catch(e) {}
                    if (el.tagName === 'VIDEO') { try { el.muted = true; el.play(); } catch(e) {} }
                  }
                }
              }
              tryPlay();
              setTimeout(tryPlay, 1000);
              setTimeout(tryPlay, 2500);
            })();
        """.trimIndent()

        return try {
            val resolver = WebViewResolver(
                interceptUrl = mediaPattern,
                userAgent = desktopUa,
                useOkhttp = false,
                script = autoPlayScript,
                timeout = 14_000L
            )
            val resolved = app.get(embedUrl, referer = "$mainUrl/", interceptor = resolver)
            val streamUrl = resolved.url
            val contentType = resolved.headers["content-type"].orEmpty().lowercase()

            if (
                streamUrl.isBlank() ||
                streamUrl == embedUrl ||
                !mediaPattern.containsMatchIn(streamUrl) ||
                contentType.contains("text/html") ||
                streamUrl.contains("cloudflare", ignoreCase = true) ||
                streamUrl.contains("doubleclick", ignoreCase = true) ||
                streamUrl.contains("googlesyndication", ignoreCase = true)
            ) {
                return false
            }

            val streamHeaders = mapOf(
                "User-Agent" to desktopUa,
                "Referer" to embedUrl
            )

            when {
                streamUrl.contains(".m3u8", ignoreCase = true) ||
                    streamUrl.contains("master.txt", ignoreCase = true) ||
                    contentType.contains("mpegurl") -> {
                    emitHls("$name - $serverName", streamUrl, embedUrl, streamHeaders, callback)
                }
                streamUrl.contains(".mpd", ignoreCase = true) || contentType.contains("dash+xml") -> {
                    callback(
                        newExtractorLink(
                            source = "$name - $serverName",
                            name = "$name ($serverName DASH)",
                            url = streamUrl,
                            type = ExtractorLinkType.DASH
                        ) {
                            this.referer = embedUrl
                            this.headers = streamHeaders
                            this.quality = Qualities.Unknown.value
                        }
                    )
                    true
                }
                else -> {
                    callback(
                        newExtractorLink(
                            source = "$name - $serverName",
                            name = "$name ($serverName)",
                            url = streamUrl,
                            type = ExtractorLinkType.VIDEO
                        ) {
                            this.referer = embedUrl
                            this.headers = streamHeaders
                            this.quality = Qualities.Unknown.value
                        }
                    )
                    true
                }
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun shortHost(url: String): String {
        return Regex("https?://([^/]+)").find(url)?.groupValues?.get(1) ?: url.take(25)
    }

    private fun extractBestPoster(bodyHtml: String, fallbackThumb: String?): String? {
        val tmdbMatch = Regex("https?://image\\.tmdb\\.org/t/p/(?:original|w\\d+)/[A-Za-z0-9._-]+")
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
            .replace(Regex("\\s+"), " ")
            .trim()
    }

    private fun normalizeEpKey(label: String): String {
        return label.lowercase()
            .replace(Regex("^(tập|tap|ep|episode)\\s*"), "")
            .replace(Regex("\\s+"), " ")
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
