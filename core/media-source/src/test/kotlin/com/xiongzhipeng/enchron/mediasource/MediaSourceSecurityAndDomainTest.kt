package com.xiongzhipeng.enchron.mediasource

import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException
import java.nio.file.Files
import java.security.AlgorithmParameters
import java.security.InvalidAlgorithmParameterException
import java.security.Key
import java.security.Provider
import java.security.SecureRandom
import java.security.spec.AlgorithmParameterSpec
import javax.crypto.Cipher
import javax.crypto.CipherSpi

class MediaSourceSecurityAndDomainTest {
    @Test
    fun tofuTrustPolicyGatesUntrustedPromptsToApprovalWindowAndDetectsChanges() {
        val tempDir = Files.createTempDirectory("enchron_pins").toFile()
        val pinStore = CertificatePinStore(tempDir.resolve("pins.json"))
        var changedObserved: Triple<String, String, String>? = null
        val policy = ServerTrustPolicy(
            pinStore = pinStore,
            onApprovalRequested = { _, _ -> true },
            onCertificateChanged = { host, prev, obs -> changedObserved = Triple(host, prev, obs) }
        )

        val outside = policy.evaluate("nas.local", "AA:11", systemTrusted = false)
        assertEquals(CertificateVerificationOutcome.REJECTED_OUTSIDE_APPROVAL_WINDOW, outside.outcome)

        val inside = policy.withApprovalWindow {
            policy.evaluate("nas.local", "AA:11", systemTrusted = false)
        }
        assertEquals(CertificateVerificationOutcome.TRUSTED_PINNED, inside.outcome)
        assertEquals("AA:11", pinStore.fingerprintFor("nas.local"))

        val reloaded = CertificatePinStore(tempDir.resolve("pins.json"))
        assertEquals("AA:11", reloaded.fingerprintFor("nas.local"))

        val changed = policy.evaluate("nas.local", "BB:22", systemTrusted = false)
        assertEquals(CertificateVerificationOutcome.CERTIFICATE_CHANGED, changed.outcome)
        assertEquals(Triple("nas.local", "AA:11", "BB:22"), changedObserved)
        tempDir.deleteRecursively()
    }

    @Test
    fun encryptedCredentialStoreRoundTripsAesGcmCiphertext() {
        val tempDir = Files.createTempDirectory("enchron_creds").toFile()
        val credFile = tempDir.resolve("credentials.enc")
        val key = ByteArray(32) { it.toByte() }
        val store = EncryptedCredentialStore(credFile, fallbackKeyBytes = key)
        store.put(StoredCredential(sourceId = "emby-1", username = "tester", password = "secret-password", accessToken = "tok-123"))

        val rawOnDisk = credFile.readText(Charsets.UTF_8)
        assertFalse(rawOnDisk.contains("secret-password"))
        assertFalse(rawOnDisk.contains("tok-123"))

        val reloaded = EncryptedCredentialStore(credFile, fallbackKeyBytes = key)
        val restored = reloaded.get("emby-1")
        assertEquals("tester", restored?.username)
        assertEquals("secret-password", restored?.password)
        assertEquals("tok-123", restored?.accessToken)

        reloaded.remove("emby-1")
        assertNull(reloaded.get("emby-1"))
        tempDir.deleteRecursively()
    }

    @Test
    fun encryptedCredentialStorePersistsWhenKeystoreForbidsCallerProvidedNonce() {
        val tempDir = Files.createTempDirectory("enchron_creds_keystore").toFile()
        val credFile = tempDir.resolve("credentials.enc")
        val key = ByteArray(32) { (it + 1).toByte() }
        val strictCipherFactory = { newCallerNonceProhibitedAesGcmCipher() }

        val store = EncryptedCredentialStore(credFile, fallbackKeyBytes = key, cipherFactory = strictCipherFactory)
        store.put(StoredCredential(sourceId = "webdav-1", username = "admin", password = "secret-password"))
        store.put(StoredCredential(sourceId = "emby-1", username = "alice", accessToken = "tok-emby", userId = "uid-1"))

        assertTrue(credFile.exists())
        val reloaded = EncryptedCredentialStore(credFile, fallbackKeyBytes = key, cipherFactory = strictCipherFactory)
        assertEquals("secret-password", reloaded.get("webdav-1")?.password)
        assertEquals("tok-emby", reloaded.get("emby-1")?.accessToken)
        assertEquals("uid-1", reloaded.get("emby-1")?.userId)
        tempDir.deleteRecursively()
    }

    @Test
    fun encryptedCredentialStorePropagatesWriteFailureAndRollsBackMemory() {
        val tempDir = Files.createTempDirectory("enchron_creds_fail").toFile()
        val credFile = tempDir.resolve("credentials.enc")
        val key = ByteArray(32) { (it + 2).toByte() }
        val failingCipherFactory: () -> Cipher = { throw InvalidAlgorithmParameterException("Keystore unavailable") }
        val store = EncryptedCredentialStore(credFile, fallbackKeyBytes = key, cipherFactory = failingCipherFactory)

        var thrown: Throwable? = null
        try {
            store.put(StoredCredential(sourceId = "webdav-1", username = "admin", password = "secret"))
        } catch (err: Throwable) {
            thrown = err
        }
        assertTrue(thrown != null)
        assertNull(store.get("webdav-1"))
        assertFalse(credFile.exists())
        tempDir.deleteRecursively()
    }

