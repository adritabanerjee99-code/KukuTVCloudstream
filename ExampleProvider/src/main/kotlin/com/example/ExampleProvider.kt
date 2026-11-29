package com.example

import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.*
import okhttp3.FormBody
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.net.URLEncoder

class ExampleProvider : MainAPI() {
    // Stock host: "https://api.kukufm.com" | Mod mirror from script: "https://kuku.elitemods.in"
    override var mainUrl = "https://kuku.elitemods.in"
    override var name = "KukuTV"
    override val hasMainPage = true
    override var lang = "hi"
    override val supportedTypes = setOf(TvType.TvSeries, TvType.Movie)

    private val fbKey = "AIzaSyCKncphbcD-b6vIRNByOnfnQlI1kqnNqNg"
    private val appHeaders = mapOf(
        "User-Agent" to "kukufm-android-ree/5.8.6",
        "app-version" to "50807",
        "package-name" to "com.vlv.aravali.reels",
        "build-number" to "5080703",
        "install-source" to "google_play",
        "client-country" to "IN",
        "Accept" to "application/json"
    )

    private var cachedToken: String? = null
    private var tokenExpiryMs: Long = 0L
    private var cachedCookie: String? = null
    private var cookieExpiryMs: Long = 0L

    private suspend fun getSessionToken(forceRefresh: Boolean = false): String {
        val now = System.currentTimeMillis()
        if (!forceRefresh && !cachedToken.isNullOrBlank() && now < tokenExpiryMs - 60_000L) {
            return cachedToken!!
        }

        // 1. Firebase anonymous sign-up for idToken
        val fbRes = app.post(
            "https://identitytoolkit.googleapis.com/v1/accounts:signUp?key=$fbKey",
            headers = mapOf("Content-Type" to "application/json"),
            requestBody = "{}".toRequestBody("application/json; charset=utf-8".toMediaType())
        ).text
        val idToken = JSONObject(fbRes).optString("idToken")
        if (idToken.isBlank()) throw ErrorLoadingException("Firebase sign-in failed")

        // 2. Exchange Firebase idToken for Kuku session JWT
        val formBody = FormBody.Builder()
            .add("app_name", "com.vlv.aravali.reels")
            .add("os_type", "android")
            .add("app_build_number", "50807")
            .add("installed_version", "5.8.7")
            .add("firebase_token", idToken)
            .add("ad_uri", "")
            .add("appsflyer_data", "")
            .add("user_name", "")
            .add("user_image_url", "")
            .add("advertising_id", "00000000-0000-0000-0000-000000000000")
            .add("android_id", "7901000000000000")
            .add("is_upi_app_installed", "false")
            .build()

        val authHeaders = appHeaders + ("Content-Type" to "application/x-www-form-urlencoded")
        val tokRes = app.post(
            "$mainUrl/api/v1.1/users/get-session-token/",
            headers = authHeaders,
            requestBody = formBody
        ).text

        val tokJson = JSONObject(tokRes)
        val accessToken = tokJson.optString("access_token")
        if (accessToken.isBlank()) throw ErrorLoadingException("KukuTV token missing")

        cachedToken = accessToken
        tokenExpiryMs = now + 24L * 60L * 60L * 1000L
        return accessToken
    }

    private suspend fun apiGet(path: String, retry: Boolean = true): JSONObject {
        val token = getSessionToken(forceRefresh = !retry)
        val response = app.get(
            "$mainUrl$path",
            headers = appHeaders + ("Authorization" to "jwt $token")
        )
        if (response.code == 401 && retry) {
            return apiGet(path, retry = false)
        }
        return JSONObject(response.text)
    }

    private suspend fun getCloudFrontCookie(): String {
        val now = System.currentTimeMillis()
        if (!cachedCookie.isNullOrBlank() && now < cookieExpiryMs - 300_000L) {
            return cachedCookie!!
        }
        val json = apiGet("/api/v1.0/utility/refresh-cloudfront-cookie/")
        val cookie = json.optString("combined_cookie")
        if (cookie.isNotBlank()) {
            cachedCookie = cookie
            cookieExpiryMs = now + 90L * 60L * 1000L
        }
        return cookie
    }

