package com.mochyy.muzo

import com.mochyy.mochymusic.module.AccountState
import com.mochyy.mochymusic.module.CatalogTrack
import com.mochyy.mochymusic.module.DiagnosticStep
import com.mochyy.mochymusic.module.FieldKind
import com.mochyy.mochymusic.module.HttpRequest
import com.mochyy.mochymusic.module.MODULE_API_VERSION
import com.mochyy.mochymusic.module.MatchedTrack
import com.mochyy.mochymusic.module.ModuleFeature
import com.mochyy.mochymusic.module.ModuleField
import com.mochyy.mochymusic.module.ModuleFields
import com.mochyy.mochymusic.module.ModuleHost
import com.mochyy.mochymusic.module.ModuleInfo
import com.mochyy.mochymusic.module.ResolveResult
import com.mochyy.mochymusic.module.SourceModule
import com.mochyy.mochymusic.module.SourceStream
import com.mochyy.mochymusic.module.StreamFormat
import com.mochyy.mochymusic.module.StreamOption
import com.mochyy.mochymusic.module.TrackMatcher
import com.mochyy.mochymusic.module.TrackQuery
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import java.net.URLEncoder
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

/**
 * Mochy SourceModule for Muzo Data (https://data.kouzu.in).
 *
 * Credit optimization strategy:
 * - Fast path: when TrackQuery.videoId is already an 11-char YouTube ID, skips search (0 search credits).
 * - Search path: uses /api/v1/ytm/search (0.25 credit) with TrackMatcher + in-memory LRU & miss caching.
 * - Stream path: uses /api/v1/stream?id=... (1 credit — identical cost to /stream/lossless or /stream/aac)
 *   so both FLAC and AAC URLs are fetched in a single 1-credit call, making quality fallback 0 extra credits.
 * - Stream responses are cached in-memory for 2 hours (well within the ~4h CDN signature expiry) so replays
 *   and quality-setting changes cost 0 extra credits.
 * - Uncached tracks are queued via /api/v1/stream/add (0 credits, no key) when auto_ingest is enabled.
 */
class MuzoDataModule : SourceModule, ModuleFields {

    override val info = ModuleInfo(
        id = ID,
        name = "Muzo Data",
        version = "1.0.1",
        description = "True lossless FLAC & AAC streaming via data.kouzu.in with minimal credit usage",
        apiVersion = MODULE_API_VERSION,
        sourceUrl = "https://github.com/Void-0028/mochy-muzo-data",
        author = "Void-0028",
    )

    override val adds: Set<ModuleFeature> = setOf(ModuleFeature.AudioSource)

    override val fields: List<ModuleField> = listOf(
        ModuleField(
            id = FIELD_API_KEY,
            label = "Muzo Data API Key",
            kind = FieldKind.Text,
            default = "",
            hint = "muzo_live_...",
            description = "Your API key from data.kouzu.in/console",
        ),
        ModuleField(
            id = FIELD_QUALITY_ORDER,
            label = "Quality priority",
            kind = FieldKind.Select,
            options = listOf(
                StreamOption(ORDER_LOSSLESS_FIRST, "Lossless first", "Prefer FLAC lossless, fallback to AAC if enabled"),
                StreamOption(ORDER_AAC_FIRST, "AAC first", "Prefer AAC (M4A), fallback to Lossless if enabled"),
            ),
            default = ORDER_LOSSLESS_FIRST,
            description = "Which quality to pick first when both are available",
        ),
        ModuleField(
            id = FIELD_ENABLE_LOSSLESS,
            label = "Enable Lossless (FLAC)",
            kind = FieldKind.Toggle,
            default = "true",
            description = "Allow true lossless FLAC streams",
        ),
        ModuleField(
            id = FIELD_ENABLE_AAC,
            label = "Enable AAC (M4A)",
            kind = FieldKind.Toggle,
            default = "true",
            description = "Allow compressed AAC (M4A) streams",
        ),
        ModuleField(
            id = FIELD_ENABLE_FALLBACK,
            label = "Fallback to other quality",
            kind = FieldKind.Toggle,
            default = "true",
            description = "If the preferred quality is unavailable, play the other enabled quality (0 extra credits)",
        ),
        ModuleField(
            id = FIELD_AUTO_INGEST,
            label = "Auto-queue missing tracks",
            kind = FieldKind.Toggle,
            default = "true",
            description = "Queue uncached tracks via /api/v1/stream/add (free, 0 credits) for future playback",
        ),
    )

