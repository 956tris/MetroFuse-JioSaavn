// Metrolist Project (C) 2026, GPL-3.0. See SOURCE.
package dev.metrofuse.jiosaavn

import dev.metrofuse.api.AUDIO_TRACK_METADATA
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
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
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

internal class JioApi(
    private val network: PluginNetwork,
    private val settings: PluginSettings,
) {
    private val routingIp = "103.57.226.${Random.nextInt(1, 255)}"
    private val cache = LinkedHashMap<String, Pair<Long, JsonObject>>(64, 0.75f, true)
    private val matchCache = LinkedHashMap<String, Pair<Long, JsonObject>>(64, 0.75f, true)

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

    fun hasMedia(value: JsonObject): Boolean =
        !(value.text("encrypted_media_url") ?: value.obj("more_info").text("encrypted_media_url")).isNullOrBlank()

    fun remember(
        value: JsonObject,
        regionalCatalog: Boolean,
    ) {
        val track = JioCatalog.song(value) ?: return
        if (!hasMedia(value)) return
        val id = track.extras["jiosaavn"] ?: return
        val key = "$regionalCatalog:$id"
        synchronized(cache) {
            cache[key] = (System.currentTimeMillis() + SONG_CACHE_TTL_MS) to value
            while (cache.size > MAX_SONG_CACHE_ENTRIES) cache.remove(cache.keys.first())
        }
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

    suspend fun song(identity: TrackIdentity): JsonObject? {
        val id = JioCatalog.id(identity) ?: return null
        val regionalCatalog = enabled("regionalCatalog")
        val key = "$regionalCatalog:$id"
        synchronized(cache) { cache[key]?.takeIf { it.first > System.currentTimeMillis() }?.let { return it.second } }
        val song =
            call("song.getDetails", mapOf("pids" to id), regionalCatalog, timeoutMs = 10000)["songs"]
                .objects()
                .firstOrNull { it.text("id") == id && JioCatalog.song(it) != null } ?: return null
        synchronized(cache) {
            cache[key] = (System.currentTimeMillis() + SONG_CACHE_TTL_MS) to song
            while (cache.size > MAX_SONG_CACHE_ENTRIES) cache.remove(cache.keys.first())
        }
        return song
    }

    suspend fun searchSongs(
        query: String,
        limit: Int = 8,
        regionalCatalog: Boolean = enabled("regionalCatalog"),
        timeoutMs: Long = 4500,
    ): List<JsonObject> {
        val data =
            call(
                "search.getResults",
                mapOf("q" to query, "n" to limit.toString(), "p" to "1"),
                regionalCatalog = regionalCatalog,
                timeoutMs = timeoutMs,
            )
        val songs = data["results"].objects()
        rememberAll(data["results"], regionalCatalog)
        return songs
    }

    suspend fun matchSong(track: JsonObject): JsonObject? {
        val meta = JioTrackMatcher.parse(track) ?: return null
        val regionalCatalog = enabled("regionalCatalog")
        val cacheKey = "$regionalCatalog:${meta.cacheKeySuffix}"
        val now = System.currentTimeMillis()
        synchronized(matchCache) {
            matchCache[cacheKey]?.takeIf { it.first > now }?.let { return it.second }
        }
        for (query in JioTrackMatcher.searchQueries(meta)) {
            val candidates = searchSongs(query, limit = 8, regionalCatalog = regionalCatalog)
            val matched = JioTrackMatcher.bestMatch(meta, candidates)
            if (matched != null) {
                remember(matched, regionalCatalog)
                synchronized(matchCache) {
                    matchCache[cacheKey] = (System.currentTimeMillis() + SONG_CACHE_TTL_MS) to matched
                    while (matchCache.size > MAX_MATCH_CACHE_ENTRIES) matchCache.remove(matchCache.keys.first())
                }
                return matched
            }
        }
        return null
    }

    fun clear() {
        synchronized(cache) { cache.clear() }
        synchronized(matchCache) { matchCache.clear() }
    }

    private fun encode(value: String): String = URLEncoder.encode(value, Charsets.UTF_8.name())

    private companion object {
        const val SONG_CACHE_TTL_MS = 15 * 60_000L
        const val MAX_SONG_CACHE_ENTRIES = 512
        const val MAX_MATCH_CACHE_ENTRIES = 256
    }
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
        val previews = api.enabled("previewEnabled")
        if (JioCatalog.id(request.identity) != null) {
            return JioMedia.resolve(api.song(request.identity), request.quality, previews)
        }
        val trackMeta = request.configuration["track"] as? JsonObject ?: return AudioResult(error = ProviderError("IDENTITY_REQUIRED"))
        val matched = api.matchSong(trackMeta) ?: return AudioResult(error = ProviderError("NO_MATCH"))
        return JioMedia.resolve(matched, request.quality, previews)
    }
}
