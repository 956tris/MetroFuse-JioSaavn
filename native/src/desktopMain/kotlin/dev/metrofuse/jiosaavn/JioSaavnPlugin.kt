// Metrolist Project (C) 2026, GPL-3.0. See SOURCE.
package dev.metrofuse.jiosaavn

import dev.metrofuse.api.AudioCapabilities
import dev.metrofuse.api.AudioQuery
import dev.metrofuse.api.AudioResult
import dev.metrofuse.api.AudioSource
import dev.metrofuse.api.CatalogProvider
import dev.metrofuse.api.HomePlugin
import dev.metrofuse.api.HomeRequest
import dev.metrofuse.api.HomeShelf
import dev.metrofuse.api.HttpRequest
import dev.metrofuse.api.MetadataContribution
import dev.metrofuse.api.MetadataRequest
import dev.metrofuse.api.MetadataSource
import dev.metrofuse.api.NativePlugin
import dev.metrofuse.api.PluginContext
import dev.metrofuse.api.PluginNetwork
import dev.metrofuse.api.PluginSettings
import dev.metrofuse.api.ProviderError
import dev.metrofuse.api.SearchProvider
import dev.metrofuse.api.SearchRequest
import dev.metrofuse.api.SearchResult
import dev.metrofuse.api.StreamTransport
import dev.metrofuse.api.TrackIdentity
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.selects.select
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import java.net.URLEncoder
import kotlin.random.Random

class JioSaavnPlugin :
    NativePlugin,
    HomePlugin {
    private var api: JioApi? = null
    override suspend fun getHome(request: HomeRequest) = checkNotNull(api).discover(request)

    override suspend fun start(context: PluginContext) {
        val api = JioApi(context.network, context.settings)
        this.api = api
        context.registerSearchProvider(JioSearch(api))
        context.registerCatalogProvider(JioBrowse(api))
        context.registerMetadataSource(JioMetadata(api))
        context.registerAudioSource(JioAudio(api))
    }

    override suspend fun stop() {
        api?.clear()
        api = null
    }
}

internal suspend fun <T> available(block: suspend () -> T): Result<T> =
    try {
        Result.success(block())
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        Result.failure(e)
    }

// Older API 1.1.0 SDK builds do not export the capability constant.
private const val AUDIO_TRACK_METADATA = "audio:track-metadata"
private const val SONG_CACHE_TTL_MS = 15 * 60_000L
private const val COMPACT_SEARCH_HEAD_START_MS = 120L
private const val COMPACT_SEARCH_LIMIT = 4
private const val FULL_SEARCH_LIMIT = 8

private class SongLookup<Key : Any>(private val limit: Int) {
    private data class Entry(val value: JsonObject, val expiresAt: Long)

    private val entries = LinkedHashMap<Key, Entry>(64, 0.75f, true)
    private val pending = mutableMapOf<Key, CompletableDeferred<JsonObject?>>()

    @Synchronized
    fun remember(key: Key, value: JsonObject) {
        entries[key] = Entry(value, System.currentTimeMillis() + SONG_CACHE_TTL_MS)
        if (entries.size > limit) entries.remove(entries.keys.first())
    }

    suspend fun get(key: Key, load: suspend () -> JsonObject?): JsonObject? {
        while (true) {
            val (request, owner) = synchronized(this) {
                entries[key]?.let {
                    if (it.expiresAt > System.currentTimeMillis()) return it.value
                    entries.remove(key)
                }
                val existing = pending[key]
                if (existing != null) existing to false
                else CompletableDeferred<JsonObject?>().also { pending[key] = it } to true
            }
            if (!owner) {
                try {
                    return request.await()
                } catch (_: CancellationException) {
                    // A cancelled caller must not cancel a different playback still waiting on the lookup.
                    currentCoroutineContext().ensureActive()
                    continue
                }
            }
            try {
                val value = load()
                synchronized(this) {
                    if (pending[key] === request) {
                        pending.remove(key)
                        if (value != null) remember(key, value)
                    }
                }
                request.complete(value)
                return value
            } catch (error: Throwable) {
                synchronized(this) {
                    if (pending[key] === request) pending.remove(key)
                }
                request.completeExceptionally(error)
                throw error
            }
        }
    }

    @Synchronized
    fun clear() {
        entries.clear()
        pending.clear()
    }
}

