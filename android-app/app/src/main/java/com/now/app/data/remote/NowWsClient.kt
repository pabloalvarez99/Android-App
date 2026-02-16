package com.now.app.data.remote

import com.now.app.BuildConfig
import com.now.app.data.local.ClientIdManager
import com.now.app.data.model.PingMessage
import com.now.app.data.model.ServerMessage
import com.now.app.data.model.UpdateMessage
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Cliente WebSocket para el endpoint /ws del Worker.
 *
 * Uso:
 *   wsClient.connect().collect { message -> ... }
 *
 * El Flow falla cuando se pierde la conexión.
 * NowRepository se encarga del backoff y la reconexión.
 */
@Singleton
class NowWsClient @Inject constructor(
    private val okHttpClient: OkHttpClient,
    private val clientIdManager: ClientIdManager,
    private val json: Json,
) {
    private var activeSocket: WebSocket? = null

    /**
     * Abre una conexión WebSocket y emite [ServerMessage] por el Flow.
     * El Flow se completa (o falla) cuando se cierra la conexión.
     */
    fun connect(): Flow<ServerMessage> = callbackFlow {
        val request = Request.Builder()
            .url("${BuildConfig.WS_BASE_URL}/ws")
            .addHeader("X-Client-Id", clientIdManager.getOrCreate())
            .build()

        val ws = okHttpClient.newWebSocket(request, object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                runCatching {
                    json.decodeFromString(ServerMessage.serializer(), text)
                }.onSuccess { msg ->
                    trySend(msg)
                }
                // Mensajes malformados se ignoran silenciosamente
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                close(t)  // Flow falla → Repository reintenta con backoff
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                close()   // Cierre limpio del servidor
            }
        })

        activeSocket = ws

        awaitClose {
            ws.close(1000, "client_closing")
            activeSocket = null
        }
    }

    /**
     * Envía una actualización de estado al servidor.
     * No-op si no hay conexión activa (Repository reintentará al reconectar).
     */
    fun sendUpdate(text: String) {
        val msg = json.encodeToString(UpdateMessage(text = text))
        activeSocket?.send(msg)
    }

    /** Envía ping de keepalive. */
    fun sendPing() {
        val msg = json.encodeToString(PingMessage())
        activeSocket?.send(msg)
    }
}
