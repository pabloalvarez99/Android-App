package com.now.app.data.remote

import com.now.app.data.model.BootstrapResponse
import com.now.app.data.model.UserStatusDto
import retrofit2.http.GET
import retrofit2.http.Header
import retrofit2.http.Path

interface NowApiService {

    /**
     * Obtiene snapshot del estado completo y metadatos del servidor.
     * Llamar antes de abrir el WebSocket para mostrar estado inicial rápido.
     */
    @GET("bootstrap")
    suspend fun bootstrap(
        @Header("X-Client-Id") clientId: String,
    ): BootstrapResponse

    /**
     * Estado puntual de un usuario específico (opcional).
     */
    @GET("state/{user_id}")
    suspend fun getUserState(
        @Header("X-Client-Id") clientId: String,
        @Path("user_id") userId: String,
    ): UserStatusDto
}