internal class JioApi(
    private val network: PluginNetwork,
    private val settings: PluginSettings,
) {
    private val routingIp = "103.57.226.${Random.nextInt(1, 255)}"
    private val songs = SongLookup<Pair<Boolean, String>>(512)
    private val matches = SongLookup<Pair<Boolean, JioTrackMatcher.TrackMeta>>(256)

    fun enabled(key: String): Boolean = (settings.values.value[key] as? JsonPrimitive)?.booleanOrNull == true

    suspend fun call(
        call: String,
        parameters: Map<String, String>,
        regionalCatalog: Boolean = enabled("regionalCatalog"),
        version: String? = "4",
        language: String? = null,
        timeoutMs: Long = 6500,
    ): JsonObject {
        val query = buildMap {
            putAll(mapOf("__call" to call, "_format" to "json", "_marker" to "0", "ctx" to "web6dot0"))
            version?.let { put("api_version", it) }
            putAll(parameters)
        }
        val url =
            "https://www.jiosaavn.com/api.php?" + query.entries.joinToString("&") { (key, value) -> "${encode(key)}=${encode(value)}" }
        val headers = buildMap {
            put("Accept", "application/json")
            put("Referer", "https://www.jiosaavn.com/")
            put("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36")
            if (regionalCatalog) {
                put("X-Forwarded-For", routingIp)
                put("X-Real-IP", routingIp)
            }
            language?.let { put("Cookie", "L=$it") }
        }
        val response = network.request(HttpRequest(url, headers = headers, timeoutMs = timeoutMs))
        check(response.status == 200) { "JioSaavn HTTP ${response.status}" }
        return when (val data = Json.parseToJsonElement(response.body)) {
            is JsonObject -> data
            is JsonArray -> JsonObject(mapOf("results" to data))
            else -> error("Invalid JioSaavn response")
        }
    }

    private fun remember(value: JsonObject, regionalCatalog: Boolean) {
        if (!JioMedia.hasMedia(value)) return
        val id = JioCatalog.songId(value) ?: return
        songs.remember(regionalCatalog to id, value)
    }

    fun rememberAll(
        elements: kotlinx.serialization.json.JsonElement?,
        regionalCatalog: Boolean,
    ) {
        elements.objects().forEach { remember(it, regionalCatalog) }
    }

    fun rememberHomeData(
        data: JsonObject,
        regionalCatalog: Boolean,
    ) {
        data.obj("modules").entries.forEach { (key, value) ->
            val module = value as? JsonObject ?: return@forEach
            val values = data[key] as? JsonArray ?: module.text("source")?.let(data::get)
            rememberAll(values, regionalCatalog)
        }
    }

    suspend fun discover(request: HomeRequest): List<HomeShelf> {
        val regionalCatalog = enabled("regionalCatalog")
        val language = JioHome.language(request.language)
        val launch = available {
            val data = call("webapi.getLaunchData", mapOf("hl" to request.language, "gl" to request.country), regionalCatalog, language = language)
            rememberHomeData(data, regionalCatalog)
            JioHome.shelves(data)
        }
        launch.getOrNull()?.takeIf { it.isNotEmpty() }?.let { return it }
        val trending = call("content.getTrending", mapOf("entity_type" to "song", "entity_language" to language.substringBefore(',')), regionalCatalog)
        rememberAll(trending["results"], regionalCatalog)
        val items = trending["results"].objects().mapNotNull { JioHome.item(it, "song") }.take(30)
        return listOfNotNull(JioHome.shelf("Trending songs", items)).ifEmpty { error("JioSaavn returned no Home shelves") }
    }

    suspend fun song(identity: TrackIdentity): JsonObject? =
        JioCatalog.id(identity)?.let { song(it) }

    suspend fun song(id: String): JsonObject? {
        val regionalCatalog = enabled("regionalCatalog")
        return songs.get(regionalCatalog to id) {
            call("song.getDetails", mapOf("pids" to id), regionalCatalog, timeoutMs = 10000)["songs"]
                .objects()
                .firstOrNull { JioCatalog.songId(it) == id }
        }
    }

    suspend fun matchSong(track: JsonObject): JsonObject? {
        val meta = JioTrackMatcher.parse(track) ?: return null
        val regionalCatalog = enabled("regionalCatalog")
        return matches.get(regionalCatalog to meta) {
            val queries = JioTrackMatcher.searchQueries(meta)
            val primary = queries.firstOrNull() ?: return@get null
            val result = if (JioTrackMatcher.canUseCompactSearch(meta)) {
                coroutineScope {
                    val compact = async(start = CoroutineStart.UNDISPATCHED) {
                        // Autocomplete can omit the audio locator. Song search can return it in the same response.
                        val match = available {
                            JioTrackMatcher.compactMatch(meta, search(primary, COMPACT_SEARCH_LIMIT, regionalCatalog))
                        }.getOrNull()
                        Result.success(match)
                    }
                    withTimeoutOrNull(COMPACT_SEARCH_HEAD_START_MS) { compact.await() }?.getOrNull()?.let {
                        return@coroutineScope it
                    }
                    if (compact.isCompleted) return@coroutineScope fullSearch(meta, queries, regionalCatalog)
                    val full = async { available { fullSearch(meta, queries, regionalCatalog) } }
                    firstMatch(compact, full)
                }
            } else {
                fullSearch(meta, queries, regionalCatalog)
            }
            if (result != null) remember(result, regionalCatalog)
            result
        }
    }

    private suspend fun search(query: String, limit: Int, regionalCatalog: Boolean): List<JsonObject> =
        call(
            "search.getResults",
            mapOf("q" to query, "n" to limit.toString(), "p" to "1"),
            regionalCatalog,
            timeoutMs = 4500,
        )["results"].objects()

    private suspend fun fullSearch(
        meta: JioTrackMatcher.TrackMeta,
        queries: List<String>,
        regionalCatalog: Boolean,
    ): JsonObject? {
        suspend fun find(query: String) =
            JioTrackMatcher.bestMatch(meta, search(query, FULL_SEARCH_LIMIT, regionalCatalog))

        val primary = queries.first()
        val alternate = queries.getOrNull(1) ?: return find(primary)
        return coroutineScope {
            val first = async(start = CoroutineStart.UNDISPATCHED) { available { find(primary) } }
            if (first.isCompleted) first.await().getOrNull()?.let { return@coroutineScope it }
            val second = async { available { find(alternate) } }
            firstMatch(first, second)
        }
    }

    private suspend fun firstMatch(
        first: Deferred<Result<JsonObject?>>,
        second: Deferred<Result<JsonObject?>>,
    ): JsonObject? {
        val (finished, other) = select<Pair<Result<JsonObject?>, Deferred<Result<JsonObject?>>>> {
            first.onAwait { it to second }
            second.onAwait { it to first }
        }
        finished.getOrNull()?.let {
            other.cancel()
            return it
        }
        other.await().getOrNull()?.let { return it }
        // Keep an upstream failure distinct from a completed search with no match.
        first.await().getOrThrow()
        return second.await().getOrThrow()
    }

    fun clear() {
        songs.clear()
        matches.clear()
    }

    private fun encode(value: String): String = URLEncoder.encode(value, Charsets.UTF_8.name())
}

