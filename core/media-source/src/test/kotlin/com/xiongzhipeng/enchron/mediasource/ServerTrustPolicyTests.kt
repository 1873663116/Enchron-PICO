package com.xiongzhipeng.enchron.mediasource

import kotlinx.coroutines.runBlocking
import okhttp3.Request
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.FileInputStream
import java.net.URI
import java.nio.file.Files
import java.security.KeyStore
import java.security.SecureRandom
import javax.net.ssl.KeyManagerFactory
import javax.net.ssl.SSLContext

class ServerTrustPolicyTests {
    @Test
    fun untrustedCertificateReportingAndApprovalScope() = runBlocking {
        var approvalRequests = 0
        val changes = mutableListOf<ServerCertificateChange>()
        val policy = ServerTrustPolicy(
            approvalHandler = {
                approvalRequests += 1
                true
            },
            certificateChangeHandler = { changes.add(it) }
        )

        assertFalse(
            policy.reportUntrustedCertificate(
                address = "media.example:443",
                currentFingerprint = "DD:EE:FF",
                previousFingerprint = "AA:BB:CC"
            )
        )
        assertEquals(0, approvalRequests)
        assertEquals(
            listOf(
                ServerCertificateChange(
                    address = "media.example:443",
                    previousFingerprint = "AA:BB:CC",
                    currentFingerprint = "DD:EE:FF"
                )
            ),
            changes
        )

        changes.clear()
        assertFalse(
            policy.reportUntrustedCertificate(
                address = "new.example:443",
                currentFingerprint = "11:22:33",
                previousFingerprint = null
            )
        )
        assertTrue(changes.isEmpty())

        val inside = policy.withConnectionApproval(URI("https://media.example")) {
            policy.reportUntrustedCertificate(
                address = "media.example:443",
                currentFingerprint = "DD:EE:FF",
                previousFingerprint = "AA:BB:CC"
            )
        }
        val outside = policy.reportUntrustedCertificate(
            address = "media.example:443",
            currentFingerprint = "DD:EE:FF",
            previousFingerprint = "AA:BB:CC"
        )
        assertTrue(inside)
        assertFalse(outside)
        assertEquals(2, changes.size)
    }

    @Test
    fun cachesClientPerNormalizedHostAndTimeoutAndSharesPoolAndDispatcher() {
        val policy = ServerTrustPolicy()
        val clientA1 = policy.buildOkHttpClient("NAS.LOCAL", connectTimeoutSeconds = 15L, readTimeoutSeconds = 30L)
        val clientA2 = policy.buildOkHttpClient("  nas.local  ", connectTimeoutSeconds = 15L, readTimeoutSeconds = 30L)
        val clientDifferentTimeout = policy.buildOkHttpClient("nas.local", connectTimeoutSeconds = 10L, readTimeoutSeconds = 20L)
        val clientDifferentHost = policy.buildOkHttpClient("emby.local", connectTimeoutSeconds = 15L, readTimeoutSeconds = 30L)

        assertSame(clientA1, clientA2)
        assertNotSame(clientA1, clientDifferentTimeout)
        assertNotSame(clientA1, clientDifferentHost)
        assertSame(clientA1.connectionPool, clientDifferentTimeout.connectionPool)
        assertSame(clientA1.connectionPool, clientDifferentHost.connectionPool)
        assertSame(clientA1.dispatcher, clientDifferentTimeout.dispatcher)
        assertSame(clientA1.dispatcher, clientDifferentHost.dispatcher)
    }

