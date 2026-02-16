package com.now.app.data.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
data class UserStatusDto(
    @SerialName("user_id") val userId: String,
    val text: String,
    val ts: Long,
)

@Serializable
data class BootstrapResponse(
    val version: String,
    @SerialName("ws_url") val wsUrl: String,
    val states: List<UserStatusDto>,
)