internal class JioSearch(
    private val api: JioApi,
) : SearchProvider {
    override val id = "jiosaavn.search"

    override suspend fun search(request: SearchRequest): SearchResult =
        coroutineScope {
            val query = request.query.trim()
            if (query.isEmpty() || query.startsWith("isrc:", ignoreCase = true)) return@coroutineScope SearchResult(emptyList())
            val regionalCatalog = api.enabled("regionalCatalog")
            val limit = request.limit.coerceIn(1, 30)
            val parameters = mapOf("q" to query, "n" to limit.toString(), "p" to "1")
            val responses =
                listOf("search.getResults", "search.getAlbumResults", "search.getArtistResults", "search.getPlaylistResults")
                    .map { call ->
                        async { available { api.call(call, parameters, regionalCatalog = regionalCatalog) } }
                    }.map { it.await() }
            api.rememberAll(responses[0].getOrNull()?.get("results"), regionalCatalog)
            val types = listOf("song", "album", "artist", "playlist")
            val results = types.zip(responses).map { (type, response) ->
                response.getOrNull()?.get("results").objects().mapNotNull { JioHome.item(it, type) }
            }
            val fallback = if (results[0].isEmpty() || responses.all { it.isFailure }) {
                val quick = available { api.call("autocomplete.get", mapOf("query" to query), regionalCatalog = regionalCatalog, version = null) }
                quick.getOrNull()?.let { api.rememberAll(it.obj("songs")["data"], regionalCatalog) }
                if (responses.all { it.isFailure }) quick.getOrThrow() else quick.getOrNull()
            } else {
                null
            }
            val values = types.zip(results).map { (type, items) ->
                items.ifEmpty { fallback?.obj("${type}s")?.get("data").objects().mapNotNull { JioHome.item(it, type) } }.distinct().take(limit)
            }
            SearchResult(
                tracks = values[0].mapNotNull { it.track },
                albums = values[1].mapNotNull { it.album },
                artists = values[2].mapNotNull { it.artist },
                playlists = values[3].mapNotNull { it.playlist },
            )
        }
}

