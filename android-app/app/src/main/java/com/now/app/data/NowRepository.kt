package com.now.app.data

import com.now.app.data.local.ClientIdManager
import com.now.app.data.model.ServerMessage
import com.now.app.data.model.UserStatusDto
import com.now.app.data.remote.NowApiService
import com.now.app.data.remote.NowWsClient
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.update
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.math.min
import kotlin.random.Random

/**
 * Fuente única de verdad para la UI.
 *
 * Gestiona:
 * - Bootstrap REST (carga inicial rápida)
 * - Conexión WebSocket con reconexión automática
 * - Backoff exponencial con jitter (1s → 30s)
 * - Merge de StateUpdate en el estado en memoria
 */
@Singleton
class NowRepository @Inject constructor(
    private val wsClient:      NowWsClient,
    private val apiService:    NowApiService,
    private val clientIdManager: ClientIdManager,
) {
    private val _states = MutableStateFlow<List<UserStatusDto>>(emptyList())

    /** Lista en tiempo real de todos los estados. Expuesto a la UI. */
    val states = _states.asStateFlow()

    /**
     * Flow infinito que mantiene la conexión WS activa.
     * Debe colectarse en viewModelScope. Nunca termina ni lanza excepciones.
     *
     * Ciclo de vida por iteración:
     *   1. GET /bootstrap (actualiza UI con estado fresco)
     *   2. Abrir WS
     *   3. Colectar mensajes hasta que la conexión falle
     *   4. Esperar con backoff exponencial + jitter
     *   5. Repetir
     */
    val connectionFlow: Flow<Unit> = flow {
        var retryDelay = INITIAL_RETRY_MS

        while (true) {
            try {
                // Bootstrap REST — actualiza estado antes de abrir el WS
                runCatching {
                    val bootstrap = apiService.bootstrap(clientIdManager.getOrCreate())
                    _states.value = bootstrap.states
                }
                // Abrir WS y colectar mensajes hasta que falle la conexión
                wsClient.connect().collect { msg ->
                    retryDelay = INITIAL_RETRY_MS  // Reset backoff al recibir mensajes OK
                    when (msg) {
                        is ServerMessage.Snapshot    -> _states.value = msg.states
                        is ServerMessage.StateUpdate -> _states.update { list ->
                            val idx = list.indexOfFirst { it.userId == msg.userId }
                            val dto = UserStatusDto(msg.userId, msg.text, msg.ts)
                            if (idx >= 0) {
                                list.toMutableList().also { it[idx] = dto }
                            } else {
                                list + dto
                            }
                        }
                        is ServerMessage.Pong        -> Unit  // Ignorar
                        is ServerMessage.Error       -> Unit  // Log en producción: Timber.w(...)
                    }
                }
            } catch (_: Exception) {
                // Conexión perdida — esperar con backoff exponencial + jitter
                val jitter = Random.nextLong(0L, retryDelay / 2)
                delay(retryDelay + jitter)
                retryDelay = min(retryDelay * 2, MAX_RETRY_MS)
            }
        }
    }

    /** Envía una actualización de estado al servidor via WebSocket. */
    fun sendUpdate(text: String) = wsClient.sendUpdate(text)

    companion object {
        private const val INITIAL_RETRY_MS = 1_000L
        private const val MAX_RETRY_MS     = 30_000L
    }
}
