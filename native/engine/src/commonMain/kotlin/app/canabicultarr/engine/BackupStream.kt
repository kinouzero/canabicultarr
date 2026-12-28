package app.canabicultarr.engine

import dev.whyoleg.cryptography.BinarySize.Companion.bits
import dev.whyoleg.cryptography.CryptographyProvider
import dev.whyoleg.cryptography.algorithms.AES
import dev.whyoleg.cryptography.algorithms.PBKDF2
import dev.whyoleg.cryptography.algorithms.SHA256
import dev.whyoleg.cryptography.random.CryptographyRandom
import kotlinx.io.Sink
import kotlinx.io.Source
import kotlinx.io.readByteArray
import kotlinx.serialization.json.Json

// The version fixes the encoding, block sizes and KDF cost. Never read cryptographic
// parameters or allocation sizes directly from an untrusted manifest.
private val signature = "CANA-BACKUP".encodeToByteArray()
private const val VERSION = 1
private const val SALT_BYTES = 16
private const val MAX_PAGE_BYTES = 1024 * 1024
private const val CHECKSUM_BYTES = 32
private const val MAX_OVERHEAD = 64

internal fun archiveCheck(ok: Boolean) {
    if (!ok) invalid("backupInvalid")
}

private class Blocks(private val header: ByteArray, password: String) {
    private val provider = CryptographyProvider.Default
    private val sha = provider.get(SHA256).hasher()
    private val cipher = if (password.isEmpty()) null else {
        val salt = header.copyOfRange(header.size - SALT_BYTES, header.size)
        val secret = password.encodeToByteArray()
        val key = try {
            provider.get(PBKDF2).secretDerivation(SHA256, 600_000, 256.bits, salt)
                .deriveSecretToByteArrayBlocking(secret)
        } finally {
            secret.fill(0)
        }
        try {
            provider.get(AES.GCM).keyDecoder().decodeFromByteArrayBlocking(AES.Key.Format.RAW, key).cipher()
        } finally {
            key.fill(0)
        }
    }
    private var next = 0

    // Bind each page and each media file to its exact position in this archive.
    private fun context() = header + (next++).toString().encodeToByteArray()

    private fun checksum(data: ByteArray) = sha.createHashFunction().use {
        it.update(context())
        it.update(data)
        it.hashToByteArray()
    }

    fun write(sink: Sink, data: ByteArray) {
        if (cipher == null) {
            sink.writeInt(data.size + CHECKSUM_BYTES)
            sink.write(checksum(data))
            sink.write(data)
        } else {
            val sealed = cipher.encryptBlocking(data, context())
            sink.writeInt(sealed.size)
            sink.write(sealed)
        }
    }

    fun read(source: Source, limit: Int): ByteArray {
        val size = source.readInt()
        archiveCheck(size in 1..limit + MAX_OVERHEAD)
        if (cipher == null) {
            archiveCheck(size in (CHECKSUM_BYTES + 1)..(limit + CHECKSUM_BYTES))
            val digest = source.readByteArray(CHECKSUM_BYTES)
            val data = source.readByteArray(size - CHECKSUM_BYTES)
            archiveCheck(checksum(data).contentEquals(digest))
            return data
        }
        val sealed = source.readByteArray(size)
        val data = try {
            cipher.decryptBlocking(sealed, context())
        } catch (_: Exception) {
            invalid("backupInvalid")
        }
        archiveCheck(data.size in 1..limit)
        return data
    }
}

internal class BackupWriter(private val sink: Sink, password: String) {
    private val blocks: Blocks

    init {
        val header = signature + VERSION.toByte() + (if (password.isEmpty()) 0 else 1).toByte() +
            CryptographyRandom.nextBytes(SALT_BYTES)
        sink.write(header)
        blocks = Blocks(header, password)
    }

    inline fun <reified T> page(value: T) {
        val data = Json.encodeToString(value).encodeToByteArray()
        archiveCheck(data.size <= MAX_PAGE_BYTES)
        write(data)
    }

    fun write(data: ByteArray) = blocks.write(sink, data)
}

internal class BackupReader(private val source: Source, password: String, verifying: Boolean = false) {
    // Limit metadata accumulated by the in-memory database. Attachments are checked one at a time.
    private var remainingMetadata = if (verifying) 64L * 1024 * 1024 else Long.MAX_VALUE
    private val blocks: Blocks

    init {
        val header = source.readByteArray(signature.size + 2 + SALT_BYTES)
        archiveCheck(header.copyOf(signature.size).contentEquals(signature))
        if (header[signature.size].toInt() != VERSION) invalid("backupVersion")
        val encrypted = header[signature.size + 1].toInt()
        archiveCheck(encrypted == 0 || encrypted == 1)
        if (encrypted == 1 && password.isEmpty()) invalid("backupNeedsPassword")
        archiveCheck(encrypted == 1 || password.isEmpty())
        blocks = Blocks(header, password)
    }

    inline fun <reified T> page(): T {
        val page = read(MAX_PAGE_BYTES)
        remainingMetadata -= page.size
        if (remainingMetadata < 0) invalid("backupVerificationTooLarge")
        return Json.decodeFromString(page.decodeToString(throwOnInvalidSequence = true))
    }

    fun read(limit: Int) = blocks.read(source, limit)

    fun finish() = archiveCheck(source.exhausted())
}
