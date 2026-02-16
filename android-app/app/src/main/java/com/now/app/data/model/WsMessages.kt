package com.now.app.data.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

// ── Servidor → Cliente ────────────────────────────────────────────

@Serializable
sealed class ServerMessage {
    @Serializable
    @SerialName("snapshot")
    data class Snapshot(val states: List<UserStatusDto>) : ServerMessage()

    @Serializable
    @SerialName("state_update")
    data class StateUpdate(
        @SerialName("user_id") val userId: String,
        val text: String,
        val ts: Long,
    ) : ServerMessage()

    @Serializable
    @SerialName("pong")
    data object Pong : ServerMessage()

    @Serializable
    @SerialName("error")
    data class Error(val code: Int, val msg: String) : ServerMessage()
}

// ── Cliente → Servidor ────────────────────────────────────────────

@Serializable
data class UpdateMessage(
    val type: String = "update",
    val text: String,
)

@Serializable
data class PingMessage(
    val type: String = "ping",
)