    private fun parseCard(card: JSONObject?): SearchResponse? {
        if (card == null) return null
        val show = card.optJSONObject("show")
        val slug = card.optString("slug").ifBlank { show?.optString("slug") ?: "" }
        if (slug.isBlank()) return null

        val meta = card.optJSONObject("metadata")
        val rawTitle = show?.optString("title")
            ?.ifBlank { card.optString("title") }
            ?.ifBlank { meta?.optString("title") }
            ?.ifBlank { slug.replace("_", " ") }
            ?: slug

        val title = rawTitle.removePrefix("Poster_").trim()
        val poster = card.optString("image")
            .ifBlank { show?.optString("image") ?: "" }
            .ifBlank { meta?.optString("image") ?: "" }

        return newTvSeriesSearchResponse(title, slug, TvType.TvSeries) {
            this.posterUrl = fixUrlNull(poster)
        }
    }

    override suspend fun getMainPage(
        page: Int,
        request: MainPageRequest
    ): HomePageResponse {
        val homeRows = mutableListOf<HomePageList>()

        // Main home feed
        val homeJson = apiGet("/api/v3/home/all/")
        val sections = homeJson.optJSONArray("items")
        if (sections != null) {
            for (i in 0 until sections.length()) {
                val sec = sections.optJSONObject(i) ?: continue
                if (sec.optString("view_type") == "banner") continue
                val rowTitle = sec.optString("title").ifBlank { sec.optString("slug") }
                val itemsArr = sec.optJSONArray("items") ?: continue
                val cards = mutableListOf<SearchResponse>()
                for (j in 0 until itemsArr.length()) {
                    parseCard(itemsArr.optJSONObject(j))?.let { cards.add(it) }
                }
                if (cards.isNotEmpty()) {
                    homeRows.add(HomePageList(rowTitle, cards.distinctBy { it.url }))
                }
            }
        }

        // Category tabs (AI Drama, Originals, K Drama, Ranking)
        val categories = listOf("AI Drama", "Originals", "K Drama", "Ranking")
        for (cat in categories) {
            try {
                val encoded = URLEncoder.encode(cat, "UTF-8")
                val catJson = apiGet("/api/v3/home/category_more_shows?size=24&offset=0&selected_tab=popular&item_type=trope&show_category=$encoded")
                val catSections = catJson.optJSONArray("items") ?: continue
                val catCards = mutableListOf<SearchResponse>()
                for (i in 0 until catSections.length()) {
                    val subItems = catSections.optJSONObject(i)?.optJSONArray("items") ?: continue
                    for (j in 0 until subItems.length()) {
                        parseCard(subItems.optJSONObject(j))?.let { catCards.add(it) }
                    }
                }
                if (catCards.isNotEmpty()) {
                    homeRows.add(HomePageList(cat, catCards.distinctBy { it.url }))
                }
            } catch (_: Exception) { }
        }

        return newHomePageResponse(homeRows)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val encoded = URLEncoder.encode(query.trim(), "UTF-8")
        val searchJson = apiGet("/api/v4/search/?q=$encoded")
        val sections = searchJson.optJSONArray("items") ?: return emptyList()
        val results = mutableListOf<SearchResponse>()

        for (i in 0 until sections.length()) {
            val sec = sections.optJSONObject(i) ?: continue
            if (sec.optString("slug") != "search_results") continue
            val items = sec.optJSONArray("items") ?: continue
            for (j in 0 until items.length()) {
                parseCard(items.optJSONObject(j))?.let { results.add(it) }
            }
        }
        return results.distinctBy { it.url }
    }

