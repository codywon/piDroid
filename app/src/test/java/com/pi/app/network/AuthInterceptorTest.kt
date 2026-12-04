package com.pi.app.network

import com.sun.net.httpserver.HttpServer
import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.net.InetSocketAddress

class AuthInterceptorTest {

    private lateinit var gatewayServer: HttpServer
    private lateinit var thirdPartyServer: HttpServer
    private var gatewayAuthSeen: String? = null
    private var thirdPartyAuthSeen: String? = null

    @Before
    fun setUp() {
        AuthRejectionSignal.clear()
        gatewayAuthSeen = null
        thirdPartyAuthSeen = null

        thirdPartyServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/img.png") { ex ->
                thirdPartyAuthSeen = ex.requestHeaders.getFirst("Authorization")
                ex.responseHeaders.add("WWW-Authenticate", AuthRejection.WWW_AUTHENTICATE_INVALID_TOKEN)
                ex.sendResponseHeaders(401, -1)
                ex.close()
            }
            start()
        }

        gatewayServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
            createContext("/ok") { ex ->
                gatewayAuthSeen = ex.requestHeaders.getFirst("Authorization")
                ex.sendResponseHeaders(200, -1)
                ex.close()
            }
            createContext("/reject") { ex ->
                gatewayAuthSeen = ex.requestHeaders.getFirst("Authorization")
                ex.responseHeaders.add("WWW-Authenticate", AuthRejection.WWW_AUTHENTICATE_INVALID_TOKEN)
                ex.sendResponseHeaders(401, -1)
                ex.close()
            }
            createContext("/redirect-out") { ex ->
                val target = "http://127.0.0.1:${thirdPartyServer.address.port}/img.png"
                ex.responseHeaders.add("Location", target)
                ex.sendResponseHeaders(302, -1)
                ex.close()
            }
            start()
        }
    }

    @After
    fun tearDown() {
        AuthRejectionSignal.clear()
        gatewayServer.stop(0)
        thirdPartyServer.stop(0)
    }

    @Test
    fun `attaches stored token only to gateway and classifies gateway 401`() {
        val gwUrl = "http://127.0.0.1:${gatewayServer.address.port}"
        val client = OkHttpClient.Builder()
            .addInterceptor(AuthInterceptor({ gwUrl }, { "pi_secret_123" }))
            .build()

        client.newCall(Request.Builder().url("$gwUrl/ok").build()).execute().use { resp ->
            assertEquals(200, resp.code)
        }
        assertEquals("Bearer pi_secret_123", gatewayAuthSeen)
        assertFalse(AuthRejectionSignal.rejected.value)

        // Third-party host must NOT receive token and its 401 must NOT trigger AuthRejectionSignal
        val thirdUrl = "http://127.0.0.1:${thirdPartyServer.address.port}/img.png"
        client.newCall(Request.Builder().url(thirdUrl).build()).execute().use { resp ->
            assertEquals(401, resp.code)
        }
        assertNull(thirdPartyAuthSeen)
        assertFalse(AuthRejectionSignal.rejected.value)

        // Cross-origin redirect from gateway to third-party must NOT trip AuthRejectionSignal
        client.newCall(Request.Builder().url("$gwUrl/redirect-out").build()).execute().use { resp ->
            assertEquals(401, resp.code)
        }
        assertFalse(AuthRejectionSignal.rejected.value)

        // Candidate Authorization header must pass through untouched and not trip global signal
        client.newCall(
            Request.Builder().url("$gwUrl/reject").header("Authorization", "Bearer candidate").build()
        ).execute().use { resp ->
            assertEquals(401, resp.code)
        }
        assertEquals("Bearer candidate", gatewayAuthSeen)
        assertFalse(AuthRejectionSignal.rejected.value)

        // Stored token 401 from gateway MUST trip global signal
        client.newCall(Request.Builder().url("$gwUrl/reject").build()).execute().use { resp ->
            assertEquals(401, resp.code)
        }
        assertEquals("Bearer pi_secret_123", gatewayAuthSeen)
        assertTrue(AuthRejectionSignal.rejected.value)
    }
}
