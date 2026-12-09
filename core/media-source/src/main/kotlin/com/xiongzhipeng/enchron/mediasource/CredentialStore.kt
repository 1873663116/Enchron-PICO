package com.xiongzhipeng.enchron.mediasource

import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import java.io.File
import java.security.KeyStore
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

@Serializable
data class StoredCredential(
    val sourceId: String,
    val username: String = "",
    val password: String = "",
    val accessToken: String = "",
    val userId: String = "",
    val domain: String = "",
    val updatedAtEpochMs: Long = System.currentTimeMillis()
)

interface CredentialStore {
    fun put(credential: StoredCredential)
    fun get(sourceId: String): StoredCredential?
    fun remove(sourceId: String)
    fun clearAll()
    fun allSourceIds(): Set<String>
}

class InMemoryCredentialStore : CredentialStore {
    private val map = LinkedHashMap<String, StoredCredential>()

    @Synchronized
    override fun put(credential: StoredCredential) {
        map[credential.sourceId] = credential
    }

    @Synchronized
    override fun get(sourceId: String): StoredCredential? = map[sourceId]

    @Synchronized
    override fun remove(sourceId: String) {
        map.remove(sourceId)
    }

    @Synchronized
    override fun clearAll() {
        map.clear()
    }

    @Synchronized
    override fun allSourceIds(): Set<String> = map.keys.toSet()
}

class EncryptedCredentialStore(
    private val backingFile: File,
    private val keyAlias: String = "enchron_pico_credentials_aes256_gcm",
    private val fallbackKeyBytes: ByteArray? = null,
    private val cipherFactory: () -> Cipher = { Cipher.getInstance("AES/GCM/NoPadding") }
) : CredentialStore {
    private val json = Json { ignoreUnknownKeys = true }
    private val random = SecureRandom()
    private val map = LinkedHashMap<String, StoredCredential>()
    private val secretKey: SecretKey = resolveOrCreateKey()

    init {
        loadLocked()
    }

    @Synchronized
    override fun put(credential: StoredCredential) {
        val previous = map[credential.sourceId]
        map[credential.sourceId] = credential
        try {
            saveLocked()
        } catch (err: Throwable) {
            if (previous == null) {
                map.remove(credential.sourceId)
            } else {
                map[credential.sourceId] = previous
            }
            throw err
        }
    }

    @Synchronized
    override fun get(sourceId: String): StoredCredential? = map[sourceId]

    @Synchronized
    override fun remove(sourceId: String) {
        val previous = map.remove(sourceId) ?: return
        try {
            saveLocked()
        } catch (err: Throwable) {
            map[sourceId] = previous
            throw err
        }
    }

    @Synchronized
    override fun clearAll() {
        map.clear()
        backingFile.delete()
    }

    @Synchronized
    fun reload() {
        map.clear()
        loadLocked()
    }

    @Synchronized
    override fun allSourceIds(): Set<String> = map.keys.toSet()

    private fun loadLocked() {
        if (!backingFile.exists()) return
        runCatching {
            val encoded = backingFile.readText(Charsets.UTF_8).trim()
            if (encoded.isEmpty()) return
            val parts = encoded.split(".")
            if (parts.size != 2) return
            val iv = Base64.getDecoder().decode(parts[0])
            val ciphertext = Base64.getDecoder().decode(parts[1])
            val cipher = cipherFactory()
            cipher.init(Cipher.DECRYPT_MODE, secretKey, GCMParameterSpec(128, iv))
            val plaintext = String(cipher.doFinal(ciphertext), Charsets.UTF_8)
            val decoded = json.decodeFromString(
                MapSerializer(String.serializer(), StoredCredential.serializer()),
                plaintext
            )
            map.clear()
            map.putAll(decoded)
        }
    }

    private fun saveLocked() {
        val plaintext = json.encodeToString(
            MapSerializer(String.serializer(), StoredCredential.serializer()),
            map
        ).toByteArray(Charsets.UTF_8)
        val cipher = cipherFactory()
        cipher.init(Cipher.ENCRYPT_MODE, secretKey)
        val iv = cipher.iv
        check(iv != null && iv.isNotEmpty()) { "AES-GCM cipher did not provide an IV" }
        val ciphertext = cipher.doFinal(plaintext)
        val payload = Base64.getEncoder().encodeToString(iv) + "." + Base64.getEncoder().encodeToString(ciphertext)
        backingFile.parentFile?.mkdirs()
        val tmpFile = File(backingFile.parentFile ?: File("."), "${backingFile.name}.tmp")
        tmpFile.writeText(payload, Charsets.UTF_8)
        if (!tmpFile.renameTo(backingFile)) {
            backingFile.writeText(payload, Charsets.UTF_8)
            tmpFile.delete()
        }
    }

    private fun resolveOrCreateKey(): SecretKey {
        if (fallbackKeyBytes != null && fallbackKeyBytes.size == 32) {
            return SecretKeySpec(fallbackKeyBytes, "AES")
        }
        val androidKey = runCatching {
            val ks = KeyStore.getInstance("AndroidKeyStore")
            ks.load(null)
            val existing = ks.getKey(keyAlias, null) as? SecretKey
            if (existing != null) {
                existing
            } else {
                val specClass = Class.forName("android.security.keystore.KeyGenParameterSpec\$Builder")
                val purposes = 3
                val builder = specClass.getConstructor(String::class.java, Int::class.javaPrimitiveType)
                    .newInstance(keyAlias, purposes)
                specClass.getMethod("setBlockModes", Array<String>::class.java)
                    .invoke(builder, arrayOf("GCM"))
                specClass.getMethod("setEncryptionPaddings", Array<String>::class.java)
                    .invoke(builder, arrayOf("NoPadding"))
                specClass.getMethod("setKeySize", Int::class.javaPrimitiveType)
                    .invoke(builder, 256)
                val spec = specClass.getMethod("build").invoke(builder)
                val kg = KeyGenerator.getInstance("AES", "AndroidKeyStore")
                val initMethod = KeyGenerator::class.java.getMethod(
                    "init",
                    java.security.spec.AlgorithmParameterSpec::class.java
                )
                initMethod.invoke(kg, spec)
                kg.generateKey()
            }
        }.getOrNull()
        if (androidKey != null) return androidKey

        val localKeyFile = File(backingFile.parentFile ?: File("."), ".keystore_fallback.bin")
        val raw = if (localKeyFile.exists() && localKeyFile.length() == 32L) {
            localKeyFile.readBytes()
        } else {
            ByteArray(32).also { bytes ->
                random.nextBytes(bytes)
                localKeyFile.parentFile?.mkdirs()
                localKeyFile.writeBytes(bytes)
            }
        }
        return SecretKeySpec(raw, "AES")
    }
}
