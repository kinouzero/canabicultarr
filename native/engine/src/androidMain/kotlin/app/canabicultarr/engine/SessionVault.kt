package app.canabicultarr.engine

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.File
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.serialization.json.Json

/** Each credential has a distinct Keystore key, binding and private file outside system backups. */
internal class SessionVault(context: Context, private val backup: Boolean = false) {
    private val name = if (backup) "backup-schedule" else "native-session"
    private val file = AtomicFile(File(context.noBackupFilesDir, "$name-v1"))
    private val binding = "canabicultarr/$name/v1".encodeToByteArray()
    private val alias = if (backup) "canabicultarr.backup.v1" else "canabicultarr.session.v1"

    fun exists() = file.baseFile.exists()

    private fun key(locked: Boolean, create: Boolean): SecretKey {
        check(!backup || !locked)
        val alias = if (locked) "canabicultarr.bio.v1" else this.alias
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        val existing = store.getKey(alias, null) as? SecretKey
        if (existing != null) return existing
        check(create)
        val spec = KeyGenParameterSpec.Builder(alias, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
            .setUserAuthenticationRequired(locked)
            .build()
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(spec)
            generateKey()
        }
    }

    private fun cipher() = Cipher.getInstance("AES/GCM/NoPadding")

    fun prepareWrite(locked: Boolean): Cipher {
        check(!exists())
        return cipher().apply { init(Cipher.ENCRYPT_MODE, key(locked, create = true)) }
    }

    fun write(session: NativeSession, locked: Boolean, cipher: Cipher) {
        check(!backup)
        writeBytes(Json.encodeToString(session).encodeToByteArray(), locked, cipher)
    }

    fun savePassword(password: String) {
        check(backup)
        val cipher = prepareWrite(false)
        writeBytes(password.encodeToByteArray(), false, cipher)
    }

    private fun writeBytes(bytes: ByteArray, locked: Boolean, cipher: Cipher) {
        check(!exists() && cipher.iv.size == 12)
        val iv = cipher.iv
        val mode = if (locked) 1.toByte() else 0.toByte()
        cipher.updateAAD(binding + mode)
        val sealed = try { cipher.doFinal(bytes) } finally { bytes.fill(0) }
        val stream = file.startWrite()
        try {
            stream.write(mode.toInt())
            stream.write(iv)
            stream.write(sealed)
            file.finishWrite(stream)
        } catch (failure: Exception) {
            file.failWrite(stream)
            throw failure
        }
    }

    private fun stored(): ByteArray {
        check(file.baseFile.length() in 30L..4096L)
        return file.readFully().also { check(it[0].toInt() in 0..1) }
    }

    fun locked() = stored()[0].toInt() == 1

    fun prepareRead(): Cipher {
        val bytes = stored()
        val secret = key(bytes[0].toInt() == 1, create = false)
        return cipher().apply { init(Cipher.DECRYPT_MODE, secret, GCMParameterSpec(128, bytes, 1, 12)) }
    }

    fun read(cipher: Cipher): NativeSession {
        check(!backup)
        return Json.decodeFromString(decrypt(cipher))
    }

    fun loadPassword(): String {
        check(backup)
        return decrypt(prepareRead())
    }

    private fun decrypt(cipher: Cipher): String {
        val bytes = stored()
        cipher.updateAAD(binding + bytes[0])
        val plain = cipher.doFinal(bytes, 13, bytes.size - 13)
        return try { plain.decodeToString(throwOnInvalidSequence = true) } finally { plain.fill(0) }
    }

    fun clear() {
        file.delete()
        check(!exists())
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        for (alias in if (backup) listOf(alias) else listOf(alias, "canabicultarr.bio.v1")) {
            if (store.containsAlias(alias)) store.deleteEntry(alias)
        }
    }
}
