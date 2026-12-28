package app.canabicultarr.engine

import dev.whyoleg.cryptography.CryptographyProvider
import dev.whyoleg.cryptography.algorithms.AES
import dev.whyoleg.cryptography.random.CryptographyRandom

internal class JournalVault(raw: String) : SnapshotVault {
    private val cipher = CryptographyProvider.Default.get(AES.GCM)
        .keyDecoder().decodeFromByteArrayBlocking(AES.Key.Format.RAW, raw.hexToByteArray()).cipher()

    override fun seal(context: String, data: ByteArray) = cipher.encryptBlocking(data, context.encodeToByteArray())
    override fun open(context: String, sealed: ByteArray): ByteArray = try {
        cipher.decryptBlocking(sealed, context.encodeToByteArray())
    } catch (_: Exception) {
        throw SyncFailure(409)
    }
}

internal fun newCacheKey() = CryptographyRandom.nextBytes(32).toHexString()
