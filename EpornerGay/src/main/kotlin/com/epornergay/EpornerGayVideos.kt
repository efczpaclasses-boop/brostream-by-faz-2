package com.epornergay

import com.fasterxml.jackson.databind.JsonNode
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import com.lagradost.cloudstream3.*
import com.lagradost.cloudstream3.utils.ExtractorLink
import com.lagradost.cloudstream3.utils.ExtractorLinkType
import com.lagradost.cloudstream3.utils.Qualities
import com.lagradost.cloudstream3.utils.newExtractorLink
import java.net.URLEncoder
import java.util.BitSet

/**
 * Gay videos from the official Eporner API v2 search method:
 * `gay=2` (only gay), `lq=0` (low quality excluded), and an `order` value.
 * The catalogue link is the `embed` iframe URL from the response. Playback
 * uses that page's player id and hash, then the same `/xhr/video/` playlist
 * the embed player requests. The playlist's mp4 and hls addresses are passed
 * to CloudStream unchanged.
 *
 * The removed-id dump is about 150MB and is not downloaded: doing that from
 * the homepage cancelled every row on Google TV. Pages are shown unfiltered.
 */
object EpornerGayVideos {

    private const val SEARCH = "https://www.eporner.com/api/v2/video/search/"
    private const val PAGE_SIZE = 30
    private const val MARKER = "ep_gay"
    private const val USER_AGENT =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 Chrome/124.0 Safari/537.36"

    val ORDERS = listOf(
        "top-weekly" to "Top this week",
        "most-popular" to "Most popular",
        "latest" to "Latest",
        "top-rated" to "Top rated",
    )

    val CATEGORIES = listOf(
        "amateur", "bear", "muscle", "latino", "daddy", "twink", "group", "solo",
        "bareback", "jock", "asian", "black", "outdoor", "blowjob", "hunk",
        "compilation", "interracial", "webcam",
    )

    private val mapper = jacksonObjectMapper()

    @com.fasterxml.jackson.annotation.JsonIgnoreProperties(ignoreUnknown = true)
    data class Item(
        val kind: String = MARKER,
        val id: String = "",
        val title: String = "",
        val poster: String? = null,
        val pageUrl: String = "",
        val embedUrl: String = "",
        val views: Long = 0,
        val tags: List<String> = emptyList(),
    )

    fun rows(): List<OfficialRow> {
        val rows = ORDERS.map { (order, label) ->
            OfficialRow("EP|$order|all", "Eporner · $label", core = true, defaultOn = true)
        }.toMutableList()
        CATEGORIES.forEach { query ->
            rows += OfficialRow("EP|top-weekly|$query", "Eporner · $query", core = false, defaultOn = false)
        }
        return rows
    }

    fun handlesRow(data: String): Boolean = data.startsWith("EP|")
    fun handles(data: String): Boolean = data.contains("\"kind\":\"$MARKER\"")

    internal fun parts(row: String): Pair<String, String> {
        val bits = row.split('|')
        val order = bits.getOrNull(1)?.takeIf { it in ORDERS.map { order -> order.first } } ?: "top-weekly"
        val query = bits.getOrNull(2)?.takeIf { it.isNotBlank() } ?: "all"
        return order to query
    }

    internal fun searchQuery(query: String): String = if (query == "all") "gay" else query

    /** Drops titles that are not gay-male. `gay=2` still includes trans results. */
    internal fun gayMaleTitle(title: String): Boolean {
        if (title.isBlank()) return false
        return !NON_MALE_TITLE.containsMatchIn(title)
    }

    internal fun apiUrl(page: Int, order: String, query: String): String =
        SEARCH + "?gay=2&lq=0&format=json&thumbsize=medium&per_page=$PAGE_SIZE" +
            "&page=${page.coerceAtLeast(1)}" +
            "&order=${URLEncoder.encode(order, "UTF-8")}" +
            "&query=${URLEncoder.encode(searchQuery(query), "UTF-8")}"

    internal fun parseSearch(body: String): EpornerSearchResponse =
        runCatching { mapper.readValue<EpornerSearchResponse>(body) }.getOrDefault(EpornerSearchResponse())

    internal fun removedIds(body: String): Set<String> {
        val trimmed = body.trim()
        if (trimmed.startsWith("[")) {
            val node = runCatching { mapper.readTree(trimmed) }.getOrNull() ?: return emptySet()
            return node.mapNotNull { it.get("id")?.asText() }.filter { it.isNotBlank() }.toSet()
        }
        return trimmed.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toSet()
    }

    internal fun withoutRemoved(videos: List<EpornerVideo>, removed: Set<String>): List<EpornerVideo> =
        videos.filter { it.id.isBlank() || it.id !in removed }

