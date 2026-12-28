package app.canabicultarr.engine

import app.cash.sqldelight.db.SqlDriver
import io.ktor.client.engine.HttpClientEngine
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.serialization.Serializable

// Regular classes keep the credentials out of generated toString methods.
@Serializable
internal class ConnectionCommand(
    val operation: String,
    val address: String? = null,
    val link: String? = null,
    val email: String? = null,
    val password: String? = null,
    val label: String? = null,
    val session: String? = null,
    val localOnly: Boolean = false,
    val confirmPending: Boolean = false,
    val journal: JournalAction? = null,
    val media: MediaAction? = null,
    val stock: StockAction? = null,
    val workspace: RecordRequest.Workspace? = null,
)

@Serializable
internal class ConnectionReply(
    val origin: String? = null,
    val session: String? = null,
    val state: ConnectionState? = null,
    val record: RecordResult? = null,
    val error: String? = null,
)

/** Only pairing returns a credential. All subsequent requests use the origin inside it. */
internal suspend fun ConnectionCommand.execute(
    engine: () -> HttpClientEngine,
    photo: ByteArray? = null,
    root: String? = null,
    open: (ProfileKey) -> SqlDriver,
): ConnectionReply {
    try {
        require(operation == "refresh" || (journal == null && media == null && stock == null))
        if (operation != "workspace") require(media.accepts(photo))
        require((operation == "workspace") == (workspace != null))
        when (operation) {
            "resolve", "connect" -> {
                require(session == null && (address == null) != (link == null))
                val pairing = link?.let(NativeLink::parse)
                val origin = pairing?.origin ?: instanceOrigin(requireNotNull(address))
                if (operation == "resolve") return ConnectionReply(origin = origin.toString().trimEnd('/'))
                val name = requireNotNull(label).trim()
                require(name.length in 1..80)
                engine().use { transport ->
                    ServerSites(origin, transport).use { server ->
                        val credential = if (pairing == null) {
                            server.login(requireNotNull(email), requireNotNull(password), name)
                        } else {
                            server.redeem(pairing, name)
                        }
                        return ConnectionReply(session = wire.encodeToString(credential))
                    }
                }
            }
            "refresh", "workspace", "disconnect", "revokeUnstored" -> {
                require(address == null && link == null && email == null && password == null)
                val credential = wire.decodeFromString<NativeSession>(requireNotNull(session))
                engine().use { transport ->
                    ServerSites(instanceOrigin(credential.origin), transport, credential).use { server ->
                        // An exchange can succeed even when a host cannot persist the session.
                        if (operation == "revokeUnstored") {
                            server.disconnect()
                            return ConnectionReply()
                        }
                        NativeProfile(server, root, open).use { profile ->
                            if (workspace != null) return ConnectionReply(record = profile.workspace(workspace, photo))
                            if (operation == "refresh") return ConnectionReply(state = profile.refresh(journal, media, photo, stock))
                            profile.disconnect(localOnly, confirmPending)
                            return ConnectionReply()
                        }
                    }
                }
            }
            else -> return ConnectionReply(error = "invalidRequest")
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (failure: SyncFailure) {
        return ConnectionReply(error = failure.messageKey())
    } catch (_: IllegalArgumentException) {
        return ConnectionReply(error = if (operation == "resolve") "invalidLink" else "invalidRequest")
    }
}
