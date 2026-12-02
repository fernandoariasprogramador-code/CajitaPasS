package com.cajitapaas.core

import android.content.Context
import android.content.SharedPreferences
import android.os.Build
import android.util.Log
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKeys

/**
 * Proveedor centralizado de almacenamiento cifrado respaldado por Android Keystore
 * (`EncryptedSharedPreferences` AES256-SIV para claves y AES256-GCM para valores).
 *
 * Migra de forma transparente y sin pérdida de datos las preferencias previas de
 * `cps_admin_prefs` (tokens, hash admin, `db_custom_pass`, tokens Cloudflare, proyectos)
 * y elimina el archivo en texto plano tras confirmar la escritura cifrada.
 */
object SecurePrefsManager {
    private const val TAG = "SecurePrefsManager"
    private const val LEGACY_PREFS_NAME = "cps_admin_prefs"
    private const val ENCRYPTED_PREFS_NAME = "cps_admin_prefs_encrypted"
    private const val MIGRATION_FLAG_KEY = "_cps_keystore_migrated_v1"

    @Volatile
    private var cachedPrefs: SharedPreferences? = null

    @Synchronized
    fun getPrefs(context: Context): SharedPreferences {
        cachedPrefs?.let { return it }

        val appContext = context.applicationContext
        val masterKeyAlias = MasterKeys.getOrCreate(MasterKeys.AES256_GCM_SPEC)
        val encrypted = EncryptedSharedPreferences.create(
            ENCRYPTED_PREFS_NAME,
            masterKeyAlias,
            appContext,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )

        migrateLegacyPrefsIfNeeded(appContext, encrypted)
        cachedPrefs = encrypted
        return encrypted
    }

    private fun migrateLegacyPrefsIfNeeded(appContext: Context, encrypted: SharedPreferences) {
        if (encrypted.getBoolean(MIGRATION_FLAG_KEY, false)) {
            return
        }

        val legacy = appContext.getSharedPreferences(LEGACY_PREFS_NAME, Context.MODE_PRIVATE)
        val legacyAll = runCatching { legacy.all }.getOrDefault(emptyMap())

        if (legacyAll.isNotEmpty()) {
            val editor = encrypted.edit()
            for ((key, value) in legacyAll) {
                if (key == MIGRATION_FLAG_KEY) continue
                when (value) {
                    is Boolean -> editor.putBoolean(key, value)
                    is Int -> editor.putInt(key, value)
                    is Long -> editor.putLong(key, value)
                    is Float -> editor.putFloat(key, value)
                    is String -> editor.putString(key, value)
                    is Set<*> -> {
                        @Suppress("UNCHECKED_CAST")
                        val stringSet = value.filterIsInstance<String>().toSet()
                        editor.putStringSet(key, stringSet)
                    }
                }
            }
            editor.putBoolean(MIGRATION_FLAG_KEY, true)
            val committed = editor.commit()
            if (committed) {
                runCatching { legacy.edit().clear().commit() }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                    runCatching { appContext.deleteSharedPreferences(LEGACY_PREFS_NAME) }
                }
                Log.i(TAG, "Preferencias migradas a EncryptedSharedPreferences (${legacyAll.size} claves).")
            }
        } else {
            encrypted.edit().putBoolean(MIGRATION_FLAG_KEY, true).apply()
        }
    }
}