    private lateinit var host: ModuleHost
    private val json = Json { ignoreUnknownKeys = true }

    @Volatile
    private var settings: Map<String, String> = emptyMap()

    @Volatile
    private var quotaBlockedUntilMs: Long = 0L

    private val searchCache = Collections.synchronizedMap(
        object : LinkedHashMap<String, CachedSearch>(128, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedSearch>?) = size > 250
        }
    )

    private val streamCache = Collections.synchronizedMap(
        object : LinkedHashMap<String, CachedStream>(128, 0.75f, true) {
            override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, CachedStream>?) = size > 250
        }
    )

    private val missCache = ConcurrentHashMap<String, Long>()
    private val queuedIngestIds = Collections.synchronizedSet(HashSet<String>())

    override fun attach(host: ModuleHost) {
        this.host = host
    }

    override fun onFields(values: Map<String, String>) {
        val prevKey = apiKey()
        settings = values
        for ((k, v) in values) {
            host.storage.set(k, v)
        }
        val newKey = apiKey()
        if (newKey != prevKey) {
            host.storage.set(STORAGE_ACCOUNT_STATUS, null)
        }
    }

    override fun accountState(): AccountState {
        val key = apiKey()
        if (key.isBlank()) return AccountState.SignedOut
        val cachedStatus = host.storage.get(STORAGE_ACCOUNT_STATUS)
        return if (!cachedStatus.isNullOrBlank()) {
            AccountState.SignedIn(cachedStatus)
        } else {
            AccountState.SignedIn("API key configured")
        }
    }

    override suspend fun verifyAccount(): AccountState {
        val key = apiKey()
        if (key.isBlank()) return AccountState.SignedOut

        val res = runCatching {
            host.http(
                HttpRequest(
                    url = "$BASE_URL/api/v1/user/usage",
                    headers = authHeaders(key),
                )
            )
        }.getOrNull() ?: return AccountState.Expired("Muzo Data unreachable")

        if (res.code == 401 || res.code == 403) {
            host.storage.set(STORAGE_ACCOUNT_STATUS, null)
            return AccountState.Expired("Invalid Muzo Data API key (${res.code})")
        }
        if (!res.ok) {
            return AccountState.Expired("Muzo Data error (${res.code})")
        }

        val root = runCatching { json.parseToJsonElement(res.text).jsonObject }.getOrNull()
        val label = if (root != null) {
            val tier = root.str("validityLabel") ?: "Active"
            val remaining = root.int("remainingToday")
            val limit = root.int("dailyLimit")
            if (remaining != null && limit != null) {
                "$tier · $remaining/$limit credits left"
            } else {
                tier
            }
        } else {
            "API key valid"
        }
        host.storage.set(STORAGE_ACCOUNT_STATUS, label)
        return AccountState.SignedIn(label)
    }

    override fun signOut() {
        searchCache.clear()
        streamCache.clear()
        missCache.clear()
        queuedIngestIds.clear()
        quotaBlockedUntilMs = 0L
        host.storage.set(STORAGE_ACCOUNT_STATUS, null)
    }

    override suspend fun resolve(track: TrackQuery, picks: Map<String, String>): ResolveResult =
        diagnose(track, picks) {}

    override suspend fun diagnose(
        track: TrackQuery,
        picks: Map<String, String>,
        report: (DiagnosticStep) -> Unit,
    ): ResolveResult {
        val key = apiKey()
        if (key.isBlank()) {
            report(DiagnosticStep("API key", false, "Set your Muzo Data API key in module settings"))
            return ResolveResult.Unavailable("Set your Muzo Data API key in module settings")
        }

        val config = currentConfig(picks)
        if (!config.enableLossless && !config.enableAac) {
            report(DiagnosticStep("Quality", false, "Both Lossless and AAC are disabled in settings"))
            return ResolveResult.Unavailable("Both Lossless and AAC are disabled in Muzo Data settings")
        }

        val now = System.currentTimeMillis()
        if (now < quotaBlockedUntilMs) {
            report(DiagnosticStep("Quota", false, "Daily Muzo Data credits exhausted; waiting before retry"))
            return ResolveResult.Unavailable("Muzo Data daily credits exhausted")
        }

        // 1. Resolve YouTube videoId (0 credits if TrackQuery already has a valid 11-char videoId)
        val candidates = resolveCandidates(track, key, report)
            ?: return ResolveResult.Unavailable("Muzo Data search failed")

        if (candidates.isEmpty()) {
            report(DiagnosticStep("Find the song", false, "No matching song found for \"${track.title}\""))
            return ResolveResult.NotFound("No matching song on Muzo Data")
        }

        // 2. Fetch stream from /api/v1/stream?id=... (1 credit for both lossless + aac)
        // Only try a 2nd candidate if the 1st has no playable stream for the user's enabled qualities.
        val maxAttempts = minOf(candidates.size, 2)
        var lastReason = "No playable stream available"
        var lastWasQuotaOrAuth = false

        for (i in 0 until maxAttempts) {
            val candidate = candidates[i]
            val videoId = candidate.track.id
            report(DiagnosticStep("Stream", null, "Checking streams for $videoId…"))

            when (val streamFetch = fetchStreamPayload(videoId, key)) {
                is StreamFetch.Error -> {
                    lastReason = streamFetch.reason
                    if (streamFetch.fatal) {
                        lastWasQuotaOrAuth = true
                        report(DiagnosticStep("Stream", false, lastReason))
                        return ResolveResult.Unavailable(lastReason)
                    }
                    if (streamFetch.queueIngest && config.autoIngest) {
                        queueIngest(videoId)
                    }
                }
                is StreamFetch.Success -> {
                    val selected = pickQuality(streamFetch.payload, config, key)
                    if (selected != null) {
                        val matched = MatchedTrack(
                            id = videoId,
                            title = candidate.track.title.ifBlank { streamFetch.payload.name ?: track.title },
                            artist = candidate.track.artist.ifBlank { streamFetch.payload.artist ?: track.artists.joinToString(", ") },
                            album = candidate.track.album ?: track.album,
                            durationMs = candidate.track.durationMs ?: track.durationMs,
                            confidence = candidate.score,
                        )
                        report(DiagnosticStep("Stream", true, "${selected.qualityLabel} (${selected.codec})"))
                        return ResolveResult.Found(
                            SourceStream(
                                url = selected.url,
                                format = StreamFormat.Progressive,
                                headers = authHeaders(key),
                                sourceLabel = "Muzo Data",
                                qualityLabel = selected.qualityLabel,
                                matched = matched,
                                codec = selected.codec,
                            )
                        )
                    } else {
                        lastReason = "Requested quality unavailable for $videoId"
                        if (config.autoIngest && !streamFetch.payload.losslessAvailable && !streamFetch.payload.m4aAvailable) {
                            queueIngest(videoId)
                        }
                    }
                }
            }
        }

        if (!lastWasQuotaOrAuth) {
            report(DiagnosticStep("Stream", false, lastReason))
        }
        return ResolveResult.NotFound(lastReason)
    }

    private fun resolveCandidates(
        track: TrackQuery,
        key: String,
        report: (DiagnosticStep) -> Unit,
    ): List<TrackMatcher.Scored>? {
        val directId = track.videoId?.trim()
        if (directId != null && YT_ID_REGEX.matches(directId)) {
            report(DiagnosticStep("Find the song", true, "Using direct track ID $directId (0 search credits)"))
            val directTrack = CatalogTrack(
                id = directId,
                title = track.title,
                artist = track.artists.joinToString(", "),
                album = track.album,
                durationMs = track.durationMs,
                isrc = track.isrc,
            )
            return listOf(TrackMatcher.Scored(directTrack, 1f))
        }

        val cacheKey = buildSearchCacheKey(track)
        val now = System.currentTimeMillis()
        val missedAt = missCache[cacheKey]
        if (missedAt != null && now - missedAt < MISS_TTL_MS) {
            report(DiagnosticStep("Find the song", false, "Cached miss for \"${track.title}\""))
            return emptyList()
        }

        val cached = searchCache[cacheKey]
        if (cached != null && now - cached.cachedAtMs < SEARCH_TTL_MS) {
            report(DiagnosticStep("Find the song", true, "Cached match: ${cached.matches.firstOrNull()?.track?.title ?: "none"}"))
            return cached.matches
        }

        val coreTitle = TrackMatcher.core(track.title).ifBlank { track.title.trim() }
        val firstArtist = track.artists.firstOrNull().orEmpty().trim()
        val query = "$coreTitle $firstArtist".trim()
        if (query.isBlank()) return emptyList()

        report(DiagnosticStep("Find the song", null, "Searching Muzo YTM for \"$query\"…"))
        val songResults = searchYtm(query, filterSongs = true, key = key) ?: return null
        var ranked = TrackMatcher.ranked(track, songResults)

        // Fallback: if songs-only filter missed (e.g. track indexed as video/alt cut), try unfiltered search once
        if (ranked.isEmpty()) {
            val allResults = searchYtm(query, filterSongs = false, key = key) ?: return null
            ranked = TrackMatcher.ranked(track, allResults)
        }

        if (ranked.isEmpty()) {
            missCache[cacheKey] = now
            return emptyList()
        }

        searchCache[cacheKey] = CachedSearch(ranked, now)
        val top = ranked.first().track
        report(DiagnosticStep("Find the song", true, "${top.title} · ${top.artist}"))
        return ranked
    }

    private fun searchYtm(query: String, filterSongs: Boolean, key: String): List<CatalogTrack>? {
        val encoded = URLEncoder.encode(query, "UTF-8")
        val filterParam = if (filterSongs) "&filter=songs" else ""
        val url = "$BASE_URL/api/v1/ytm/search?q=$encoded$filterParam&limit=8"

        val res = runCatching {
            host.http(HttpRequest(url = url, headers = authHeaders(key)))
        }.getOrNull() ?: return null

        if (res.code == 429) {
            markQuotaBlocked(res.header("retry-after"))
            return null
        }
        if (!res.ok) return null

        return parseYtmSearchItems(res.text)
    }

    private fun parseYtmSearchItems(body: String): List<CatalogTrack> {
        val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return emptyList()
        val items = root["items"] as? JsonArray ?: return emptyList()
        val out = ArrayList<CatalogTrack>(items.size)

        for (el in items) {
            val obj = el as? JsonObject ?: continue
            val type = obj.str("type")?.lowercase()
            if (type != null && type != "song" && type != "video") continue

            val videoId = obj.str("videoId")?.trim().orEmpty().ifBlank { obj.str("id")?.trim().orEmpty() }
            if (!YT_ID_REGEX.matches(videoId)) continue

            val title = obj.str("title")?.trim().orEmpty()
            if (title.isBlank()) continue

            val artistNames = (obj["artists"] as? JsonArray)?.mapNotNull { a ->
                (a as? JsonObject)?.str("name")?.trim()?.takeIf { it.isNotEmpty() }
            }.orEmpty()
            val artist = artistNames.joinToString(", ")
            val album = (obj["album"] as? JsonObject)?.str("name")?.trim()
            val durationMs = obj.int("durationSeconds")?.let { it * 1000L }
                ?: parseDurationTextMs(obj.str("duration"))

            out += CatalogTrack(
                id = videoId,
                title = title,
                artist = artist,
                album = album,
                durationMs = durationMs,
            )
        }
        return out
    }

    private fun fetchStreamPayload(videoId: String, key: String): StreamFetch {
        val now = System.currentTimeMillis()
        val cached = streamCache[videoId]
        if (cached != null && now - cached.cachedAtMs < STREAM_TTL_MS) {
            return StreamFetch.Success(cached.payload)
        }

        val url = "$BASE_URL/api/v1/stream?id=${URLEncoder.encode(videoId, "UTF-8")}"
        val res = runCatching {
            host.http(HttpRequest(url = url, headers = authHeaders(key)))
        }.getOrNull() ?: return StreamFetch.Error("Muzo Data unreachable", fatal = false, queueIngest = false)

        if (res.code == 401 || res.code == 403) {
            return StreamFetch.Error("Invalid Muzo Data API key (${res.code})", fatal = true, queueIngest = false)
        }
        if (res.code == 429) {
            markQuotaBlocked(res.header("retry-after"))
            return StreamFetch.Error("Muzo Data daily credits exhausted (429)", fatal = true, queueIngest = false)
        }
        if (res.code == 404) {
            return StreamFetch.Error("Track $videoId not in Muzo catalog yet", fatal = false, queueIngest = true)
        }
        if (!res.ok) {
            return StreamFetch.Error("Muzo Data returned ${res.code}", fatal = false, queueIngest = false)
        }

        val payload = parseStreamPayload(res.text)
            ?: return StreamFetch.Error("Invalid response from Muzo Data", fatal = false, queueIngest = false)

        streamCache[videoId] = CachedStream(payload, now)
        return StreamFetch.Success(payload)
    }

    private fun parseStreamPayload(body: String): StreamPayload? {
        val root = runCatching { json.parseToJsonElement(body).jsonObject }.getOrNull() ?: return null
        val avail = root["available"] as? JsonObject
        val losslessAvail = avail?.bool("lossless") ?: false
        val m4aAvail = avail?.bool("m4a") ?: false

        val losslessUrls = root.stringList("losslessUrls").ifEmpty {
            listOfNotNull(root.str("losslessUrl")?.takeIf { it.isNotBlank() })
        }
        val m4aUrls = root.stringList("m4aUrls").ifEmpty {
            listOfNotNull(root.str("m4aUrl")?.takeIf { it.isNotBlank() })
        }

        return StreamPayload(
            id = root.str("id").orEmpty(),
            name = root.str("name"),
            artist = root.str("artist"),
            losslessAvailable = losslessAvail || losslessUrls.isNotEmpty(),
            m4aAvailable = m4aAvail || m4aUrls.isNotEmpty(),
            losslessUrls = losslessUrls,
            m4aUrls = m4aUrls,
        )
    }

    internal fun pickQuality(payload: StreamPayload, config: QualityConfig, key: String): SelectedStream? {
        val order = buildQualityOrder(config)
        for (q in order) {
            when (q) {
                QualityKind.LOSSLESS -> {
                    if (payload.losslessAvailable && payload.losslessUrls.isNotEmpty()) {
                        val workingUrl = probePlayableUrl(payload.losslessUrls, key)
                        if (workingUrl != null) {
                            return SelectedStream(url = workingUrl, codec = "FLAC", qualityLabel = "Lossless FLAC")
                        }
                    }
                }
                QualityKind.AAC -> {
                    if (payload.m4aAvailable && payload.m4aUrls.isNotEmpty()) {
                        val workingUrl = probePlayableUrl(payload.m4aUrls, key)
                        if (workingUrl != null) {
                            return SelectedStream(url = workingUrl, codec = "AAC", qualityLabel = "AAC M4A")
                        }
                    }
                }
            }
        }
        return null
    }

    private fun probePlayableUrl(urls: List<String>, key: String): String? {
        for (url in urls) {
            val res = runCatching {
                host.http(
                    HttpRequest(
                        url = url,
                        headers = mapOf(
                            "Authorization" to "Bearer $key",
                            "Range" to "bytes=0-0",
                        ),
                    )
                )
            }.getOrNull()
            if (res != null && (res.code == 200 || res.code == 206)) {
                return url
            }
        }
        return null
    }

    internal fun buildQualityOrder(config: QualityConfig): List<QualityKind> {
        val preferred = if (config.qualityOrder == ORDER_AAC_FIRST) QualityKind.AAC else QualityKind.LOSSLESS
        val secondary = if (preferred == QualityKind.AAC) QualityKind.LOSSLESS else QualityKind.AAC

        fun isEnabled(kind: QualityKind): Boolean = when (kind) {
            QualityKind.LOSSLESS -> config.enableLossless
            QualityKind.AAC -> config.enableAac
        }

        val result = ArrayList<QualityKind>(2)
        if (isEnabled(preferred)) {
            result += preferred
            if (config.enableFallback && isEnabled(secondary)) {
                result += secondary
            }
        } else if (isEnabled(secondary)) {
            // If preferred quality is toggled off, use the enabled quality
            result += secondary
        }
        return result
    }

    private fun queueIngest(videoId: String) {
        if (!YT_ID_REGEX.matches(videoId)) return
        if (!queuedIngestIds.add(videoId)) return
        runCatching {
            host.http(HttpRequest(url = "$BASE_URL/api/v1/stream/add?ids=$videoId"))
        }
    }

    private fun markQuotaBlocked(retryAfterHeader: String?) {
        val seconds = retryAfterHeader?.trim()?.toLongOrNull()?.coerceIn(30L, 86_400L) ?: 300L
        quotaBlockedUntilMs = System.currentTimeMillis() + seconds * 1000L
    }

    private fun currentConfig(picks: Map<String, String>): QualityConfig {
        fun read(key: String, default: String): String =
            picks[key]?.takeIf { it.isNotBlank() }
                ?: settings[key]?.takeIf { it.isNotBlank() }
                ?: host.storage.get(key)?.takeIf { it.isNotBlank() }
                ?: default

        return QualityConfig(
            qualityOrder = read(FIELD_QUALITY_ORDER, ORDER_LOSSLESS_FIRST),
            enableLossless = read(FIELD_ENABLE_LOSSLESS, "true").equals("true", ignoreCase = true),
            enableAac = read(FIELD_ENABLE_AAC, "true").equals("true", ignoreCase = true),
            enableFallback = read(FIELD_ENABLE_FALLBACK, "true").equals("true", ignoreCase = true),
            autoIngest = read(FIELD_AUTO_INGEST, "true").equals("true", ignoreCase = true),
        )
    }

    private fun apiKey(): String =
        (settings[FIELD_API_KEY] ?: host.storage.get(FIELD_API_KEY)).orEmpty().trim()

    private fun authHeaders(key: String): Map<String, String> = mapOf(
        "Authorization" to "Bearer $key",
        "Accept" to "application/json",
    )

    private fun buildSearchCacheKey(track: TrackQuery): String =
        "${TrackMatcher.core(track.title)}|${track.artists.firstOrNull().orEmpty().lowercase()}|${track.durationMs ?: 0L}"

    private fun parseDurationTextMs(raw: String?): Long? {
        if (raw.isNullOrBlank()) return null
        val parts = raw.trim().split(":").mapNotNull { it.toLongOrNull() }
        return when (parts.size) {
            2 -> (parts[0] * 60 + parts[1]) * 1000L
            3 -> (parts[0] * 3600 + parts[1] * 60 + parts[2]) * 1000L
            else -> null
        }
    }

    private fun JsonObject.str(key: String): String? =
        (this[key] as? JsonPrimitive)?.contentOrNull

    private fun JsonObject.int(key: String): Int? =
        (this[key] as? JsonPrimitive)?.intOrNull

    private fun JsonObject.bool(key: String): Boolean? =
        (this[key] as? JsonPrimitive)?.booleanOrNull

    private fun JsonObject.stringList(key: String): List<String> =
        (this[key] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.takeIf { s -> s.isNotBlank() } }.orEmpty()

    internal enum class QualityKind { LOSSLESS, AAC }

    internal data class QualityConfig(
        val qualityOrder: String,
        val enableLossless: Boolean,
        val enableAac: Boolean,
        val enableFallback: Boolean,
        val autoIngest: Boolean,
    )

    internal data class StreamPayload(
        val id: String,
        val name: String?,
        val artist: String?,
        val losslessAvailable: Boolean,
        val m4aAvailable: Boolean,
        val losslessUrls: List<String>,
        val m4aUrls: List<String>,
    )

    internal data class SelectedStream(
        val url: String,
        val codec: String,
        val qualityLabel: String,
    )

    private sealed interface StreamFetch {
        data class Success(val payload: StreamPayload) : StreamFetch
        data class Error(val reason: String, val fatal: Boolean, val queueIngest: Boolean) : StreamFetch
    }

    private data class CachedSearch(val matches: List<TrackMatcher.Scored>, val cachedAtMs: Long)
    private data class CachedStream(val payload: StreamPayload, val cachedAtMs: Long)

    companion object {
        const val ID = "muzo_data"
        const val BASE_URL = "https://data.kouzu.in"

        const val FIELD_API_KEY = "api_key"
        const val FIELD_QUALITY_ORDER = "quality_order"
        const val FIELD_ENABLE_LOSSLESS = "enable_lossless"
        const val FIELD_ENABLE_AAC = "enable_aac"
        const val FIELD_ENABLE_FALLBACK = "enable_fallback"
        const val FIELD_AUTO_INGEST = "auto_ingest"

        const val ORDER_LOSSLESS_FIRST = "lossless_first"
        const val ORDER_AAC_FIRST = "aac_first"

        private const val STORAGE_ACCOUNT_STATUS = "muzo_account_status"
        private const val SEARCH_TTL_MS = 3 * 60 * 60 * 1000L
        private const val STREAM_TTL_MS = 3 * 60 * 60 * 1000L
        private const val MISS_TTL_MS = 10 * 60 * 1000L

        private val YT_ID_REGEX = Regex("^[A-Za-z0-9_-]{11}$")
    }
}
