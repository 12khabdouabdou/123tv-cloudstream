package com.onethreetv

import com.lagradost.cloudstream3.HomePageList
import com.lagradost.cloudstream3.HomePageResponse
import com.lagradost.cloudstream3.LiveSearchResponse
import com.lagradost.cloudstream3.LoadResponse
import com.lagradost.cloudstream3.MainAPI
import com.lagradost.cloudstream3.MainPageRequest
import com.lagradost.cloudstream3.SearchResponse
import com.lagradost.cloudstream3.SubtitleFile
import com.lagradost.cloudstream3.TvType
import com.lagradost.cloudstream3.newHomePageResponse
import com.lagradost.cloudstream3.newLiveSearchResponse
import com.lagradost.cloudstream3.newLiveStreamLoadResponse
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.newExtractorLink
import java.text.SimpleDateFormat
import java.util.Locale
import java.util.TimeZone
import kotlin.random.Random

/**
 * 123TV (https://www.123tv.online) - Arabic live sports / match channels.
 *
 * Flow:
 *  1. Homepage lists match cards, each card carries a numeric channel slot in `data-match`.
 *  2. GET <api-worker>/api?channel=<slot>  -> {"url":"/<slot>/<hash>"}
 *  3. GET <api-worker><url>                -> JS stub with a location.replace() to the player host
 *  4. GET <player-host>/?channel=<slot>=<visitor-token> -> player page containing `const STREAMS = {...}`
 *  5. Every STREAMS entry is an HLS proxy URL (240/360/480/720/1080). The proxy requires a Referer
 *     header, which is attached to the returned ExtractorLink.
 */
class OneTwoThreeTV : MainAPI() {

    override var mainUrl = "https://www.123tv.online"
    override var name = "123TV"
    override val hasMainPage = true
    override var lang = "ar"
    override val hasQuickSearch = true
    override val hasDownloadSupport = false
    override val supportedTypes = setOf(TvType.Live)

    private data class ChannelInfo(
        val number: String,
        val title: String,
        val poster: String?,
        val start: Long?,
        val end: Long?
    )

    private val siteHeaders = mapOf(
        "User-Agent" to MOBILE_USER_AGENT,
        "Accept-Language" to "ar,en-US;q=0.8,en;q=0.6",
        "Referer" to "$mainUrl/"
    )

    @Volatile
    private var cachedApiBase: String? = null

    // ---------------------------------------------------------------- main page

    override suspend fun getMainPage(page: Int, request: MainPageRequest): HomePageResponse {
        if (page > 1) return newHomePageResponse(listOf<HomePageList>(), hasNext = false)

        val channels = fetchChannels()
        val now = System.currentTimeMillis()

        val live = channels
            .filter { (it.start == null || it.start <= now) && (it.end == null || it.end >= now) }
            .sortedBy { it.start ?: Long.MAX_VALUE }
        val upcoming = channels
            .filter { it.start != null && it.start > now }
            .sortedBy { it.start }
        val ended = channels
            .filter { it.end != null && it.end < now }
            .sortedByDescending { it.end }

        val sections = mutableListOf<HomePageList>()
        if (live.isNotEmpty()) {
            sections.add(HomePageList("مباشر الآن", live.map { channelToSearch(it) }))
        }
        if (upcoming.isNotEmpty()) {
            sections.add(HomePageList("قادمة", upcoming.map { channelToSearch(it) }))
        }
        if (ended.isNotEmpty()) {
            sections.add(HomePageList("منتهية", ended.map { channelToSearch(it) }))
        }

        return newHomePageResponse(sections, hasNext = false)
    }

    override suspend fun search(query: String): List<SearchResponse> {
        val q = query.trim().lowercase()
        if (q.isEmpty()) return emptyList()

        val channels = runCatching { fetchChannels() }.getOrElse { return emptyList() }
        return channels
            .map { it to channelRank(it, q) }
            .filter { it.second > 0 }
            .sortedByDescending { it.second }
            .map { it.first }
            .map { channelToSearch(it) }
    }

    override suspend fun quickSearch(query: String): List<SearchResponse> = search(query)

