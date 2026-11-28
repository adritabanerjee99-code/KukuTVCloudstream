package com.example

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import org.json.JSONArray
import org.json.JSONObject
import org.jsoup.nodes.Element

class ExampleProvider : MainAPI() {
    override var mainUrl = "https://kukutv.app"
    override var name = "KukuTV"
    override val hasMainPage = true
    override var lang = "hi"
    override val supportedTypes = setOf(TvType.TvSeries, TvType.Movie)

    override suspend fun getMainPage(
        page: Int,
        request: MainPageRequest
    ): HomePageResponse {
        val doc = app.get(mainUrl).document
        val homeRows = mutableListOf<HomePageList>()

        // 1. Try parsing Next.js embedded __NEXT_DATA__ JSON
        val nextDataText = doc.selectFirst("script#__NEXT_DATA__")?.data()
        if (!nextDataText.isNullOrBlank()) {
            try {
                val root = JSONObject(nextDataText)
                val pageProps = root.optJSONObject("props")?.optJSONObject("pageProps")
                if (pageProps != null) {
                    val keys = pageProps.keys()
                    while (keys.hasNext()) {
                        val key = keys.next()
                        val arr = pageProps.optJSONArray(key)
                        if (arr != null && arr.length() > 0) {
                            val items = parseJsonShowList(arr)
                            if (items.isNotEmpty()) {
                                homeRows.add(HomePageList(key.replaceFirstChar { it.uppercase() }, items))
                            }
                        }
                    }
                }
            } catch (_: Exception) { }
        }

        // 2. Fallback: Parse visible show links from rendered HTML cards
        if (homeRows.isEmpty()) {
            val cards = doc.select("a[href*='/show/'], a[href*='/series/'], a[href*='/watch/']")
                .mapNotNull { it.toSearchResult() }
                .distinctBy { it.url }

            if (cards.isNotEmpty()) {
                homeRows.add(HomePageList("Featured Shows", cards))
            }
        }

        return newHomePageResponse(homeRows)
    }

    private fun parseJsonShowList(arr: JSONArray): List<SearchResponse> {
        val results = mutableListOf<SearchResponse>()
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val rawTitle = obj.optString("title").ifBlank { obj.optString("name") }
            val title = rawTitle.removePrefix("Poster_").removePrefix("poster_").trim()
            val slug = obj.optString("slug").ifBlank { obj.optString("id") }
            val poster = obj.optString("poster")
                .ifBlank { obj.optString("thumbnail") }
                .ifBlank { obj.optString("image") }

            if (title.isNotBlank() && slug.isNotBlank()) {
                val showUrl = if (slug.startsWith("http")) slug else "$mainUrl/show/$slug"
                results.add(
                    newTvSeriesSearchResponse(title, showUrl, TvType.TvSeries) {
                        this.posterUrl = fixUrlNull(poster)
                    }
                )
            }
        }
        return results
    }

    private fun Element.toSearchResult(): SearchResponse? {
        val href = fixUrlNull(this.attr("href")) ?: return null
        val img = this.selectFirst("img")
        val rawTitle = this.attr("title")
            .ifBlank { img?.attr("alt") ?: "" }
            .ifBlank { this.text().trim() }

        val title = rawTitle
            .removePrefix("Poster_")
            .removePrefix("poster_")
            .trim()

        if (title.isBlank() || title.equals("Watch Now", ignoreCase = true)) return null

        val poster = fixUrlNull(img?.attr("src") ?: img?.attr("data-src"))
        return newTvSeriesSearchResponse(title, href, TvType.TvSeries) {
            this.posterUrl = poster
        }
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val searchUrl = "$mainUrl/search?q=${query.trim()}"
        val doc = app.get(searchUrl).document
        return doc.select("a[href*='/show/'], a[href*='/series/'], a[href*='/watch/']")
            .mapNotNull { it.toSearchResult() }
            .distinctBy { it.url }
    }

    override suspend fun load(url: String): LoadResponse? {
        val doc = app.get(url).document
        val title = doc.selectFirst("meta[property='og:title']")?.attr("content")
            ?.ifBlank { doc.selectFirst("h1")?.text() }
            ?: return null
        val poster = fixUrlNull(doc.selectFirst("meta[property='og:image']")?.attr("content"))
        val description = doc.selectFirst("meta[property='og:description']")?.attr("content")

        val episodes = mutableListOf<Episode>()
        val epElements = doc.select("a[href*='/episode/'], a[href*='/watch/']")
        epElements.forEachIndexed { index, el ->
            val epUrl = fixUrlNull(el.attr("href")) ?: return@forEachIndexed
            val epTitle = el.text().trim().ifBlank { "Episode ${index + 1}" }
            episodes.add(
                newEpisode(epUrl) {
                    this.name = epTitle
                    this.episode = index + 1
                }
            )
        }

        if (episodes.isEmpty()) {
            episodes.add(
                newEpisode(url) {
                    this.name = "Episode 1"
                    this.episode = 1
                }
            )
        }

        return newTvSeriesLoadResponse(title, url, TvType.TvSeries, episodes) {
            this.posterUrl = poster
            this.plot = description
        }
    }

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val res = app.get(data).text.replace("\\/", "/")
        val streamRegex = Regex("""https?://[^\s"'\\]+\.(m3u8|mp4)(\?[^\s"'\\]*)?""")
        val allUrls = streamRegex.findAll(res)
            .map { it.value }
            .filterNot { it.contains("trailer", ignoreCase = true) || it.contains("preview", ignoreCase = true) }
            .distinct()
            .toList()

        // Prefer master m3u8 playlist if available; otherwise take the first valid stream
        val masterUrls = allUrls.filter { it.contains("master.m3u8", ignoreCase = true) || it.contains("index.m3u8", ignoreCase = true) }
        val finalUrls = if (masterUrls.isNotEmpty()) masterUrls.take(1) else allUrls.take(2)

        finalUrls.forEachIndexed { index, streamUrl ->
            val isM3u8 = streamUrl.contains(".m3u8", ignoreCase = true)
            val label = when {
                streamUrl.contains("1080") -> "KukuTV (1080p)"
                streamUrl.contains("720") -> "KukuTV (720p)"
                streamUrl.contains("480") -> "KukuTV (480p)"
                isM3u8 -> "KukuTV (Auto HLS)"
                else -> "KukuTV Stream ${index + 1}"
            }
            callback.invoke(
                newExtractorLink(
                    source = this.name,
                    name = label,
                    url = streamUrl,
                    type = if (isM3u8) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO
                ) {
                    this.referer = "$mainUrl/"
                }
            )
        }
        return true
    }
}