    private fun newCallerNonceProhibitedAesGcmCipher(): Cipher {
        val delegate = Cipher.getInstance("AES/GCM/NoPadding")
        val spi = object : CipherSpi() {
            override fun engineSetMode(mode: String?) = Unit
            override fun engineSetPadding(padding: String?) = Unit
            override fun engineGetBlockSize(): Int = delegate.blockSize
            override fun engineGetOutputSize(inputLen: Int): Int = delegate.getOutputSize(inputLen)
            override fun engineGetIV(): ByteArray? = delegate.iv
            override fun engineGetParameters(): AlgorithmParameters? = delegate.parameters
            override fun engineInit(opmode: Int, key: Key?, random: SecureRandom?) {
                delegate.init(opmode, key, random)
            }
            override fun engineInit(opmode: Int, key: Key?, params: AlgorithmParameterSpec?, random: SecureRandom?) {
                if (opmode == Cipher.ENCRYPT_MODE && params != null) {
                    throw InvalidAlgorithmParameterException("Caller-provided IV not permitted")
                }
                delegate.init(opmode, key, params, random)
            }
            override fun engineInit(opmode: Int, key: Key?, params: AlgorithmParameters?, random: SecureRandom?) {
                if (opmode == Cipher.ENCRYPT_MODE && params != null) {
                    throw InvalidAlgorithmParameterException("Caller-provided IV not permitted")
                }
                delegate.init(opmode, key, params, random)
            }
            override fun engineUpdate(input: ByteArray?, inputOffset: Int, inputLen: Int): ByteArray? =
                delegate.update(input, inputOffset, inputLen)
            override fun engineUpdate(input: ByteArray?, inputOffset: Int, inputLen: Int, output: ByteArray?, outputOffset: Int): Int =
                delegate.update(input, inputOffset, inputLen, output, outputOffset)
            override fun engineDoFinal(input: ByteArray?, inputOffset: Int, inputLen: Int): ByteArray =
                delegate.doFinal(input, inputOffset, inputLen)
            override fun engineDoFinal(input: ByteArray?, inputOffset: Int, inputLen: Int, output: ByteArray?, outputOffset: Int): Int =
                delegate.doFinal(input, inputOffset, inputLen, output, outputOffset)
        }
        val provider = object : Provider("StrictAndroidKeyStoreTest", "1.0", "test") {}
        return object : Cipher(spi, provider, "AES/GCM/NoPadding") {}
    }

    @Test
    fun resilientByteSourceRetriesOnceThenDegradesToTenSecondTimeout() {
        var failCount = 0
        val flaky = object : MediaByteSource {
            override val identifier: String = "flaky"
            override val declaredLength: Long = 16L
            override fun readAt(offset: Long, buffer: ByteArray, bufferOffset: Int, length: Int): Int {
                failCount++
                if (failCount == 1) throw IOException("transient timeout")
                if (failCount <= 2) {
                    buffer[bufferOffset] = 0x42
                    return 1
                }
                throw IOException("persistent failure")
            }
            override fun cancel() = Unit
            override fun close() = Unit
        }
        val resilient = ResilientMediaByteSource(flaky)
        val buf = ByteArray(4)
        assertEquals(1, resilient.readAt(0L, buf, 0, 1))
        assertEquals(1, resilient.retryCount)
        assertFalse(resilient.isDegraded)
        assertEquals(30_000L, resilient.currentTimeoutMs)

        assertEquals(-1, resilient.readAt(1L, buf, 0, 1))
        assertTrue(resilient.isDegraded)
        assertEquals(10_000L, resilient.currentTimeoutMs)
    }

    @Test
    fun trackPreferenceScopeStripsAllSixEpisodePatterns() {
        val ep1 = TrackPreferenceScope.scopeKeyForTitle("smb:1", "[MAI] EIGHTY SIX - S01E01.mkv")
        val ep2 = TrackPreferenceScope.scopeKeyForTitle("smb:1", "[MAI] EIGHTY SIX - S01E12.mkv")
        assertEquals(ep1, ep2)

        val alt1 = TrackPreferenceScope.scopeKeyForTitle("emby:1", "Shoujo Shuumatsu 1x01.mkv")
        val alt2 = TrackPreferenceScope.scopeKeyForTitle("emby:1", "Shoujo Shuumatsu 1x02.mkv")
        assertEquals(alt1, alt2)

        val cn1 = TrackPreferenceScope.scopeKeyForTitle("local", "少女终末旅行 第01集.mkv")
        val cn2 = TrackPreferenceScope.scopeKeyForTitle("local", "少女终末旅行 第05集.mkv")
        assertEquals(cn1, cn2)
    }

    @Test
    fun naturalMediaNameOrderSortsNumericEpisodesNaturally() {
        val sorted = listOf("Episode 10.mkv", "Episode 2.mkv", "Episode 1.mkv").sortedWith(NaturalMediaNameOrder)
        assertEquals(listOf("Episode 1.mkv", "Episode 2.mkv", "Episode 10.mkv"), sorted)
    }

    @Test
    fun httpRangeByteSourceReadsExactSubranges() {
        val payload = ByteArray(1024) { (it % 251).toByte() }
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.method == "HEAD") {
                    return MockResponse().setHeader("Content-Length", payload.size.toString())
                }
                val range = request.getHeader("Range").orEmpty().removePrefix("bytes=")
                val (s, e) = range.split("-").map { it.toInt() }
                val slice = payload.copyOfRange(s, e + 1)
                return MockResponse()
                    .setResponseCode(206)
                    .setHeader("Content-Range", "bytes $s-$e/${payload.size}")
                    .setBody(Buffer().write(slice))
            }
        }
        server.start()
        try {
            val src = HttpRangeByteSource("test", server.url("/movie.mkv").toString(), OkHttpClient())
            assertEquals(1024L, src.declaredLength)
            val out = ByteArray(100)
            val n = src.readAt(200L, out, 0, 100)
            assertEquals(100, n)
            assertArrayEquals(payload.copyOfRange(200, 300), out)
        } finally {
            server.shutdown()
        }
    }
}
