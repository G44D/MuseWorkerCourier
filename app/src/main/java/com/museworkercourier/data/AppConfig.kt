package com.museworkercourier.data

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey

class AppConfig(context: Context) {

    private val appContext = context.applicationContext

    private val plainPrefs: SharedPreferences =
        appContext.getSharedPreferences(PLAIN_PREFS_NAME, Context.MODE_PRIVATE)

    private val encryptedPrefs: SharedPreferences by lazy {
        val masterKey = MasterKey.Builder(appContext)
            .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
            .build()

        EncryptedSharedPreferences.create(
            appContext,
            ENCRYPTED_PREFS_NAME,
            masterKey,
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    }

    var botToken: String
        get() = encryptedPrefs.getString(KEY_BOT_TOKEN, "") ?: ""
        set(value) {
            val trimmed = value.trim()
            val previous = botToken
            encryptedPrefs.edit().putString(KEY_BOT_TOKEN, trimmed).apply()
            if (trimmed != previous) {
                lastUpdateId = 0L
            }
        }

    var groupChatId: String
        get() = plainPrefs.getString(KEY_GROUP_CHAT_ID, DEFAULT_GROUP_CHAT_ID)
            ?.ifBlank { DEFAULT_GROUP_CHAT_ID }
            ?: DEFAULT_GROUP_CHAT_ID
        set(value) {
            val cleaned = value.trim().ifBlank { DEFAULT_GROUP_CHAT_ID }
            plainPrefs.edit().putString(KEY_GROUP_CHAT_ID, cleaned).apply()
        }

    var lastUpdateId: Long
        get() = plainPrefs.getLong(KEY_LAST_UPDATE_ID, 0L)
        set(value) {
            plainPrefs.edit().putLong(KEY_LAST_UPDATE_ID, value).apply()
        }

    var isWorkerEnabled: Boolean
        get() = plainPrefs.getBoolean(KEY_WORKER_ENABLED, false)
        set(value) {
            plainPrefs.edit().putBoolean(KEY_WORKER_ENABLED, value).apply()
        }

    companion object {
        const val DEFAULT_GROUP_CHAT_ID = "-5597488706"
        private const val PLAIN_PREFS_NAME = "muse_worker_plain_prefs"
        private const val ENCRYPTED_PREFS_NAME = "muse_worker_secure_prefs"
        private const val KEY_BOT_TOKEN = "worker_bot_token"
        private const val KEY_GROUP_CHAT_ID = "group_chat_id"
        private const val KEY_LAST_UPDATE_ID = "last_update_id"
        private const val KEY_WORKER_ENABLED = "worker_enabled"
    }
}
