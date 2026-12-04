package com.pi.app.network

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test

class ConnectLinkValidatorTest {

    @Test
    fun `accepts plain http and https gateway urls and extracts displayAuthority`() {
        val https = ConnectLinkValidator.validate("https://pi.example.com:8443/sub/?a=1")
        assertNotNull(https)
        assertEquals("https://pi.example.com:8443", https?.displayAuthority)

        val defaultPort = ConnectLinkValidator.validate("https://pi.example.com/")
        assertNotNull(defaultPort)
        assertEquals("https://pi.example.com", defaultPort?.displayAuthority)
        assertEquals("https://pi.example.com", defaultPort?.normalizedUrl)

        val lan = ConnectLinkValidator.validate("http://192.168.1.10:4100")
        assertNotNull(lan)
        assertEquals("http://192.168.1.10:4100", lan?.displayAuthority)
    }

    @Test
    fun `rejects userinfo spoofing and non-http schemes`() {
        assertNull(ConnectLinkValidator.validate("https://my-pc.local:4100.padding@evil.com"))
        assertNull(ConnectLinkValidator.validate("https://user:pass@evil.com"))
        assertNull(ConnectLinkValidator.validate("https://evil.com\\@gw.local/"))
        assertNull(ConnectLinkValidator.validate("javascript:alert(1)"))
        assertNull(ConnectLinkValidator.validate("file:///etc/passwd"))
        assertNull(ConnectLinkValidator.validate("   "))
        assertNull(ConnectLinkValidator.validate(null))
    }
}
