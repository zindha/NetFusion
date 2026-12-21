package com.dzynova.netfusion.net

import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Dns
import java.net.InetAddress
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

/**
 * The redirect guard must reject a private destination on every scheme, not only on
 * cleartext hops: an `https` redirect to a loopback/LAN address is the same
 * application-bound SSRF as an `http` one.
 */
class RedirectGuardTest {

    @Test
    fun `https cannot redirect to public cleartext`() {
        assertNotNull(redirectRejection("http://93.184.216.34/file".toHttpUrl(),
            source = "https://93.184.216.34/file".toHttpUrl()))
    }

    @Test
    fun `redirect validation uses supplied network DNS and rejects mixed answers`() {
        val dns = object : Dns {
            override fun lookup(hostname: String) = listOf(
                InetAddress.getByName("93.184.216.34"), InetAddress.getByName("10.0.0.1"))
        }
        assertNotNull(redirectRejection("https://public.example/file".toHttpUrl(), dns))
    }

    @Test
    fun `public https redirect is allowed`() {
        assertNull(redirectRejection("https://93.184.216.34/file.bin".toHttpUrl()))
    }

    @Test
    fun `private https redirect is rejected`() {
        assertNotNull(redirectRejection("https://10.0.0.5/file.bin".toHttpUrl()))
        assertNotNull(redirectRejection("https://192.168.1.10/file.bin".toHttpUrl()))
        assertNotNull(redirectRejection("https://127.0.0.1/file.bin".toHttpUrl()))
    }

    @Test
    fun `private http redirect is rejected`() {
        assertNotNull(redirectRejection("http://127.0.0.1:8080/file.bin".toHttpUrl()))
    }

    @Test
    fun `missing location is rejected`() {
        assertEquals(
            "The server redirected to an address that is not a valid download link.",
            redirectRejection(null),
        )
    }
}