internal class JioBrowse(
    private val api: JioApi,
) : CatalogProvider {
    override val id = "jiosaavn.catalog"

    override suspend fun album(id: String): dev.metrofuse.api.CatalogAlbum? {
        val regionalCatalog = api.enabled("regionalCatalog")
        val data = api.call("content.getAlbumDetails", mapOf("albumid" to id), regionalCatalog = regionalCatalog)
        api.rememberAll(data["songs"] ?: data["list"], regionalCatalog)
        return JioCatalog.album(data, id)
    }

    override suspend fun artist(id: String): dev.metrofuse.api.CatalogArtist? {
        val regionalCatalog = api.enabled("regionalCatalog")
        val data =
            api.call(
                "artist.getArtistPageDetails",
                mapOf(
                    "artistId" to id,
                    "n_song" to "25",
                    "n_album" to "20",
                ),
                regionalCatalog = regionalCatalog,
            )
        val topSongs = data["topSongs"] as? JsonArray ?: data.obj("topSongs")["songs"]
        api.rememberAll(topSongs, regionalCatalog)
        return JioCatalog.artist(data, id)
    }

    override suspend fun playlist(id: String): dev.metrofuse.api.CatalogPlaylist? {
        val regionalCatalog = api.enabled("regionalCatalog")
        val data = api.call("playlist.getDetails", mapOf("listid" to id), regionalCatalog = regionalCatalog)
        api.rememberAll(data["songs"] ?: data["list"], regionalCatalog)
        return JioCatalog.playlist(data, id)
    }
}

internal class JioMetadata(
    private val api: JioApi,
) : MetadataSource {
    override val id = "jiosaavn.metadata"

    override suspend fun resolve(request: MetadataRequest): MetadataContribution? {
        val track = JioCatalog.song(api.song(request.identity)) ?: return null
        val identity = request.identity.copy(identifiers = request.identity.identifiers + ("jiosaavn" to track.extras.getValue("jiosaavn")))
        val fields =
            mapOf(
                "title" to JsonPrimitive(track.title),
                "artist" to JsonPrimitive(track.artist),
                "album" to JsonPrimitive(track.album),
                "duration" to JsonPrimitive(track.duration),
                "artwork" to JsonPrimitive(track.artwork),
            )
        return MetadataContribution(identity, fields, confidence = 1.0)
    }
}

internal class JioAudio(
    private val api: JioApi,
) : AudioSource {
    override val id = "jiosaavn.audio"
    override val capabilities = AudioCapabilities(setOf(StreamTransport.DIRECT), requirements = setOf(AUDIO_TRACK_METADATA))

    override suspend fun resolve(request: AudioQuery): AudioResult {
        val id = JioCatalog.id(request.identity)
        val trackMeta = request.configuration["track"] as? JsonObject
        if (id == null && trackMeta == null) return AudioResult(error = ProviderError("IDENTITY_REQUIRED"))
        JioMedia.unsupportedQuality(request.quality)?.let { return it }

        val previews = api.enabled("previewEnabled")
        if (id != null) return JioMedia.resolve(api.song(id), request.quality, previews)

        val matched = api.matchSong(requireNotNull(trackMeta)) ?: return AudioResult(error = ProviderError("NO_MATCH"))
        val audio = JioMedia.resolve(matched, request.quality, previews)
        if (audio.error?.code != "STREAM_UNAVAILABLE") return audio

        // Some search results contain a track ID but omit its media locator.
        val matchedId = JioCatalog.songId(matched) ?: return audio
        val details = api.song(matchedId) ?: return audio
        return JioMedia.resolve(details, request.quality, previews)
    }
}
