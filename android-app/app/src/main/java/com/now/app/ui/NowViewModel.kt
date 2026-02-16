package com.now.app.ui

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.now.app.data.NowRepository
import com.now.app.data.model.UserStatusDto
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltViewModel
class NowViewModel @Inject constructor(
    private val repository: NowRepository,
) : ViewModel() {

    /**
     * Lista en tiempo real de todos los estados de usuarios.
     * WhileSubscribed(5000): cancela el upstream si no hay observers
     * durante 5s (evita reconexiones en rotaciones de pantalla).
     */
    val states: StateFlow<List<UserStatusDto>> = repository.states.stateIn(
        scope        = viewModelScope,
        started      = SharingStarted.WhileSubscribed(5_000),
        initialValue = emptyList(),
    )

    init {
        // Iniciar y mantener la conexión WS mientras el ViewModel esté activo.
        viewModelScope.launch {
            repository.connectionFlow.collect {}
        }
    }

    /**
     * Envía actualización de estado del usuario.
     * Valida en cliente antes de enviar (evita round-trips innecesarios).
     */
    fun updateStatus(text: String) {
        val trimmed = text.trim()
        if (trimmed.isBlank() || trimmed.length > 140) return
        repository.sendUpdate(trimmed)
    }
}