    @Test
    fun cachedOkHttpClientEnforcesDynamicPinChangesAndApprovalWindowsOverLiveTls() {
        val dir = Files.createTempDirectory("enchron_trust_cache_tls").toFile()
        val keystoreFile = File(dir, "server.p12")
        val password = "changeit"
        val keytoolExit = ProcessBuilder(
            "keytool", "-genkeypair", "-alias", "server",
            "-keyalg", "RSA", "-keysize", "2048", "-validity", "2",
            "-dname", "CN=selfsigned.enchron.invalid,O=EnchronTest",
            "-storetype", "PKCS12",
            "-keystore", keystoreFile.absolutePath,
            "-storepass", password, "-keypass", password
        ).redirectErrorStream(true).start().waitFor()
        assertEquals(0, keytoolExit)

        val ks = KeyStore.getInstance("PKCS12")
        FileInputStream(keystoreFile).use { ks.load(it, password.toCharArray()) }
        val kmf = KeyManagerFactory.getInstance(KeyManagerFactory.getDefaultAlgorithm())
        kmf.init(ks, password.toCharArray())
        val serverSsl = SSLContext.getInstance("TLS")
        serverSsl.init(kmf.keyManagers, null, SecureRandom())

        val server = MockWebServer()
        server.useHttps(serverSsl.socketFactory, false)
        repeat(6) {
            server.enqueue(MockResponse().setResponseCode(200).setBody("pong"))
        }
        server.start()
        try {
            val pinStore = CertificatePinStore()
            var approveNext = true
            val changedEvents = mutableListOf<Triple<String, String, String>>()
            val policy = ServerTrustPolicy(
                pinStore = pinStore,
                systemTrustManager = null,
                onApprovalRequested = { _, _ -> approveNext },
                onCertificateChanged = { h, prev, obs -> changedEvents.add(Triple(h, prev, obs)) }
            )
            val host = server.hostName
            val url = server.url("/ping").toString()
            val cachedClient = policy.buildOkHttpClient(host)
            assertSame(cachedClient, policy.buildOkHttpClient(host))

            val outsideErr = runCatching {
                cachedClient.newCall(Request.Builder().url(url).get().build()).execute().close()
            }.exceptionOrNull()
            val outsideUntrusted = findCause<UntrustedServerCertificateException>(outsideErr)
            assertNotNull(outsideUntrusted)
            assertFalse(outsideUntrusted!!.insideApprovalWindow)

            approveNext = false
            val unapprovedInsideErr = runCatching {
                policy.withApprovalWindow {
                    cachedClient.newCall(Request.Builder().url(url).get().build()).execute().close()
                }
            }.exceptionOrNull()
            val insideUntrusted = findCause<UntrustedServerCertificateException>(unapprovedInsideErr)
            assertNotNull(insideUntrusted)
            assertTrue(insideUntrusted!!.insideApprovalWindow)

            approveNext = true
            val firstBody = policy.withApprovalWindow {
                cachedClient.newCall(Request.Builder().url(url).get().build()).execute().use { resp ->
                    assertEquals(200, resp.code)
                    resp.body?.string().orEmpty()
                }
            }
            assertEquals("pong", firstBody)
            val pinnedFingerprint = pinStore.fingerprintFor(host)
            assertNotNull(pinnedFingerprint)

            val secondBody = cachedClient.newCall(Request.Builder().url(url).get().build()).execute().use { resp ->
                assertEquals(200, resp.code)
                resp.body?.string().orEmpty()
            }
            assertEquals("pong", secondBody)
            assertEquals(1, cachedClient.connectionPool.connectionCount())
            val req1 = server.takeRequest()
            val req2 = server.takeRequest()
            assertEquals(0, req1.sequenceNumber)
            assertEquals(1, req2.sequenceNumber)

            pinStore.trustFingerprint(host, "00:11:22:33")
            val changedErr = runCatching {
                cachedClient.newCall(Request.Builder().url(url).get().build()).execute().close()
            }.exceptionOrNull()
            val certChanged = findCause<ServerCertificateChangedException>(changedErr)
            assertNotNull(certChanged)
            assertEquals("00:11:22:33", certChanged!!.previousFingerprint)
            assertEquals(pinnedFingerprint, certChanged.observedFingerprint)
            assertEquals(1, changedEvents.size)

            pinStore.removePin(host)
            val revokedErr = runCatching {
                cachedClient.newCall(Request.Builder().url(url).get().build()).execute().close()
            }.exceptionOrNull()
            val revokedUntrusted = findCause<UntrustedServerCertificateException>(revokedErr)
            assertNotNull(revokedUntrusted)
            assertFalse(revokedUntrusted!!.insideApprovalWindow)
            assertSame(cachedClient, policy.buildOkHttpClient(host))
        } finally {
            server.shutdown()
            dir.deleteRecursively()
        }
    }

    private inline fun <reified T : Throwable> findCause(root: Throwable?): T? {
        var cur = root
        while (cur != null) {
            if (cur is T) return cur
            cur = cur.cause
        }
        return null
    }
}
