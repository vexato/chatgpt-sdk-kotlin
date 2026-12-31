package io.github.vexato.chatgpt

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.CodingErrorAction
import java.security.GeneralSecurityException
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

internal class AndroidVault
internal constructor(context: Context, private val fileName: String, private val keyAlias: String) :
    Vault {

    constructor(
        context: Context
    ) : this(context = context, fileName = DEFAULT_FILE_NAME, keyAlias = DEFAULT_KEY_ALIAS)

    private val vaultFile: File
    private val backupFile: File
    private val newFile: File
    private val atomicFile: AtomicFile

    init {
        validateFileName(fileName)
        validateKeyAlias(keyAlias)

        val appContext = context.applicationContext ?: context
        val noBackupDir =
            requireNotNull(appContext.noBackupFilesDir) { "noBackupFilesDir is unavailable" }

        vaultFile = File(noBackupDir, fileName)
        backupFile = File(noBackupDir, "$fileName.bak")
        newFile = File(noBackupDir, "$fileName.new")
        atomicFile = AtomicFile(vaultFile)
    }

    override fun read(): String? =
        synchronized(VAULT_LOCK) {
            if (!vaultFile.exists() && !backupFile.exists()) {
                return null
            }

            val payload =
                try {
                    atomicFile.openRead().use { input -> readBounded(input, MAX_FILE_BYTES) }
                } catch (e: IOException) {
                    throw SecurityException("Failed to read vault data", e)
                }

            if (payload.size < MIN_FILE_BYTES) {
                throw SecurityException("Vault data is truncated")
            }

            val version = payload[0]
            if (version != FORMAT_VERSION) {
                throw SecurityException("Unsupported vault format version")
            }

            val ivLength = payload[1].toInt() and 0xFF
            if (ivLength != GCM_IV_BYTES) {
                throw SecurityException("Invalid vault IV length")
            }

            val header = payload.copyOfRange(0, HEADER_BYTES)
            val iv = payload.copyOfRange(HEADER_BYTES, HEADER_BYTES + ivLength)
            val ciphertext = payload.copyOfRange(HEADER_BYTES + ivLength, payload.size)

            val key =
                try {
                    getExistingKey(loadKeyStore())
                } catch (e: GeneralSecurityException) {
                    throw SecurityException("Failed to access vault key", e)
                } catch (e: IOException) {
                    throw SecurityException("Failed to access vault keystore", e)
                } ?: throw SecurityException("Vault key is unavailable")

            var plaintextBytes: ByteArray? = null
            try {
                val cipher = Cipher.getInstance(TRANSFORMATION)
                cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(GCM_TAG_BITS, iv))
                cipher.updateAAD(buildAad(header))
                plaintextBytes = cipher.doFinal(ciphertext)
                return decodeUtf8Strict(plaintextBytes)
            } catch (e: GeneralSecurityException) {
                throw SecurityException("Failed to decrypt vault data", e)
            } catch (e: CharacterCodingException) {
                throw SecurityException("Vault data is not valid UTF-8", e)
            } finally {
                plaintextBytes?.fill(0)
            }
        }

    override fun write(value: String): Unit =
        synchronized(VAULT_LOCK) {
            val plaintextBytes = value.toByteArray(Charsets.UTF_8)
            val payload =
                try {
                    if (plaintextBytes.size > MAX_PLAINTEXT_BYTES) {
                        throw IllegalArgumentException("Vault value exceeds maximum allowed size")
                    }

                    val key =
                        try {
                            getOrCreateKey(loadKeyStore())
                        } catch (e: GeneralSecurityException) {
                            throw SecurityException("Failed to initialize vault key", e)
                        } catch (e: IOException) {
                            throw SecurityException("Failed to access vault keystore", e)
                        }

                    try {
                        val cipher = Cipher.getInstance(TRANSFORMATION)
                        // Omit caller IV so Android Keystore generates a fresh randomized IV.
                        cipher.init(Cipher.ENCRYPT_MODE, key)

                        val iv = cipher.iv
                        if (iv == null || iv.size != GCM_IV_BYTES) {
                            throw SecurityException("Unexpected IV length generated by keystore")
                        }

                        val header = byteArrayOf(FORMAT_VERSION, iv.size.toByte())
                        cipher.updateAAD(buildAad(header))
                        val ciphertext = cipher.doFinal(plaintextBytes)
                        if (ciphertext.size < GCM_TAG_BYTES) {
                            throw SecurityException("Encrypted vault payload is invalid")
                        }

                        ByteArray(HEADER_BYTES + iv.size + ciphertext.size).also { output ->
                            System.arraycopy(header, 0, output, 0, HEADER_BYTES)
                            System.arraycopy(iv, 0, output, HEADER_BYTES, iv.size)
                            System.arraycopy(
                                ciphertext,
                                0,
                                output,
                                HEADER_BYTES + iv.size,
                                ciphertext.size,
                            )
                        }
                    } catch (e: GeneralSecurityException) {
                        throw SecurityException("Failed to encrypt vault data", e)
                    }
                } finally {
                    plaintextBytes.fill(0)
                }

            ensureParentDir()

            var stream: FileOutputStream? = null
            try {
                stream = atomicFile.startWrite()
                stream.write(payload)
                stream.flush()
                atomicFile.finishWrite(stream)
                stream = null
            } catch (e: Throwable) {
                stream?.let { out ->
                    runCatching { atomicFile.failWrite(out) }.onFailure { e.addSuppressed(it) }
                }
                throw e
            }
        }

    override fun clear(): Unit =
        synchronized(VAULT_LOCK) {
            var failure: Throwable? = null

            // Delete the Keystore key first so any leftover ciphertext is unrecoverable.
            try {
                val keyStore = loadKeyStore()
                if (keyStore.containsAlias(keyAlias)) {
                    keyStore.deleteEntry(keyAlias)
                    if (keyStore.containsAlias(keyAlias)) {
                        throw SecurityException("Failed to delete vault key")
                    }
                }
            } catch (e: GeneralSecurityException) {
                failure = SecurityException("Failed to delete vault key", e)
            } catch (e: IOException) {
                failure = e
            } catch (e: SecurityException) {
                failure = e
            }

            try {
                atomicFile.delete()
                val undeleted =
                    listOf(vaultFile, backupFile, newFile).any { it.exists() && !it.delete() }
                if (undeleted || vaultFile.exists() || backupFile.exists() || newFile.exists()) {
                    throw IOException("Failed to delete vault file")
                }
            } catch (e: IOException) {
                val current = failure
                if (current == null) {
                    failure = e
                } else {
                    current.addSuppressed(e)
                }
            }

            failure?.let { throw it }
        }

    private fun loadKeyStore(): KeyStore =
        KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }

    private fun getExistingKey(keyStore: KeyStore): SecretKey? {
        if (!keyStore.containsAlias(keyAlias)) {
            return null
        }
        val entry =
            keyStore.getKey(keyAlias, null)
                ?: throw SecurityException("Vault key entry is unavailable")
        return entry as? SecretKey ?: throw SecurityException("Vault key entry has unexpected type")
    }

    private fun getOrCreateKey(keyStore: KeyStore): SecretKey {
        getExistingKey(keyStore)?.let {
            return it
        }

        val keyGenerator =
            KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, ANDROID_KEYSTORE)
        val spec =
            KeyGenParameterSpec.Builder(
                    keyAlias,
                    KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                )
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setKeySize(AES_KEY_BITS)
                .setRandomizedEncryptionRequired(true)
                .build()
        keyGenerator.init(spec)
        return keyGenerator.generateKey()
    }

    private fun buildAad(header: ByteArray): ByteArray {
        val contextBytes = "$keyAlias\u0000$fileName".toByteArray(Charsets.UTF_8)
        return ByteArray(header.size + contextBytes.size).also { aad ->
            System.arraycopy(header, 0, aad, 0, header.size)
            System.arraycopy(contextBytes, 0, aad, header.size, contextBytes.size)
        }
    }

    private fun ensureParentDir() {
        val dir = vaultFile.parentFile ?: throw IOException("Vault directory is unavailable")
        if (!dir.exists() && !dir.mkdirs() && !dir.isDirectory) {
            throw IOException("Failed to create vault directory")
        }
        if (!dir.isDirectory) {
            throw IOException("Vault parent path is not a directory")
        }
    }

    private fun readBounded(input: InputStream, maxBytes: Int): ByteArray {
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(DEFAULT_BUFFER_SIZE)
        var total = 0
        while (true) {
            val read = input.read(buffer)
            if (read == -1) break
            if (read > maxBytes - total) {
                throw SecurityException("Vault file exceeds maximum allowed size")
            }
            total += read
            output.write(buffer, 0, read)
        }
        return output.toByteArray()
    }

    private fun decodeUtf8Strict(bytes: ByteArray): String {
        val decoder =
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
        val charBuffer = decoder.decode(ByteBuffer.wrap(bytes))
        return try {
            charBuffer.toString()
        } finally {
            if (charBuffer.hasArray()) {
                val start = charBuffer.arrayOffset()
                charBuffer.array().fill('\u0000', start, start + charBuffer.limit())
            }
        }
    }

    private fun validateFileName(name: String) {
        require(name.isNotBlank()) { "Vault file name must not be blank" }
        require(name != "." && name != "..") { "Invalid vault file name" }
        require(!name.contains('/') && !name.contains('\\') && !name.contains('\u0000')) {
            "Vault file name must not contain path separators or null characters"
        }
        require(!name.endsWith(".bak") && !name.endsWith(".new")) {
            "Vault file name must not use reserved atomic-file suffixes"
        }
    }

    private fun validateKeyAlias(alias: String) {
        require(alias.isNotBlank()) { "Vault key alias must not be blank" }
        require(!alias.contains('\u0000')) { "Vault key alias must not contain null characters" }
    }

    private companion object {
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
        const val TRANSFORMATION = "AES/GCM/NoPadding"
        const val DEFAULT_FILE_NAME = "io.github.vexato.chatgpt.vault"
        const val DEFAULT_KEY_ALIAS = "io.github.vexato.chatgpt.android_vault_key"

        const val FORMAT_VERSION: Byte = 0x01
        const val HEADER_BYTES = 2 // [version, ivLength]
        const val AES_KEY_BITS = 256
        const val GCM_IV_BYTES = 12
        const val GCM_TAG_BITS = 128
        const val GCM_TAG_BYTES = GCM_TAG_BITS / 8
        const val MAX_PLAINTEXT_BYTES = 1024 * 1024 // 1 MiB
        const val MIN_FILE_BYTES = HEADER_BYTES + GCM_IV_BYTES + GCM_TAG_BYTES
        const val MAX_FILE_BYTES = HEADER_BYTES + GCM_IV_BYTES + MAX_PLAINTEXT_BYTES + GCM_TAG_BYTES

        val VAULT_LOCK = Any()
    }
}
