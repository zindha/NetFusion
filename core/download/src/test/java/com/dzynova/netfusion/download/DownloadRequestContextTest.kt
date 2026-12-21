package com.dzynova.netfusion.download

import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DownloadRequestContextTest {
    @Test fun `browser headers survive a same origin redirect`() {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse().setResponseCode(302).setHeader("Location", "/file"))
            server.enqueue(MockResponse().setBody("authenticated download"))
            val session = DownloadRequestContext(server.url("/entry").toString(), "session=private", "Browser/123",
                server.url("/page#private-fragment").toString())
            val client = session.clientFor(OkHttpClient())
            try {
                client.newCall(Request.Builder().url(server.url("/entry")).build()).execute().use {
                    assertEquals("authenticated download", it.body!!.string())
                }
                repeat(2) {
                    val request = server.takeRequest()
                    assertEquals("session=private", request.getHeader("Cookie"))
                    assertEquals("Browser/123", request.getHeader("User-Agent"))
                    assertEquals(server.url("/page").toString(), request.getHeader("Referer"))
                }
            } finally { client.connectionPool.evictAll(); client.dispatcher.executorService.shutdown() }
        }
    }

    @Test fun `browser credentials do not cross origins on redirect`() {
        MockWebServer().use { origin ->
            MockWebServer().use { destination ->
                origin.start(); destination.start()
                origin.enqueue(MockResponse().setResponseCode(302).setHeader("Location", destination.url("/file")))
                destination.enqueue(MockResponse().setBody("public file"))
                val session = DownloadRequestContext(origin.url("/entry").toString(), "session=private", "Browser/123",
                    origin.url("/account").toString())
                val client = session.clientFor(OkHttpClient())
                try {
                    client.newCall(Request.Builder().url(origin.url("/entry")).build()).execute().use { it.body!!.string() }
                    assertEquals("session=private", origin.takeRequest().getHeader("Cookie"))
                    val target = destination.takeRequest()
                    assertNull(target.getHeader("Cookie"))
                    assertNull(target.getHeader("Referer"))
                    assertNull(target.getHeader("Authorization"))
                    assertEquals("Browser/123", target.getHeader("User-Agent"))
                } finally { client.connectionPool.evictAll(); client.dispatcher.executorService.shutdown() }
            }
        }
    }

    @Test fun `https referrer is never sent over cleartext`() {
        MockWebServer().use { server ->
            server.start()
            server.enqueue(MockResponse().setBody("file"))
            val session = DownloadRequestContext(server.url("/file").toString(), referer = "https://example.com/account")
            val client = session.clientFor(OkHttpClient())
            try {
                client.newCall(Request.Builder().url(server.url("/file")).build()).execute().use { it.body!!.string() }
                assertNull(server.takeRequest().getHeader("Referer"))
            } finally { client.connectionPool.evictAll(); client.dispatcher.executorService.shutdown() }
        }
    }
}