    // -------------------------------------------------------------------- load

    override suspend fun load(url: String): LoadResponse {
        val number = url.substringAfterLast("/").trim()
        val channels = runCatching { fetchChannels() }.getOrElse { emptyList() }
        val channel = channels.firstOrNull { it.number == number }
        val title = channel?.title ?: "قناة $number"

        val plot = buildString {
            appendLine("رقم القناة: $number")
            channel?.start?.let { appendLine("وقت البداية: ${formatTime(it)}") }
            channel?.end?.let { appendLine("وقت النهاية: ${formatTime(it)}") }
            append("بث مباشر من 123TV")
        }

        val recommendations = channels
            .filter { it.number != number }
            .sortedBy { it.start ?: Long.MAX_VALUE }
            .map { channelToSearch(it) }

        return newLiveStreamLoadResponse(
            name = title,
            url = "$mainUrl/channel/$number",
            dataUrl = number
        ) {
            this.posterUrl = channel?.poster
            this.plot = plot
            this.tags = listOf("Live", "مباشر", "123TV")
            this.recommendations = recommendations
        }
    }

    // --------------------------------------------------------------- loadLinks

    override suspend fun loadLinks(
        data: String,
        isCasting: Boolean,
        subtitleCallback: (SubtitleFile) -> Unit,
        callback: (ExtractorLink) -> Unit
    ): Boolean {
        val number = Regex("\\d+").find(data)?.value ?: return false

        val streams = runCatching { resolveStreams(number) }.getOrElse { emptyMap() }
        if (streams.isEmpty()) return false

        var added = false
        streams.entries.sortedByDescending { it.key }.forEach { (height, streamUrl) ->
            callback.invoke(
                newExtractorLink(
                    source = name,
                    name = "$name ${height}p",
                    url = streamUrl,
                    type = ExtractorLinkType.M3U8
                ) {
                    this.quality = height
                    this.referer = PLAYER_REFERER
                    this.headers = mapOf("User-Agent" to MOBILE_USER_AGENT)
                }
            )
            added = true
        }
        return added
    }

    // ------------------------------------------------------------ site scraping

    /**
     * Reads the match cards from the homepage. Each `div.containerMatch[data-match]` is one channel slot.
     */
    private suspend fun fetchChannels(): List<ChannelInfo> {
        val document = app.get("$mainUrl/?m=1", headers = siteHeaders).document

        return document.select("div.containerMatch[data-match]").mapNotNull { card ->
            val number = card.attr("data-match").trim()
            if (number.isEmpty()) return@mapNotNull null

            val names = card.select("div.asm").map { it.text().trim() }.filter { it.isNotEmpty() }
            val title = when {
                names.size >= 2 -> "${names[0]} vs ${names[1]}"
                names.size == 1 -> names[0]
                else -> "قناة $number"
            }

            val poster = card.selectFirst("img")?.let { img ->
                img.attr("data-src").ifBlank { img.attr("src") }
            }?.takeIf { it.startsWith("http") }

            val dateElement = card.selectFirst(".matchDate")

            ChannelInfo(
                number = number,
                title = title,
                poster = poster,
                start = parseSiteTime(dateElement?.attr("data-start")),
                end = parseSiteTime(dateElement?.attr("data-end"))
            )
        }.distinctBy { it.number }
    }

    /**
     * The site itself normalizes `data-start` / `data-end` by appending `+01:00` (GMT+1).
     */
    private fun parseSiteTime(raw: String?): Long? {
        if (raw.isNullOrBlank()) return null
        return runCatching {
            val format = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss", Locale.US)
            format.timeZone = TimeZone.getTimeZone("GMT+1")
            format.parse(raw.trim())?.time
        }.getOrNull()
    }

    private fun formatTime(millis: Long): String {
        val format = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
        format.timeZone = TimeZone.getTimeZone("GMT+1")
        return "${format.format(millis)} (GMT+1)"
    }

    private fun channelRank(channel: ChannelInfo, query: String): Int = when {
        channel.number == query -> 3
        channel.title.lowercase().contains(query) -> 2
        channel.number.contains(query) -> 1
        else -> 0
    }

