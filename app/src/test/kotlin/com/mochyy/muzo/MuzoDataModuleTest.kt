package com.mochyy.muzo

import com.mochyy.mochymusic.module.AccountState
import com.mochyy.mochymusic.module.HttpRequest
import com.mochyy.mochymusic.module.HttpResponse
import com.mochyy.mochymusic.module.ModuleHost
import com.mochyy.mochymusic.module.ModuleStorage
import com.mochyy.mochymusic.module.ResolveResult
import com.mochyy.mochymusic.module.TrackQuery
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class MuzoDataModuleTest {

    private class FakeStorage : ModuleStorage {
        private val data = HashMap<String, String>()
        override fun get(key: String): String? = data[key]
        override fun set(key: String, value: String?) {
            if (value == null) data.remove(key) else data[key] = value
        }
    }

    private class FakeHost(
        private val responder: (HttpRequest) -> HttpResponse,
    ) : ModuleHost {
        override val storage: ModuleStorage = FakeStorage()
        override val folder: File = File(System.getProperty("java.io.tmpdir"), "muzo-test")
        val requests = ArrayList<HttpRequest>()

        override fun http(request: HttpRequest): HttpResponse {
            requests += request
            return responder(request)
        }

        override fun log(message: String) {}
    }

    private val fullStreamJson = """
        {
          "id": "R-hYM3BqTbA",
          "name": "Self Aware",
          "artist": "Temper City",
          "available": { "m4a": true, "lossless": true },
          "losslessUrl": "https://calm-bread-1e03.muzom4andlossless.workers.dev/muzo/cnd/flac/lossless/R-hYM3BqTbA?exp=1&sig=a",
          "m4aUrl": "https://calm-bread-1e03.muzom4andlossless.workers.dev/muzo/cnd/m4a/stream/R-hYM3BqTbA?exp=1&sig=b"
        }
    """.trimIndent()

    private val aacOnlyStreamJson = """
        {
          "id": "R-hYM3BqTbA",
          "name": "Self Aware",
          "artist": "Temper City",
          "available": { "m4a": true, "lossless": false },
          "losslessUrl": null,
          "m4aUrl": "https://calm-bread-1e03.muzom4andlossless.workers.dev/muzo/cnd/m4a/stream/R-hYM3BqTbA?exp=1&sig=b"
        }
    """.trimIndent()

    @Test
    fun `missing api key returns unavailable with zero http calls`() = runTest {
        val host = FakeHost { error("Should not make HTTP calls") }
        val module = MuzoDataModule().apply {
            attach(host)
            onFields(emptyMap())
        }
        val res = module.resolve(TrackQuery("Eastside", listOf("benny blanco"), videoId = "74qn0eJSjpA"), emptyMap())
        assertTrue(res is ResolveResult.Unavailable)
        assertEquals(0, host.requests.size)
    }

    @Test
    fun `both qualities disabled returns unavailable with zero http calls`() = runTest {
        val host = FakeHost { error("Should not make HTTP calls") }
        val module = MuzoDataModule().apply {
            attach(host)
            onFields(mapOf(
                MuzoDataModule.FIELD_API_KEY to "muzo_live_test",
                MuzoDataModule.FIELD_ENABLE_LOSSLESS to "false",
                MuzoDataModule.FIELD_ENABLE_AAC to "false",
            ))
        }
        val res = module.resolve(TrackQuery("Eastside", listOf("benny blanco"), videoId = "74qn0eJSjpA"), emptyMap())
        assertTrue(res is ResolveResult.Unavailable)
        assertEquals(0, host.requests.size)
    }

    @Test
    fun `direct videoId skips search and caches stream across quality switches`() = runTest {
        var streamApiCalls = 0
        val host = FakeHost { req ->
            when {
                req.url.contains("/api/v1/stream?id=R-hYM3BqTbA") -> {
                    streamApiCalls++
                    HttpResponse(200, fullStreamJson.toByteArray())
                }
                req.url.contains("/muzo/cnd/") -> HttpResponse(206, ByteArray(1))
                else -> HttpResponse(404, ByteArray(0))
            }
        }
        val module = MuzoDataModule().apply {
            attach(host)
            onFields(mapOf(
                MuzoDataModule.FIELD_API_KEY to "muzo_live_test",
                MuzoDataModule.FIELD_QUALITY_ORDER to MuzoDataModule.ORDER_LOSSLESS_FIRST,
            ))
        }

        val track = TrackQuery("Self Aware", listOf("Temper City"), videoId = "R-hYM3BqTbA")
        val first = module.resolve(track, emptyMap()) as ResolveResult.Found
        assertEquals("FLAC", first.stream.codec)
        assertEquals("Bearer muzo_live_test", first.stream.headers["Authorization"])
        assertEquals(1, streamApiCalls)

        // Switch quality to AAC first -> served from cache with 0 extra credits!
        module.onFields(mapOf(
            MuzoDataModule.FIELD_API_KEY to "muzo_live_test",
            MuzoDataModule.FIELD_QUALITY_ORDER to MuzoDataModule.ORDER_AAC_FIRST,
        ))
        val second = module.resolve(track, emptyMap()) as ResolveResult.Found
        assertEquals("AAC", second.stream.codec)
        assertEquals(1, streamApiCalls)
    }

    @Test
    fun `fallback setting controls whether unavailable lossless falls back to aac`() = runTest {
        val host = FakeHost { req ->
            if (req.url.contains("/muzo/cnd/")) HttpResponse(206, ByteArray(1))
            else HttpResponse(200, aacOnlyStreamJson.toByteArray())
        }
        val module = MuzoDataModule().apply {
            attach(host)
            onFields(mapOf(
                MuzoDataModule.FIELD_API_KEY to "muzo_live_test",
                MuzoDataModule.FIELD_QUALITY_ORDER to MuzoDataModule.ORDER_LOSSLESS_FIRST,
                MuzoDataModule.FIELD_ENABLE_LOSSLESS to "true",
                MuzoDataModule.FIELD_ENABLE_AAC to "true",
                MuzoDataModule.FIELD_ENABLE_FALLBACK to "true",
            ))
        }

        val track = TrackQuery("Self Aware", listOf("Temper City"), videoId = "R-hYM3BqTbA")
        val withFallback = module.resolve(track, emptyMap())
        assertTrue(withFallback is ResolveResult.Found)
        assertEquals("AAC", (withFallback as ResolveResult.Found).stream.codec)

        // Disable fallback -> should NOT play AAC
        module.onFields(mapOf(
            MuzoDataModule.FIELD_API_KEY to "muzo_live_test",
            MuzoDataModule.FIELD_QUALITY_ORDER to MuzoDataModule.ORDER_LOSSLESS_FIRST,
            MuzoDataModule.FIELD_ENABLE_LOSSLESS to "true",
            MuzoDataModule.FIELD_ENABLE_AAC to "true",
            MuzoDataModule.FIELD_ENABLE_FALLBACK to "false",
        ))
        val withoutFallback = module.resolve(track, emptyMap())
        assertTrue(withoutFallback is ResolveResult.NotFound)
    }

    @Test
    fun `search path uses TrackMatcher to pick studio track over lofi`() = runTest {
        val searchJson = """
            {
              "items": [
                {
                  "type": "song",
                  "videoId": "6-Z1H2MIRyA",
                  "title": "Eastside (LOFI)",
                  "artists": [{"name": "Swattrex"}],
                  "durationSeconds": 172
                },
                {
                  "type": "song",
                  "videoId": "74qn0eJSjpA",
                  "title": "Eastside",
                  "artists": [{"name": "benny blanco"}, {"name": "Halsey"}, {"name": "Khalid"}],
                  "album": {"name": "Eastside"},
                  "durationSeconds": 174
                }
              ]
            }
        """.trimIndent()

        val host = FakeHost { req ->
            when {
                req.url.contains("/api/v1/ytm/search") -> HttpResponse(200, searchJson.toByteArray())
                req.url.contains("/api/v1/stream?id=74qn0eJSjpA") -> HttpResponse(200, fullStreamJson.toByteArray())
                req.url.contains("/muzo/cnd/") -> HttpResponse(206, ByteArray(1))
                else -> HttpResponse(404, ByteArray(0))
            }
        }
        val module = MuzoDataModule().apply {
            attach(host)
            onFields(mapOf(MuzoDataModule.FIELD_API_KEY to "muzo_live_test"))
        }

        val res = module.resolve(
            TrackQuery("Eastside", listOf("benny blanco", "Halsey", "Khalid"), durationMs = 173_000L),
            emptyMap(),
        )
        assertTrue(res is ResolveResult.Found)
        assertEquals("74qn0eJSjpA", (res as ResolveResult.Found).stream.matched.id)
    }

    @Test
    fun `verifyAccount reports tier and remaining credits`() = runTest {
        val usageJson = """{"status":"ok","dailyLimit":200,"remainingToday":198,"validityLabel":"Standard Free Tier"}"""
        val host = FakeHost { HttpResponse(200, usageJson.toByteArray()) }
        val module = MuzoDataModule().apply {
            attach(host)
            onFields(mapOf(MuzoDataModule.FIELD_API_KEY to "muzo_live_test"))
        }

        val state = module.verifyAccount()
        assertEquals(AccountState.SignedIn("Standard Free Tier · 198/200 credits left"), state)
    }
}