    internal fun withoutRemoved(videos: List<EpornerVideo>, removed: RemovedIdBloom): List<EpornerVideo> =
        videos.filter { it.id.isBlank() || !removed.mightContain(it.id) }

    internal fun embedUrl(video: EpornerVideo): String? {
        val value = video.embed.trim()
        if (value.startsWith("http")) return value.replace("\\/", "/")
        return officialEmbedSrc(value)
    }

    private fun item(video: EpornerVideo): Item? {
        val embed = embedUrl(video) ?: return null
        if (video.id.isBlank() || video.title.isBlank()) return null
        return Item(
            id = video.id,
            title = video.title,
            poster = video.defaultThumb?.src?.takeIf { it.startsWith("http") },
            pageUrl = video.url.takeIf { it.startsWith("http") } ?: embed,
            embedUrl = embed,
            views = video.views,
            tags = video.keywords.split(',').map { it.trim() }.filter { it.isNotEmpty() }.take(12),
        )
    }

    private suspend fun fetch(page: Int, order: String, query: String): Pair<List<Item>, Boolean> {
        val body = runCatching { app.get(apiUrl(page, order, query), timeout = 25).text }.getOrNull()
            ?: return emptyList<Item>() to false
        val parsed = parseSearch(body)
        val kept = EpornerRemovedFeed.apply(parsed.videos)
        val items = kept.mapNotNull(::item).filter { gayMaleTitle(it.title) }
        return items to (page < parsed.totalPages && items.isNotEmpty())
    }

    suspend fun homePage(api: MainAPI, page: Int, rowName: String, rowKey: String): HomePageResponse {
        val (order, query) = parts(rowKey)
        val (items, more) = fetch(page, order, query)
        val cards = items.map { entry ->
            api.newMovieSearchResponse(entry.title, mapper.writeValueAsString(entry), TvType.NSFW, false) {
                posterUrl = entry.poster
            }
        }
        return newHomePageResponse(HomePageList(rowName, cards, true), hasNext = more)
    }

    suspend fun search(api: MainAPI, query: String): List<SearchResponse> {
        if (query.isBlank()) return emptyList()
        val (items, _) = fetch(1, "most-popular", query.trim())
        return items.map { entry ->
            api.newMovieSearchResponse(entry.title, mapper.writeValueAsString(entry), TvType.NSFW, false) { posterUrl = entry.poster }
        }
    }

    suspend fun load(api: MainAPI, data: String): LoadResponse? {
        val item = runCatching { mapper.readValue<Item>(data) }.getOrNull()?.takeIf { it.kind == MARKER && it.embedUrl.startsWith("http") }
            ?: return null
        return api.newMovieLoadResponse(item.title, item.embedUrl, TvType.NSFW, data) {
            posterUrl = item.poster
            plot = "Official embed: ${item.embedUrl}"
            tags = item.tags
        }
    }

    /**
     * The search API's `embed` field is an iframe page. That page publishes the
     * player id and hash, and the player turns them into `/xhr/video/{id}`.
     * The JSON playlist is what the embed plays; those file addresses are the
     * links handed to CloudStream.
     */
    suspend fun loadLinks(data: String, callback: (ExtractorLink) -> Unit): Boolean {
        val item = runCatching { mapper.readValue<Item>(data) }.getOrNull()
            ?.takeIf { it.kind == MARKER && it.embedUrl.startsWith("https://") }
            ?: return false
        val html = runCatching {
            app.get(item.embedUrl, headers = pageHeaders(item.embedUrl), timeout = 25).text
        }.getOrNull() ?: return false
        val config = playerConfig(html) ?: return false
        val playlist = playlistUrl(config.vid, config.hash) ?: return false
        val body = runCatching {
            app.get(playlist, headers = playlistHeaders(item.embedUrl), timeout = 25).text
        }.getOrNull() ?: return false
        val sources = playableSources(body)
        if (sources.isEmpty()) return false
        sources.forEach { source ->
            callback(
                newExtractorLink(
                    "Eporner",
                    source.label,
                    source.url,
                    if (source.hls) ExtractorLinkType.M3U8 else ExtractorLinkType.VIDEO,
                ) {
                    referer = item.embedUrl
                    quality = source.height.takeIf { it > 0 } ?: Qualities.Unknown.value
                    headers = mapOf("User-Agent" to USER_AGENT, "Referer" to item.embedUrl)
                },
            )
        }
        return true
    }

    internal data class PlayerConfig(val vid: String, val hash: String)

    internal data class PlayableSource(
        val label: String,
        val url: String,
        val hls: Boolean,
        val height: Int,
    )

    /** Same 8-hex-digit base36 join the embed player applies to `EP.video.player.hash`. */
    internal fun playerHash(hash: String): String? {
        if (!hash.matches(Regex("[0-9a-fA-F]{32}"))) return null
        return (0 until 32 step 8).joinToString("") { start ->
            hash.substring(start, start + 8).toLong(16).toString(36)
        }
    }