    private fun channelToSearch(channel: ChannelInfo): LiveSearchResponse {
        return newLiveSearchResponse(
            name = channel.title,
            url = channel.number,
            type = TvType.Live,
            fix = false
        ) {
            this.posterUrl = channel.poster
            this.lang = "ar"
        }
    }

    // ---------------------------------------------------------------- resolving

    /**
     * Extracts the worker base URL from the homepage script when possible, falls back to the
     * known one. Keeps the extension alive if the worker subdomain changes.
     */
    private suspend fun apiBase(): String {
        cachedApiBase?.let { return it }
        val base = runCatching {
            val html = app.get("$mainUrl/?m=1", headers = siteHeaders).text
            Regex("(https?://[A-Za-z0-9.-]+\\.workers\\.dev)/api\\?channel=")
                .find(html)?.groupValues?.get(1)
        }.getOrNull() ?: API_BASE_FALLBACK

        cachedApiBase = base
        return base
    }

    /**
     * Resolves a channel slot to a map of `<height in px> -> <proxied HLS playlist url>`.
     */
    private suspend fun resolveStreams(number: String): Map<Int, String> {
        val apiBase = apiBase()

        // STEP 1: channel lookup -> {"url":"/<number>/<hash>"}
        val lookup = app.get(
            "$apiBase/api?channel=$number",
            headers = siteHeaders + mapOf("Accept" to "application/json")
        ).text
        val apiPath = Regex("\"url\"\\s*:\\s*\"([^\"]+)\"").find(lookup)?.groupValues?.get(1)
            ?: return emptyMap()

        // STEP 2: intermediate stub page holding the player redirect
        val stubUrl = if (apiPath.startsWith("http")) apiPath else apiBase + apiPath
        val stubPage = app.get(stubUrl, headers = siteHeaders).text
        val playerUrl = buildPlayerUrl(stubPage, number)

        // STEP 3: player page -> const STREAMS = {"240":"https://.../lowest.m3u8", ...}
        val playerPage = app.get(
            playerUrl,
            headers = siteHeaders + mapOf("Referer" to "$mainUrl/")
        ).text
        val streamsJson = Regex("const\\s+STREAMS\\s*=\\s*(\\{[^}]*\\})")
            .find(playerPage)?.groupValues?.get(1)
            ?: return emptyMap()

        return Regex("\"(\\d+)\"\\s*:\\s*\"([^\"]+)\"").findAll(streamsJson)
            .mapNotNull { match ->
                val height = match.groupValues[1].toIntOrNull() ?: return@mapNotNull null
                val url = match.groupValues[2].replace("\\/", "/")
                height to url
            }
            .toMap()
    }

    /**
     * Rebuilds the redirect target from the stub script:
     * `location.replace("https://player.host/"+"?channel="+"17"+"="+s.number)`
     * The page appends a random visitor token, so a random 7-9 digit number is appended here.
     */
    private fun buildPlayerUrl(stubPage: String, number: String): String {
        val token = Random.nextInt(1_000_000, 1_000_000_000)
        val replaceCall = Regex("location\\.replace\\(([^)]+)\\)")
            .find(stubPage)?.groupValues?.get(1)

        if (replaceCall != null) {
            val prefix = Regex("\"([^\"]*)\"").findAll(replaceCall)
                .joinToString("") { it.groupValues[1] }
            if (prefix.startsWith("http") && prefix.contains("channel=")) {
                return prefix + token
            }
        }
        return "$PLAYER_BASE_FALLBACK?channel=$number=$token"
    }

    companion object {
        private const val MOBILE_USER_AGENT =
            "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"

        private const val API_BASE_FALLBACK = "https://square-pine-60f9.123tvapp1.workers.dev"
        private const val PLAYER_BASE_FALLBACK = "https://misty-frog-31a0.123tvapp3.workers.dev/"
        private const val PLAYER_REFERER = "https://misty-frog-31a0.123tvapp3.workers.dev/"
    }
}
