package com.dzynova.netfusion.download

import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okio.Buffer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.IOException

class RemoteProberTest {

    private lateinit var server: MockWebServer
    private val client = OkHttpClient()
    private val prober = RemoteProber()

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `range response is split-friendly`() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(206)
                .setHeader("Content-Range", "bytes 0-0/5242880")
                .setHeader("Content-Type", "application/octet-stream")
                .setHeader("ETag", "\"v1\"")
                .setHeader("Content-Disposition", "attachment; filename=\"movie.mkv\"")
                .setBody("x"),
        )

        val result = prober.probe(server.url("/movie.mkv").toString(), client)

        assertTrue(result.supportsRanges)
        assertEquals(5_242_880L, result.totalBytes)
        assertEquals("movie.mkv", result.fileName)
        assertEquals("\"v1\"", result.etag)
    }

    @Test
    fun `whole-file response falls back to one link`() = runBlocking {
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "text/plain")
                .setBody("a".repeat(4_096)),
        )

        val result = prober.probe(server.url("/notes.txt").toString(), client)

        assertFalse(result.supportsRanges)
        assertEquals(4_096L, result.totalBytes)
    }

    @Test
    fun `missing content-length starts with unknown size`() = runBlocking {
        // Hosts that hide the size on the range probe but reveal it on the real GET.
        // A chunked (streamed) response has no Content-Length, so OkHttp reports -1 and
        // the probe must start the download with an unknown size rather than refuse.
        val body = Buffer().write("a".repeat(2_048).toByteArray())
        server.enqueue(
            MockResponse()
                .setResponseCode(200)
                .setHeader("Content-Type", "application/octet-stream")
                .setChunkedBody(body, 512),
        )

        val result = prober.probe(server.url("/stream.bin").toString(), client)

        assertFalse(result.supportsRanges)
        assertEquals(0L, result.totalBytes)
    }

    @Test(expected = IOException::class)
    fun `on-the-fly gzip is rejected`() {
        server.enqueue(
            MockResponse()
                .setResponseCode(206)
                .setHeader("Content-Range", "bytes 0-0/1024")
                .setHeader("Content-Encoding", "gzip")
                .setBody("x"),
        )

        runBlocking {
            prober.probe(server.url("/packed.bin").toString(), client)
        }
    }

    @Test(expected = IOException::class)
    fun `missing size is rejected`() {
        server.enqueue(
            MockResponse()
                .setResponseCode(206)
                .setHeader("Content-Range", "bytes 0-0/*")
                .setBody("x"),
        )

        runBlocking {
            prober.probe(server.url("/stream.bin").toString(), client)
        }
    }
}
