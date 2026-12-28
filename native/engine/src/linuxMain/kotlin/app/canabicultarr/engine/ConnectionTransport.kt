package app.canabicultarr.engine

import io.ktor.client.engine.HttpClientEngine
import io.ktor.client.engine.curl.Curl

internal actual fun connectionTransport(): HttpClientEngine = Curl.create()
