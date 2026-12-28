package app.canabicultarr.engine

import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.winhttp.WinHttp

internal actual fun connectionTransport(): HttpClientEngine = WinHttp.create()
