package app.canabicultarr.engine

import android.content.Context
import io.ktor.client.engine.android.Android
import io.ktor.http.Url
import javax.crypto.Cipher
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

suspend fun checkNativeUpdate(installedVersion: String): NativeUpdate =
    nativeReleases.check(installedVersion) { Android.create() }

/** Run on an I/O dispatcher. A screen holds an unlocked session only until it is dismissed. */
class AndroidConnection(context: Context) {
    private val app = context.applicationContext
    private val vault = SessionVault(app)
    private var current: NativeSession? = null

    companion object {
        private val serial = Mutex()

        fun address(input: String, pairing: Boolean): String? = try {
            (if (pairing) NativeLink.parse(input).origin else instanceOrigin(input)).toString().trimEnd('/')
        } catch (_: IllegalArgumentException) {
            null
        }

        fun error(failure: Exception) = when (failure) {
            is CancellationException -> throw failure
            is SyncFailure -> failure.messageKey()
            else -> "storageUnavailable"
        }
    }

    fun saved() = vault.exists()
    fun locked() = vault.locked()
    fun unlockCipher() = vault.prepareRead()
    fun enrollmentCipher() = vault.prepareWrite(true)

    private suspend fun <T> request(origin: Url, session: NativeSession?, block: suspend (ServerSites) -> T): T {
        val engine = Android.create()
        return try {
            ServerSites(origin, engine, session).use { block(it) }
        } finally {
            engine.close()
        }
    }

    suspend fun connect(
        input: String, pairing: Boolean, email: String, password: String, label: String, protectedCipher: Cipher?,
    ): ConnectionState = serial.withLock {
        val link = if (pairing) NativeLink.parse(input) else null
        val origin = link?.origin ?: instanceOrigin(input)
        check(!saved())
        val cipher = protectedCipher ?: vault.prepareWrite(false)
        val session = request(origin, null) { server ->
            if (link != null) server.redeem(link, label) else server.login(email, password, label)
        }
        try {
            vault.write(session, protectedCipher != null, cipher)
        } catch (failure: Exception) {
            try {
                request(origin, session) { it.disconnect() }
            } catch (rollback: Exception) {
                failure.addSuppressed(rollback)
            }
            throw failure
        }
        current = session
        profile { it.refresh() }
    }

    suspend fun restore(cipher: Cipher?): ConnectionState = serial.withLock {
        current = vault.read(cipher ?: vault.prepareRead())
        profile { it.refresh() }
    }

    private suspend fun <T> profile(block: suspend (NativeProfile) -> T): T {
        val session = checkNotNull(current)
        return request(instanceOrigin(session.origin), session) { server ->
            NativeProfile(server, app.filesDir.absolutePath) { AndroidSites(app, it).open() }.use { block(it) }
        }
    }

    suspend fun refresh(
        action: JournalAction? = null, media: MediaAction? = null, photo: ByteArray? = null,
        stock: StockAction? = null,
    ) = serial.withLock { profile { it.refresh(action, media, photo, stock) } }

    suspend fun workspace(request: RecordRequest.Workspace, photo: ByteArray? = null): RecordResult = serial.withLock {
        profile { it.workspace(request, photo) }
    }

    suspend fun disconnect(localOnly: Boolean, confirmPending: Boolean) = serial.withLock {
        if (current != null) profile { it.disconnect(localOnly, confirmPending) } else check(localOnly)
        vault.clear()
        current = null
    }
}
