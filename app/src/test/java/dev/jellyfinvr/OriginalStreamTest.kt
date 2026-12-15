package dev.jellyfinvr

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class OriginalStreamTest {
    private val id = "0123456789abcdef0123456789abcdef"
    private val token = "temporary-session"
    private val client = OkHttpClient.Builder().followRedirects(false).build()

    @Test fun seekPreservesRangeAndKeepsTokenUpstream() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(206)
                .setHeader("Content-Range", "bytes 3-5/6").setBody("def"))
            OriginalStream(server.url("/jellyfin/").toString(), id, token).use { stream ->
                assertFalse(stream.url.contains(token))
                val get = Request.Builder().url(stream.url).header("Range", "bytes=3-5").build()
                client.newCall(get).execute().use {
                    assertEquals(206, it.code)
                    assertEquals("bytes 3-5/6", it.header("Content-Range"))
                    assertEquals("def", it.body!!.string())
                }
                val sent = server.takeRequest()
                assertEquals("/jellyfin/Videos/$id/stream?Static=true", sent.path)
                assertEquals("bytes=3-5", sent.getHeader("Range"))
                assertTrue(sent.getHeader("Authorization")!!.endsWith("Token=\"$token\""))
            }
        }
    }

    @Test fun ignoresUnknownPathsAndDoesNotFollowRedirects() {
        MockWebServer().use { server ->
            server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", server.url("/other")))
            OriginalStream(server.url("/").toString(), id, token).use { stream ->
                val other = stream.url.substringBeforeLast('/') + "/other"
                client.newCall(Request.Builder().url(other).build()).execute().use { assertEquals(404, it.code) }
                client.newCall(Request.Builder().url(stream.url).head().build()).execute().use {
                    assertEquals(302, it.code)
                    assertNull(it.header("Location"))
                }
                assertEquals(1, server.requestCount)
                assertEquals("HEAD", server.takeRequest().method)
            }
        }
    }

    @Test fun rejectsInsecureOrMalformedTargets() {
        for (url in listOf("http://example.org", "https://user@host", "https://host/?token=x")) {
            assertThrows(IllegalArgumentException::class.java) { OriginalStream(url, id, token) }
        }
        assertThrows(IllegalArgumentException::class.java) { OriginalStream("https://host", "../", token) }
        assertThrows(IllegalArgumentException::class.java) { OriginalStream("https://host", id, "bad\nvalue") }
    }
}
