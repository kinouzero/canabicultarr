@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package app.canabicultarr.engine

import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.darwin.Darwin

internal actual fun connectionTransport(): HttpClientEngine = Darwin.create {
    configureSession {
        HTTPCookieStorage = null
        HTTPShouldSetCookies = false
        URLCredentialStorage = null
        URLCache = null
    }
}
