package com.now.app.data.local

import android.content.Context
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import dagger.hilt.android.qualifiers.ApplicationContext
import java.util.UUID
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Gestiona la identidad anónima persistente del usuario.
 *
 * Decisión de diseño: UUID v4 persistente.
 * Justificación: 122 bits de entropía → imposible colisión en el free tier.
 * No requiere servidor de auth. Almacenado con AES-256-GCM via Android Keystore.
 */
@Singleton
class ClientIdManager @Inject constructor(
    @ApplicationContext private val context: Context,
) {
    private val prefs by lazy {
        val masterKey = MasterKey.Builder(context)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()
        EncryptedSharedPreferences.create(
            context,
            "now_secure_prefs",
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM,
        )
    }

    /** Devuelve el UUID existente o genera uno nuevo y lo persiste. */
    fun getOrCreate(): String =
        prefs.getString(KEY, null)
            ?: UUID.randomUUID().toString().also {
                prefs.edit().putString(KEY, it).apply()
            }

    companion object {
        private const val KEY = "client_id"
    }
}