    internal fun playerConfig(html: String): PlayerConfig? {
        val vid = Regex("""EP\.video\.player\.vid\s*=\s*['"]([A-Za-z0-9]+)['"]""")
            .find(html)?.groupValues?.get(1)
        val hash = Regex("""EP\.video\.player\.hash\s*=\s*['"]([0-9a-fA-F]{32})['"]""")
            .find(html)?.groupValues?.get(1)
        if (vid.isNullOrBlank() || hash == null) return null
        return PlayerConfig(vid, hash)
    }

    internal fun playlistUrl(vid: String, hash: String, now: Long = System.currentTimeMillis()): String? {
        if (!vid.matches(Regex("[A-Za-z0-9]+"))) return null
        val encoded = playerHash(hash) ?: return null
        return buildString {
            append("https://www.eporner.com/xhr/video/")
            append(vid)
            append("?hash=")
            append(URLEncoder.encode(encoded, "UTF-8"))
            append("&domain=www.eporner.com&pixelRatio=1&playerWidth=1920&playerHeight=1080")
            append("&fallback=false&embed=true&supportedFormats=")
            append(URLEncoder.encode("mp4,hls", "UTF-8"))
            append("&_=")
            append(now)
        }
    }

    internal fun playableSources(body: String): List<PlayableSource> {
        val root = runCatching { mapper.readTree(body) }.getOrNull() ?: return emptyList()
        val available = root.get("available")
        if (available != null && available.isBoolean && !available.asBoolean()) return emptyList()
        val sources = root.path("sources")
        val found = mutableListOf<PlayableSource>()
        val mp4 = sources.path("mp4")
        if (mp4.isObject) {
            mp4.fields().forEach { (label, node) ->
                addSource(found, label, node, hls = false)
            }
        }
        val hls = sources.path("hls")
        if (hls.isObject) {
            hls.fields().forEach { (label, node) ->
                addSource(found, label, node, hls = true)
            }
        }
        return found.sortedByDescending { it.height }
    }

    private fun addSource(
        found: MutableList<PlayableSource>,
        label: String,
        node: JsonNode,
        hls: Boolean,
    ) {
        val url = node.path("src").asText("")
        if (!url.startsWith("https://")) return
        val short = node.path("labelShort").asText("").ifBlank { label }
        val height = Regex("(\\d{3,4})").find(short)?.groupValues?.get(1)?.toIntOrNull()
            ?: Regex("(\\d{3,4})").find(label)?.groupValues?.get(1)?.toIntOrNull()
            ?: 0
        val name = if (height > 0) "Eporner ${height}p" else "Eporner $short"
        found += PlayableSource(name, url, hls, height)
    }

    private fun pageHeaders(referer: String) = mapOf(
        "User-Agent" to USER_AGENT,
        "Accept" to "text/html,application/xhtml+xml",
        "Referer" to referer,
    )

    private fun playlistHeaders(referer: String) = mapOf(
        "User-Agent" to USER_AGENT,
        "Accept" to "application/json",
        "Referer" to referer,
        "X-Requested-With" to "XMLHttpRequest",
    )

    private val NON_MALE_TITLE = Regex(
        "\\b(lesbian|shemale|trans|tranny|ladyboy|futa|tgirl|t-girl)\\b",
        RegexOption.IGNORE_CASE,
    )
}

/** Compact membership test for the large removed-id feed. */
internal class RemovedIdBloom(bits: Int = 1 shl 27, private val hashCount: Int = 4) {
    private val mask = bits - 1
    private val bits = BitSet(bits)

    fun add(id: String) {
        if (id.isBlank()) return
        repeat(hashCount) { seed -> bits.set(index(id, seed)) }
    }

    fun mightContain(id: String): Boolean {
        if (id.isBlank()) return false
        return (0 until hashCount).all { seed -> bits.get(index(id, seed)) }
    }

    private fun index(id: String, seed: Int): Int {
        var hash = seed * 0x9E3779B9.toInt()
        id.forEach { char -> hash = hash * 16777619 xor char.code }
        return hash and mask
    }
}

/**
 * The documented removed-id dump is about 150MB. Starting it from the homepage
 * starved Google TV and got CloudStream's single homepage timeout to cancel
 * every row. Catalogue rows are shown without that filter.
 */
internal object EpornerRemovedFeed {
    fun apply(videos: List<EpornerVideo>): List<EpornerVideo> = videos
}

internal fun epornerRate(node: JsonNode?): Double = when {
    node == null || node.isNull -> 0.0
    node.isNumber -> node.asDouble()
    node.isTextual -> node.asText().toDoubleOrNull() ?: 0.0
    else -> 0.0
}
