package io.github.vexato.chatgpt

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.security.KeyStore
import java.util.UUID
import javax.crypto.AEADBadTagException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AndroidVaultTest {

    private lateinit var testFileName: String
    private lateinit var testKeyAlias: String
    private lateinit var noBackupDir: File
    private lateinit var vaultFile: File
    private lateinit var backupFile: File
    private lateinit var newFile: File
    private lateinit var vault: AndroidVault

    @Before
    fun setUp() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val suffix = UUID.randomUUID().toString()
        testFileName = "android_vault_test_$suffix.bin"
        testKeyAlias = "io.github.vexato.chatgpt.test_vault_$suffix"
        noBackupDir = context.noBackupFilesDir
        vaultFile = File(noBackupDir, testFileName)
        backupFile = File(noBackupDir, "$testFileName.bak")
        newFile = File(noBackupDir, "$testFileName.new")
        vault = AndroidVault(context, testFileName, testKeyAlias)
    }

    @After
    fun tearDown() {
        cleanupArtifacts(testKeyAlias, vaultFile, backupFile, newFile)
    }

    @Test
    fun readWhenEmpty_returnsNullWithoutCreatingArtifacts() {
        assertNull(vault.read())
        assertFalse(vaultFile.exists())
        assertFalse(backupFile.exists())
        assertFalse(newFile.exists())
        assertFalse(loadKeyStore().containsAlias(testKeyAlias))
    }

    @Test
    fun roundTrip_persistsEncryptedInNoBackupFilesDir() {
        val secret = "token-alpha-12345"
        vault.write(secret)

        assertTrue(vaultFile.exists())
        assertEquals(noBackupDir.canonicalPath, vaultFile.parentFile?.canonicalPath)
        assertFalse(
            "Ciphertext file must not contain plaintext bytes",
            containsSubarray(vaultFile.readBytes(), secret.toByteArray(Charsets.UTF_8)),
        )
        assertEquals(secret, vault.read())

        val unicodeValue = "line1\nline2-🔐-日本語-{\"ok\":true}"
        vault.write(unicodeValue)
        assertEquals(unicodeValue, vault.read())

        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val reopenedVault = AndroidVault(context, testFileName, testKeyAlias)
        assertEquals(unicodeValue, reopenedVault.read())

        vault.write("")
        assertEquals("", vault.read())
    }

    @Test
    fun repeatedWrites_useFreshIvAndCiphertext() {
        val secret = "identical-secret-value"

        vault.write(secret)
        val firstPayload = vaultFile.readBytes()
        val firstIv = firstPayload.copyOfRange(2, 14)

        vault.write(secret)
        val secondPayload = vaultFile.readBytes()
        val secondIv = secondPayload.copyOfRange(2, 14)

        assertFalse("Expected fresh IV per write", firstIv.contentEquals(secondIv))
        assertFalse(
            "Expected different ciphertext per write",
            firstPayload.contentEquals(secondPayload),
        )
        assertEquals(secret, vault.read())
    }

    @Test
    fun clear_removesValueFilesAndKey_andIsIdempotent() {
        vault.write("secret-to-clear")
        assertTrue(vaultFile.exists())
        assertTrue(loadKeyStore().containsAlias(testKeyAlias))

        vault.clear()

        assertNull(vault.read())
        assertFalse(vaultFile.exists())
        assertFalse(backupFile.exists())
        assertFalse(newFile.exists())
        assertFalse(loadKeyStore().containsAlias(testKeyAlias))

        vault.clear()
        assertNull(vault.read())
    }

    @Test
    fun tamperCiphertext_failsClosed() {
        vault.write("sensitive-ciphertext-check")
        val bytes = vaultFile.readBytes()
        bytes[14] = (bytes[14].toInt() xor 0x01).toByte()
        vaultFile.writeBytes(bytes)

        val error = assertThrows<SecurityException> { vault.read() }
        assertTrue(error.cause is AEADBadTagException)
    }

    @Test
    fun tamperIv_failsClosed() {
        vault.write("sensitive-iv-check")
        val bytes = vaultFile.readBytes()
        bytes[2] = (bytes[2].toInt() xor 0x80).toByte()
        vaultFile.writeBytes(bytes)

        val error = assertThrows<SecurityException> { vault.read() }
        assertTrue(error.cause is AEADBadTagException)
    }

    @Test
    fun tamperTag_failsClosed() {
        vault.write("sensitive-tag-check")
        val bytes = vaultFile.readBytes()
        bytes[bytes.lastIndex] = (bytes[bytes.lastIndex].toInt() xor 0x01).toByte()
        vaultFile.writeBytes(bytes)

        val error = assertThrows<SecurityException> { vault.read() }
        assertTrue(error.cause is AEADBadTagException)
    }

    @Test
    fun tamperHeader_failsClosed() {
        vault.write("sensitive-header-check")
        val original = vaultFile.readBytes()

        val badVersion = original.copyOf().also { it[0] = (it[0].toInt() xor 0x01).toByte() }
        vaultFile.writeBytes(badVersion)
        assertThrows<SecurityException> { vault.read() }

        val badIvLength = original.copyOf().also { it[1] = 16 }
        vaultFile.writeBytes(badIvLength)
        assertThrows<SecurityException> { vault.read() }
    }

    @Test
    fun tamperTruncateAppendOrEmpty_failsClosed() {
        vault.write("sensitive-length-check")
        val original = vaultFile.readBytes()

        vaultFile.writeBytes(original.copyOf(original.size - 1))
        val truncatedError = assertThrows<SecurityException> { vault.read() }
        assertTrue(truncatedError.cause is AEADBadTagException)

        vaultFile.writeBytes(original.copyOf(10))
        assertThrows<SecurityException> { vault.read() }

        vaultFile.writeBytes(original + byteArrayOf(0x01))
        val appendedError = assertThrows<SecurityException> { vault.read() }
        assertTrue(appendedError.cause is AEADBadTagException)

        vaultFile.writeBytes(ByteArray(0))
        assertThrows<SecurityException> { vault.read() }
    }

    @Test
    fun deletedKeyWithExistingFile_failsClosedWithoutRegeneratingKey() {
        vault.write("orphaned-ciphertext")
        loadKeyStore().deleteEntry(testKeyAlias)

        assertThrows<SecurityException> { vault.read() }
        assertFalse(loadKeyStore().containsAlias(testKeyAlias))
    }

    @Test
    fun swappedFileFromDifferentVault_failsClosed() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val otherSuffix = UUID.randomUUID().toString()
        val otherFileName = "android_vault_other_$otherSuffix.bin"
        val otherKeyAlias = "io.github.vexato.chatgpt.other_vault_$otherSuffix"
        val otherFile = File(noBackupDir, otherFileName)
        val otherBackup = File(noBackupDir, "$otherFileName.bak")
        val otherNew = File(noBackupDir, "$otherFileName.new")

        try {
            val otherVault = AndroidVault(context, otherFileName, otherKeyAlias)
            vault.write("primary-secret")
            otherVault.write("other-secret")

            vaultFile.writeBytes(otherFile.readBytes())
            val error = assertThrows<SecurityException> { vault.read() }
            assertTrue(error.cause is AEADBadTagException)
        } finally {
            cleanupArtifacts(otherKeyAlias, otherFile, otherBackup, otherNew)
        }
    }

    private fun loadKeyStore(): KeyStore =
        KeyStore.getInstance(ANDROID_KEYSTORE).apply { load(null) }

    private fun cleanupArtifacts(alias: String, vararg files: File) {
        runCatching {
            val keyStore = loadKeyStore()
            if (keyStore.containsAlias(alias)) {
                keyStore.deleteEntry(alias)
            }
        }
        files.forEach { file ->
            runCatching {
                if (file.exists()) {
                    file.delete()
                }
            }
        }
    }

    private fun containsSubarray(haystack: ByteArray, needle: ByteArray): Boolean {
        if (needle.isEmpty() || needle.size > haystack.size) return false
        for (i in 0..(haystack.size - needle.size)) {
            var matched = true
            for (j in needle.indices) {
                if (haystack[i + j] != needle[j]) {
                    matched = false
                    break
                }
            }
            if (matched) return true
        }
        return false
    }

    private inline fun <reified T : Throwable> assertThrows(block: () -> Unit): T {
        try {
            block()
        } catch (t: Throwable) {
            if (t is T) return t
            throw AssertionError(
                "Expected ${T::class.java.simpleName}, got ${t::class.java.simpleName}",
                t,
            )
        }
        fail("Expected ${T::class.java.simpleName} to be thrown")
        throw AssertionError("Unreachable")
    }

    private companion object {
        const val ANDROID_KEYSTORE = "AndroidKeyStore"
    }
}
