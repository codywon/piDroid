package com.pi.app.network

import okhttp3.OkHttpClient
import okhttp3.Request
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import kotlin.concurrent.thread

class AuthInterceptorTest {

    private class TinyHttpServer(
        private val handler: (path: String, headers: Map<String, String>) -> String
    ) {
        private val server = ServerSocket(0, 16, InetAddress.getByName("127.0.0.1"))
        val port: Int get() = server.localPort

        @Volatile
        private var running = true

        private val worker = thread(isDaemon = true, name = "tiny-http-${server.localPort}") {
            while (running) {
                val socket = runCatching { server.accept() }.getOrNull() ?: break
                runCatching {
                    socket.soTimeout = 3000
                    val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.ISO_8859_1))
                    val requestLine = reader.readLine() ?: ""
                    val path = requestLine.split(' ').getOrNull(1) ?: "/"
                    val headers = linkedMapOf<String, String>()
                    while (true) {
                        val line = reader.readLine() ?: break
                        if (line.isEmpty()) break
                        val colon = line.indexOf(':')
                        if (colon > 0) {
                            headers[line.substring(0, colon).trim().lowercase()] =
                                line.substring(colon + 1).trim()
                        }
                    }
                    val response = handler(path, headers)
                    socket.getOutputStream().use { out ->
                        out.write(response.toByteArray(Charsets.ISO_8859_1))
                        out.flush()
                    }
                }
                runCatching { socket.close() }
            }
        }

        fun stop() {
            running = false
            runCatching { server.close() }
            runCatching { worker.join(1000) }
        }
    }

    private lateinit var gatewayServer: TinyHttpServer
    private lateinit var thirdPartyServer: TinyHttpServer

    @Volatile
    private var gatewayAuthSeen: String? = null

    @Volatile
    private var thirdPartyAuthSeen: String? = null

    private fun httpResponse(statusLine: String, extraHeaders: List<String> = emptyList()): String {
        val sb = StringBuilder()
        sb.append("HTTP/1.1 ").append(statusLine).append("\r\n")
        for (h in extraHeaders) {
            sb.append(h).append("\r\n")
        }
        sb.append("Content-Length: 0\r\n")
        sb.append("Connection: close\r\n\r\n")
        return sb.toString()
    }

    @Before
    fun setUp() {
        AuthRejectionSignal.clear()
        gatewayAuthSeen = null
        thirdPartyAuthSeen = null

        thirdPartyServer = TinyHttpServer { path, headers ->
            if (path == "/img.png") {
                thirdPartyAuthSeen = headers["authorization"]
                httpResponse(
                    "401 Unauthorized",
                    listOf("WWW-Authenticate: ${AuthRejection.WWW_AUTHENTICATE_INVALID_TOKEN}")
                )
            } else {
                httpResponse("404 Not Found")
            }
        }

        gatewayServer = TinyHttpServer { path, headers ->
            when (path) {
                "/ok" -> {
                    gatewayAuthSeen = headers["authorization"]
                    httpResponse("200 OK")
                }
                "/reject" -> {
                    gatewayAuthSeen = headers["authorization"]
                    httpResponse(
                        "401 Unauthorized",
                        listOf("WWW-Authenticate: ${AuthRejection.WWW_AUTHENTICATE_INVALID_TOKEN}")
                    )
                }
                "/redirect-out" -> {
                    val target = "http://127.0.0.1:${thirdPartyServer.port}/img.png"
                    httpResponse("302 Found", listOf("Location: $target"))
                }
                else -> httpResponse("404 Not Found")
            }
        }
    }

    @After
    fun tearDown() {
        AuthRejectionSignal.clear()
        gatewayServer.stop()
        thirdPartyServer.stop()
    }

    @Test
    fun `attaches stored token only to gateway and classifies gateway 401`() {
        val gwUrl = "http://127.0.0.1:${gatewayServer.port}"
        val client = OkHttpClient.Builder()
            .addInterceptor(AuthInterceptor({ gwUrl }, { "pi_secret_123" }))
            .build()

        client.newCall(Request.Builder().url("$gwUrl/ok").build()).execute().use { resp ->
            assertEquals(200, resp.code)
        }
        assertEquals("Bearer pi_secret_123", gatewayAuthSeen)
        assertFalse(AuthRejectionSignal.rejected.value)

        // Third-party host must NOT receive token and its 401 must NOT trigger AuthRejectionSignal
        val thirdUrl = "http://127.0.0.1:${thirdPartyServer.port}/img.png"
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
