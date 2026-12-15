package dev.metrofuse.jiosaavn

import dev.metrofuse.api.AudioQuery
import dev.metrofuse.api.HomeLayout
import dev.metrofuse.api.HomeRequest
import dev.metrofuse.api.HttpRequest
import dev.metrofuse.api.HttpResponse
import dev.metrofuse.api.MetadataDocument
import dev.metrofuse.api.MetadataRequest
import dev.metrofuse.api.PluginNetwork
import dev.metrofuse.api.PluginSettings
import dev.metrofuse.api.QualityPreference
import dev.metrofuse.api.QualityPreset
import dev.metrofuse.api.SearchRequest
import dev.metrofuse.api.TrackIdentity
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.spec.SecretKeySpec
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class JioSaavnTest {
    @Test
    fun homePreservesServiceTitlesOrderingAndCatalogTypes() {
        val data =
            Json.parseToJsonElement(
                """
            {"modules":{"songs":{"source":"songs","title":"Tracks &amp; more","position":2},
              "mixed":{"title":"Albums","position":1}},
              "songs":[{"id":"song_1","type":"song","title":"Song"}],
              "mixed":[{"id":"album_1","type":"album","title":"Album"},{"id":"radio_1","type":"radio","title":"Unsupported"}]}
        """,
            ) as JsonObject
        val shelves = JioHome.shelves(data)
        assertEquals(listOf("Albums", "Tracks & more"), shelves.map { it.title })
        assertEquals(listOf(HomeLayout.CARDS, HomeLayout.ROWS_GRID), shelves.map { it.layout })
        assertEquals(listOf(1, 1), shelves.map { it.items.size })
        assertEquals(
            "album_1",
            shelves
                .first()
                .items
                .single()
                .album
                ?.id,
        )
        assertEquals(
            "jiosaavn:track:song_1",
            shelves
                .last()
                .items
                .single()
                .track
                ?.id,
        )
    }

    private val identity = TrackIdentity("jiosaavn:track:western_1")
    private val locator = "https://aac.saavncdn.com/123/fixture_96.mp4"

    private fun encrypt(url: String): String {
        val cipher = Cipher.getInstance("DES/ECB/PKCS5Padding")
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec("38346591".toByteArray(), "DES"))
        return Base64.getEncoder().encodeToString(cipher.doFinal(url.toByteArray()))
    }

    private fun song(
        url: String = locator,
        has320: Boolean = true,
    ) = Json.parseToJsonElement(
        """{"id":"western_1","type":"song","title":"No Idea","image":"https://fixture.invalid/150x150.jpg",
          "more_info":{"album":"HEAVEN OR HELL","album_id":"album_1","duration":"153",
            "artistMap":{"primary_artists":[{"name":"Don Toliver"}]},"encrypted_media_url":"${encrypt(url)}",
            "320kbps":$has320,"vlink":"https://jiotunepreview.jio.com/fixture.mp3"}}""",
    ) as JsonObject

    private class Settings : PluginSettings {
        override val values =
            MutableStateFlow<Map<String, JsonElement>>(
                mapOf(
                    "regionalCatalog" to JsonPrimitive(true),
                    "previewEnabled" to JsonPrimitive(true),
                ),
            )

        override suspend fun set(
            key: String,
            value: JsonElement,
        ) {
            values.value = values.value + (key to value)
        }
    }

    @Test
    fun regionalRoutingCoversSearchMetadataBrowseAudioAndDoesNotCrossCacheRegions() =
        runTest {
            val requests = mutableListOf<HttpRequest>()
            val settings = Settings()
            val fixture = song()
            val network =
                object : PluginNetwork {
                    override suspend fun request(request: HttpRequest): HttpResponse {
                        requests += request
                        val body =
                            when {
                                "song.getDetails" in request.url -> {
                                    if ("X-Real-IP" in
                                        request.headers
                                    ) {
                                        """{"songs":[$fixture]}"""
                                    } else {
                                        """{"songs":[]}"""
                                    }
                                }

                                "content.getAlbumDetails" in request.url -> {
                                    """{"id":"album_1","title":"HEAVEN OR HELL","songs":[$fixture]}"""
                                }

                                "artist.getArtistPageDetails" in request.url -> {
                                    """{"artistId":"artist_1","name":"Don Toliver","topSongs":[$fixture]}"""
                                }

                                "playlist.getDetails" in request.url -> {
                                    """{"listid":"playlist_1","listname":"Playlist","list":[$fixture]}"""
                                }

                                "search.getResults" in request.url -> {
                                    """{"results":[$fixture]}"""
                                }

                                else -> {
                                    """{"results":[]}"""
                                }
                            }
                        return HttpResponse(200, emptyMap(), body)
                    }
                }
            val api = JioApi(network, settings)
            val search = JioSearch(api).search(SearchRequest("Don Toliver & No Idea", 5))
            assertEquals("Don Toliver", search.tracks.single().artist)
            assertTrue(requests.all { "q=Don+Toliver+%26+No+Idea" in it.url })
            val metadata = JioMetadata(api).resolve(MetadataRequest(identity, MetadataDocument(identity)))
            assertEquals(JsonPrimitive("No Idea"), assertNotNull(metadata).fields["title"])
            val audio = JioAudio(api).resolve(AudioQuery(identity, "desktop"))
            val audioStream = assertNotNull(audio.stream)
            assertEquals(locator.replace("_96", "_320"), audioStream.locator)
            assertTrue(audioStream.headers.isEmpty())
            // Search populated the song cache so metadata + audio resolve with zero song.getDetails calls.
            assertEquals(0, requests.count { "song.getDetails" in it.url })
            val browse = JioBrowse(api)
            assertEquals("No Idea", assertNotNull(browse.album("album_1")).tracks.single().title)
            assertEquals("Don Toliver", assertNotNull(browse.artist("artist_1")).name)
            assertEquals("No Idea", assertNotNull(browse.playlist("playlist_1")).tracks.single().title)
            val ips = requests.map { it.headers["X-Real-IP"] }.toSet()
            assertEquals(1, ips.size)
            assertTrue(Regex("103\\.57\\.226\\.\\d+").matches(assertNotNull(ips.single())))
            assertTrue(requests.all { it.headers["X-Forwarded-For"] == ips.single() })
            settings.set("regionalCatalog", JsonPrimitive(false))
            assertNull(api.song(identity), "Turning routing off must not reuse a routed cached song")
            assertTrue("X-Real-IP" !in requests.last().headers)
            assertTrue("X-Forwarded-For" !in requests.last().headers)
            assertEquals(1, requests.count { "song.getDetails" in it.url })
            settings.set("regionalCatalog", JsonPrimitive(true))
            assertNotNull(api.song(identity))
            assertEquals(1, requests.count { "song.getDetails" in it.url })
            api.clear()
            assertNotNull(api.song(identity))
            assertEquals(2, requests.count { "song.getDetails" in it.url })
        }

    @Test
    fun directAudioResolveUsesTrackMetadataWithSingleSongSearchAndCachesResult() =
        runTest {
            val requests = mutableListOf<String>()
            val fixture = song()
            val remix =
                Json.parseToJsonElement(
                    """{"id":"remix_1","type":"song","title":"No Idea (Remix)","image":"https://fixture.invalid/150x150.jpg",
                      "more_info":{"album":"HEAVEN OR HELL","duration":"153",
                        "artistMap":{"primary_artists":[{"name":"Don Toliver"}]},"encrypted_media_url":"${encrypt(locator)}",
                        "320kbps":true}}""",
                ) as JsonObject
            val network =
                object : PluginNetwork {
                    override suspend fun request(request: HttpRequest): HttpResponse {
                        requests += request.url
                        return if ("search.getResults" in request.url) {
                            HttpResponse(200, emptyMap(), """{"results":[$remix,$fixture]}""")
                        } else {
                            HttpResponse(500, emptyMap(), "unexpected call")
                        }
                    }
                }
            val api = JioApi(network, Settings())
            val trackConfig =
                Json.parseToJsonElement(
                    """{"track":{"title":"No Idea (Official Audio)","artist":"Don Toliver","album":"HEAVEN OR HELL","durationMillis":153000}}""",
                ) as JsonObject
            val query = AudioQuery(TrackIdentity("youtube:abc123"), "desktop", configuration = trackConfig)
            val resolved = JioAudio(api).resolve(query)
            val stream = assertNotNull(resolved.stream)
            assertEquals(locator.replace("_96", "_320"), stream.locator)
            assertEquals("jiosaavn:track:western_1", stream.attributes["resolvedMediaId"])
            assertEquals(1, requests.size)
            assertTrue("search.getResults" in requests.single())
            assertFalse(requests.any { "song.getDetails" in it })

            // Second call with identical metadata hits matchCache with 0 extra HTTP calls.
            val cached = JioAudio(api).resolve(query)
            assertEquals(stream.locator, cached.stream?.locator)
            assertEquals(1, requests.size)

            // Mismatched duration or artist safely returns NO_MATCH without picking remix.
            val wrongConfig =
                Json.parseToJsonElement(
                    """{"track":{"title":"No Idea","artist":"Completely Different","durationMillis":153000}}""",
                ) as JsonObject
            val missed = JioAudio(api).resolve(AudioQuery(TrackIdentity("youtube:wrong"), "desktop", configuration = wrongConfig))
            assertEquals("NO_MATCH", missed.error?.code)
        }

    private fun compactAudioQuery() = AudioQuery(
        TrackIdentity("youtube:foreign"),
        "desktop",
        configuration = JsonObject(mapOf("track" to JsonObject(mapOf(
            "title" to JsonPrimitive("No Idea"),
            "artist" to JsonPrimitive("Don Toliver"),
            "album" to JsonPrimitive("HEAVEN OR HELL"),
            "durationMillis" to JsonPrimitive(153000),
        )))),
    )

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun compactColdSearchReturnsFullAudioInOneRequest() = runTest {
        val fixture = song()
        val malformed = JsonObject(song("https://unknown.invalid/fixture_96.mp4") + ("id" to JsonPrimitive("wrong_1")))
        val requests = mutableListOf<String>()
        val network = object : PluginNetwork {
            override suspend fun request(request: HttpRequest): HttpResponse {
                requests += request.url
                delay(45)
                return HttpResponse(200, emptyMap(), """{"results":[$malformed,$fixture]}""")
            }
        }
        val result = JioAudio(JioApi(network, Settings())).resolve(compactAudioQuery())
        assertEquals(locator.replace("_96", "_320"), result.stream?.locator)
        assertEquals("jiosaavn:track:western_1", result.stream?.attributes?.get("resolvedMediaId"))
        assertEquals(45L, testScheduler.currentTime)
        assertTrue("__call=search.getResults" in requests.single() && "&n=4&" in requests.single())
    }

    @Test
    fun compactSearchUsesWideSearchForDifferentRecordingMetadata() = runTest {
        val fixture = song()
        val metadata = fixture.obj("more_info")
        val mistakes = listOf(
            JsonObject(fixture + ("title" to JsonPrimitive("No Idea (Live)"))),
            JsonObject(fixture + ("more_info" to JsonObject(metadata + ("album" to JsonPrimitive("Other album"))))),
            JsonObject(fixture + ("more_info" to JsonObject(metadata + ("duration" to JsonPrimitive("159"))))),
            JsonObject(fixture + ("primary_artists" to JsonPrimitive("Someone Else"))),
        )
        for (mistake in mistakes) {
            val requests = mutableListOf<String>()
            val network = object : PluginNetwork {
                override suspend fun request(request: HttpRequest): HttpResponse {
                    requests += request.url
                    val candidate = if ("&n=4&" in request.url) mistake else fixture
                    return HttpResponse(200, emptyMap(), """{"results":[$candidate]}""")
                }
            }
            assertNotNull(JioAudio(JioApi(network, Settings())).resolve(compactAudioQuery()).stream)
            assertEquals(2, requests.size)
            assertTrue("&n=4&" in requests[0] && "&n=8&" in requests[1])
        }
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun stalledCompactSearchDoesNotBlockTheWiderResults() = runTest {
        val fixture = song()
        var compactFinished = false
        val network = object : PluginNetwork {
            override suspend fun request(request: HttpRequest): HttpResponse {
                if ("&n=4&" in request.url) {
                    try {
                        delay(1500)
                        return HttpResponse(200, emptyMap(), """{"results":[]}""")
                    } finally {
                        compactFinished = true
                    }
                }
                delay(80)
                return HttpResponse(200, emptyMap(), """{"results":[$fixture]}""")
            }
        }
        assertNotNull(JioAudio(JioApi(network, Settings())).resolve(compactAudioQuery()).stream)
        assertEquals(200L, testScheduler.currentTime)
        assertTrue(compactFinished)
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun coldNativeAudioUsesOneRequestForEveryBitrate() = runTest {
        val fixture = song()
        for (bitrate in listOf(320000, 160000, 96000, 48000, 12000)) {
            val requests = mutableListOf<HttpRequest>()
            val network = object : PluginNetwork {
                override suspend fun request(request: HttpRequest): HttpResponse {
                    requests += request
                    delay(80)
                    return HttpResponse(200, emptyMap(), """{"songs":[$fixture]}""")
                }
            }
            val audio = JioAudio(JioApi(network, Settings()))
            assertEquals("LOSSLESS_UNAVAILABLE", audio.resolve(AudioQuery(identity, "android", QualityPreference(lossless = true))).error?.code)
            assertEquals("QUALITY_UNAVAILABLE", audio.resolve(AudioQuery(identity, "android", QualityPreference(maxBitrate = 1000))).error?.code)
            assertTrue(requests.isEmpty())

            val start = testScheduler.currentTime
            val matchedIdentity = TrackIdentity("youtube:foreign", mapOf("jiosaavn" to "western_1"))
            val result = audio.resolve(AudioQuery(matchedIdentity, "android", QualityPreference(maxBitrate = bitrate)))
            assertEquals(bitrate, result.stream?.bitrate)
            assertEquals(locator.replace("_96", "_${bitrate / 1000}"), result.stream?.locator)
            assertTrue("song.getDetails" in requests.single().url)
            assertEquals(80L, testScheduler.currentTime - start)
        }
    }

    @Test
    @OptIn(ExperimentalCoroutinesApi::class)
    fun coldForeignAudioUsesFastMatchingSearchAndCancelsSlowSearch() = runTest {
        val fixture = song()
        val requests = mutableListOf<String>()
        var slowSearchFinished = false
        val network = object : PluginNetwork {
            override suspend fun request(request: HttpRequest): HttpResponse {
                requests += request.url
                if ("Official" !in request.url) {
                    try {
                        delay(1200)
                        return HttpResponse(200, emptyMap(), """{"results":[]}""")
                    } finally {
                        slowSearchFinished = true
                    }
                }
                delay(80)
                return HttpResponse(200, emptyMap(), """{"results":[$fixture]}""")
            }
        }
        val track = JsonObject(mapOf("title" to JsonPrimitive("No Idea (Official Audio)"), "artist" to JsonPrimitive("Don Toliver")))
        val query = AudioQuery(TrackIdentity("youtube:foreign"), "desktop", configuration = JsonObject(mapOf("track" to track)))
        val stream = assertNotNull(JioAudio(JioApi(network, Settings())).resolve(query).stream)
        assertEquals(locator.replace("_96", "_320"), stream.locator)
        assertEquals(80L, testScheduler.currentTime)
        assertTrue(slowSearchFinished)
        assertEquals(2, requests.size)
        assertTrue(requests.all { "search.getResults" in it })
    }

    @Test
    fun simultaneousColdMetadataAndPlaybackShareOneSongLookup() = runTest {
        var requests = 0
        val fixture = song()
        val network = object : PluginNetwork {
            override suspend fun request(request: HttpRequest): HttpResponse {
                assertTrue("song.getDetails" in request.url)
                requests++
                delay(80)
                return HttpResponse(200, emptyMap(), """{"songs":[$fixture]}""")
            }
        }
        val api = JioApi(network, Settings())
        val metadata = async { JioMetadata(api).resolve(MetadataRequest(identity, MetadataDocument(identity))) }
        val playback = async { JioAudio(api).resolve(AudioQuery(identity, "desktop")) }
        assertEquals(locator.replace("_96", "_320"), playback.await().stream?.locator)
        assertEquals(JsonPrimitive("No Idea"), metadata.await()?.fields?.get("title"))
        assertEquals(1, requests)
    }

    @Test
    fun coldMatchWithAnIdButNoMediaFetchesSongDetailsOnce() = runTest {
        val fixture = song()
        val searchHit = JsonObject(fixture + ("more_info" to JsonObject(mapOf("music" to JsonPrimitive("Don Toliver")))))
        val requests = mutableListOf<String>()
        val network = object : PluginNetwork {
            override suspend fun request(request: HttpRequest): HttpResponse {
                requests += request.url
                return if ("search.getResults" in request.url) {
                    HttpResponse(200, emptyMap(), """{"results":[$searchHit]}""")
                } else {
                    assertTrue("song.getDetails" in request.url)
                    HttpResponse(200, emptyMap(), """{"songs":[$fixture]}""")
                }
            }
        }
        val track = JsonObject(mapOf("title" to JsonPrimitive("No Idea"), "artist" to JsonPrimitive("Don Toliver")))
        val query = AudioQuery(TrackIdentity("youtube:foreign"), "desktop", configuration = JsonObject(mapOf("track" to track)))
        val audio = JioAudio(JioApi(network, Settings()))
        assertEquals(locator.replace("_96", "_320"), audio.resolve(query).stream?.locator)
        assertEquals(locator.replace("_96", "_320"), audio.resolve(query).stream?.locator)
        assertEquals(2, requests.size)
    }

    @Test
    fun searchShortCircuitsIsrcQueriesAndSkipsAutocompleteWhenSongsSucceed() =
        runTest {
            val requests = mutableListOf<String>()
            val fixture = song()
            val network =
                object : PluginNetwork {
                    override suspend fun request(request: HttpRequest): HttpResponse {
                        requests += request.url
                        return if ("search.getResults" in request.url) {
                            HttpResponse(200, emptyMap(), """{"results":[$fixture]}""")
                        } else {
                            HttpResponse(503, emptyMap(), "")
                        }
                    }
                }
            val search = JioSearch(JioApi(network, Settings()))
            assertTrue(search.search(SearchRequest("isrc:USAT21903756")).tracks.isEmpty())
            assertEquals(0, requests.size)

            val result = search.search(SearchRequest("No Idea Don Toliver"))
            assertEquals("No Idea", result.tracks.single().title)
            assertFalse(requests.any { "autocomplete.get" in it })
        }

    @Test
    fun browseAndHomePrepopulateSongCacheForInstantAudioResolve() =
        runTest {
            val requests = mutableListOf<String>()
            val fixture = song()
            val network =
                object : PluginNetwork {
                    override suspend fun request(request: HttpRequest): HttpResponse {
                        requests += request.url
                        val body =
                            when {
                                "webapi.getLaunchData" in request.url ->
                                    """{"modules":{"trending":{"source":"trending","title":"Trending","position":1}},"trending":[$fixture]}"""
                                "playlist.getDetails" in request.url ->
                                    """{"listid":"pl_1","listname":"Mix","list":[$fixture]}"""
                                else ->
                                    """{"songs":[]}"""
                            }
                        return HttpResponse(200, emptyMap(), body)
                    }
                }
            val api = JioApi(network, Settings())
            assertEquals(1, api.discover(HomeRequest("en-US", "US")).size)
            assertNotNull(JioAudio(api).resolve(AudioQuery(identity, "desktop")).stream)
            assertEquals(0, requests.count { "song.getDetails" in it })

            api.clear()
            assertNotNull(JioBrowse(api).playlist("pl_1"))
            assertNotNull(JioAudio(api).resolve(AudioQuery(identity, "desktop")).stream)
            assertEquals(0, requests.count { "song.getDetails" in it })
        }

    @Test
    fun mediaDecoderHonorsQualityPreviewsAndValidatesCdnHosts() {
        val full = JioMedia.resolve(song(), QualityPreference(), previews = false)
        val stream = assertNotNull(full.stream)
        assertEquals(320000, stream.bitrate)
        assertEquals(153L, stream.durationSeconds)
        assertEquals("audio/mp4", stream.mimeType)
        assertNull(stream.sampleRate)
        assertNull(stream.expiresAtMillis)
        assertEquals(96000, JioMedia.full(song(), QualityPreference(preset = QualityPreset.LOW)).stream?.bitrate)
        assertEquals(48000, JioMedia.full(song(), QualityPreference(maxBitrate = 48000)).stream?.bitrate)
        assertEquals(160000, JioMedia.full(song(has320 = false), QualityPreference()).stream?.bitrate)
        assertEquals("QUALITY_UNAVAILABLE", JioMedia.resolve(song(), QualityPreference(maxBitrate = 1000), true).error?.code)
        assertEquals("LOSSLESS_UNAVAILABLE", JioMedia.resolve(song(), QualityPreference(lossless = true), true).error?.code)
        for (url in listOf(
            "https://saavncdn.com.evil.invalid/fixture_96.mp4",
            "https://saavncdn.com@evil.invalid/fixture_96.mp4",
            "https://aac.saavncdn.com/fixture_96.mp4\n",
        )) {
            assertNull(JioMedia.decrypt(encrypt(url)))
        }
        assertNull(JioMedia.decrypt("not-base64"))
        val noFull = song("https://fixture.invalid/fixture_96.mp4")
        assertEquals(
            "public JioTune preview excerpt",
            JioMedia
                .resolve(noFull, QualityPreference(), true)
                .stream
                ?.attributes
                ?.get("content"),
        )
        assertEquals("STREAM_DECODE_FAILED", JioMedia.resolve(noFull, QualityPreference(), false).error?.code)
        assertEquals("No Idea", JioCatalog.song(song())?.title)
        assertNull(JioCatalog.id(TrackIdentity("other:track")))
        assertNull(JioCatalog.id(TrackIdentity("jiosaavn:track:../escape")))
    }

    @Test
    fun unavailableSecondarySearchDoesNotHideWorkingSongs() =
        runTest {
            val fixture = song()
            val network =
                object : PluginNetwork {
                    override suspend fun request(request: HttpRequest): HttpResponse =
                        if ("search.getResults" in
                            request.url
                        ) {
                            HttpResponse(200, emptyMap(), """{"results":[$fixture]}""")
                        } else {
                            HttpResponse(503, emptyMap(), "")
                        }
                }
            assertEquals(
                "No Idea",
                JioSearch(JioApi(network, Settings()))
                    .search(SearchRequest("Don Toliver"))
                    .tracks
                    .single()
                    .title,
            )
        }

    @Test
    fun discoveryAndSearchFallBackToSupportedServiceResponseShapes() =
        runTest {
            val network = object : PluginNetwork {
                override suspend fun request(request: HttpRequest): HttpResponse = when {
                    "webapi.getLaunchData" in request.url -> {
                        assertEquals("L=english", request.headers["Cookie"])
                        HttpResponse(200, emptyMap(), "{}")
                    }
                    "content.getTrending" in request.url -> HttpResponse(200, emptyMap(), """[${song()}]""")
                    "autocomplete.get" in request.url -> {
                        assertFalse("api_version" in request.url)
                        HttpResponse(200, emptyMap(), """{"songs":{"data":[${song()}]}}""")
                    }
                    else -> HttpResponse(503, emptyMap(), "")
                }
            }
            val api = JioApi(network, Settings())
            assertEquals("Trending songs", api.discover(HomeRequest("en-GB", "GB")).single().title)
            assertEquals("No Idea", JioSearch(api).search(SearchRequest("test")).tracks.single().title)
        }
}