    override suspend fun load(url: String): LoadResponse? {
        val slug = url.substringAfterLast("/").substringBefore("?").trim()
        if (slug.isBlank()) return null

        val detailsJson = try { apiGet("/api/v1.2/channels/$slug/details/") } catch (_: Exception) { null }
        val firstPage = apiGet("/api/v2.3/channels/$slug/episodes/?page=1")

        val showObj = detailsJson?.optJSONObject("show") ?: firstPage.optJSONObject("show") ?: JSONObject()
        val title = showObj.optString("title").ifBlank { slug.replace("_", " ") }
        val poster = fixUrlNull(showObj.optString("image"))
        val description = showObj.optString("description")

        val episodes = mutableListOf<Episode>()
        val nPages = firstPage.optInt("n_pages", 1).coerceAtMost(20)

        fun collectEpisodes(pageJson: JSONObject?) {
            val epArr = pageJson?.optJSONArray("episodes") ?: return
            for (i in 0 until epArr.length()) {
                val ep = epArr.optJSONObject(i) ?: continue
                val epId = ep.optString("id")
                val epTitle = ep.optString("title").ifBlank { "Episode ${episodes.size + 1}" }
                val epNum = Regex("""\d+""").find(epTitle)?.value?.toIntOrNull() ?: (episodes.size + 1)
                val thumb = fixUrlNull(ep.optString("image"))

                val content = ep.optJSONObject("content")
                val hlsUrl = content?.optString("url")
                    ?.ifBlank { content.optString("video_hls_url") }
                    ?.ifBlank { content.optString("hls_url") }
                    ?: ""
                val subUrl = content?.optString("subtitle_url") ?: ""

                // Pack slug, episodeId, hlsUrl, and subUrl into data payload for loadLinks
                val payload = JSONObject().apply {
                    put("slug", slug)
                    put("epId", epId)
                    put("hls", hlsUrl)
                    put("sub", subUrl)
                }.toString()

                episodes.add(
                    newEpisode(payload) {
                        this.name = epTitle
                        this.episode = epNum
                        this.posterUrl = thumb
                    }
                )
            }
        }

        collectEpisodes(firstPage)
        for (p in 2..nPages) {
            try {
                collectEpisodes(apiGet("/api/v2.3/channels/$slug/episodes/?page=$p"))
            } catch (_: Exception) { }
        }

        return newTvSeriesLoadResponse(title, slug, TvType.TvSeries, episodes.sortedBy { it.episode }) {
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
        val payload = JSONObject(data)
        var hlsUrl = payload.optString("hls")
        var subUrl = payload.optString("sub")

        // Fallback lookup if hls wasn't embedded
        if (hlsUrl.isBlank()) {
            val slug = payload.optString("slug")
            val epId = payload.optString("epId")
            if (slug.isNotBlank()) {
                val page1 = apiGet("/api/v2.3/channels/$slug/episodes/?page=1")
                val epArr = page1.optJSONArray("episodes")
                if (epArr != null) {
                    for (i in 0 until epArr.length()) {
                        val ep = epArr.optJSONObject(i) ?: continue
                        if (ep.optString("id") == epId) {
                            val c = ep.optJSONObject("content")
                            hlsUrl = c?.optString("url")
                                ?.ifBlank { c.optString("video_hls_url") }
                                ?.ifBlank { c.optString("hls_url") }
                                ?: ""
                            subUrl = c?.optString("subtitle_url") ?: ""
                            break
                        }
                    }
                }
            }
        }

        if (hlsUrl.isBlank()) return false

        val linkHeaders = mutableMapOf(
            "User-Agent" to "kukufm-android-ree/5.8.6"
        )
        if (hlsUrl.contains("media.cdn.kukufm.com")) {
            val cookie = try { getCloudFrontCookie() } catch (_: Exception) { "" }
            if (cookie.isNotBlank()) {
                linkHeaders["Cookie"] = cookie
            }
        }

        if (subUrl.isNotBlank()) {
            subtitleCallback.invoke(
                SubtitleFile("English / Hindi", subUrl)
            )
        }

        callback.invoke(
            newExtractorLink(
                source = this.name,
                name = "KukuTV (1080p)",
                url = hlsUrl,
                type = ExtractorLinkType.M3U8
            ) {
                this.headers = linkHeaders
            }
        )
        return true
    }
}
