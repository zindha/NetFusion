package com.dzynova.netfusion.download

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient

/** Browser session headers live only in memory and are never written to task/journal files. */
class DownloadRequestContext(
    originUrl: String,
    private val cookie: String? = null,
    private val userAgent: String? = null,
    referer: String? = null,
) {
    private val origin = requireNotNull(originUrl.toHttpUrlOrNull())
    private val referer = referer?.toHttpUrlOrNull()?.newBuilder()
        ?.username("")?.password("")?.fragment(null)?.build()

    fun clientFor(client: OkHttpClient): OkHttpClient = client.newBuilder()
        .addNetworkInterceptor { chain ->
            val request = chain.request()
            val builder = request.newBuilder()
            userAgent?.takeIf { it.isNotBlank() }?.let { builder.header("User-Agent", it) }
            if (request.url.sameOrigin(origin)) {
                cookie?.takeIf { it.isNotBlank() }?.let { builder.header("Cookie", it) }
                referer?.takeUnless { it.isHttps && !request.url.isHttps }?.let {
                    val safeReferer = if (it.sameOrigin(request.url)) it else it.newBuilder().encodedPath("/")
                        .query(null).build()
                    builder.header("Referer", safeReferer.toString())
                }
            } else {
                builder.removeHeader("Cookie").removeHeader("Authorization").removeHeader("Referer")
            }
            chain.proceed(builder.build())
        }
        .build()

    private fun HttpUrl.sameOrigin(other: HttpUrl): Boolean =
        scheme == other.scheme && host == other.host && port == other.port
}
