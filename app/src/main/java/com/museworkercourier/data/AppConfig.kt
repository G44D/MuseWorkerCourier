package com.museworkercourier.data

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

data class MuseAccount(
    val slot: Int,
    val name: String,
    val suffix: String
)

data class TaskHistoryEntry(
    val timestamp: String,
    val taskId: String,
    val accountName: String,
    val promptPreview: String,
    val success: Boolean,
    val resultSummary: String,
    val durationMs: Long
)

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

    var subscriptionActionId: String
        get() = plainPrefs.getString(KEY_SUBSCRIPTION_ACTION_ID, "") ?: ""
        set(value) {
            val trimmed = value.trim()
            if (trimmed.isNotEmpty()) {
                plainPrefs.edit().putString(KEY_SUBSCRIPTION_ACTION_ID, trimmed).apply()
            }
        }

    fun getAccounts(): List<MuseAccount> {
        val raw = plainPrefs.getString(KEY_ACCOUNTS_JSON, null)
        if (raw.isNullOrBlank()) {
            val defaults = listOf(
                MuseAccount(1, "akun_1", "akun_1"),
                MuseAccount(2, "akun_2", "akun_2"),
                MuseAccount(3, "akun_3", "akun_3")
            )
            saveAccounts(defaults)
            return defaults
        }
        return try {
            val arr = JSONArray(raw)
            val list = mutableListOf<MuseAccount>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val slot = obj.optInt("slot", 0)
                val name = obj.optString("name", "").trim()
                val suffix = obj.optString("suffix", "akun_$slot").trim()
                if (slot in 1..MAX_ACCOUNTS && name.isNotEmpty()) {
                    list.add(MuseAccount(slot, name, suffix))
                }
            }
            list.sortedBy { it.slot }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun saveAccounts(accounts: List<MuseAccount>) {
        val arr = JSONArray()
        for (acc in accounts) {
            arr.put(
                JSONObject().apply {
                    put("slot", acc.slot)
                    put("name", acc.name)
                    put("suffix", acc.suffix)
                }
            )
        }
        plainPrefs.edit().putString(KEY_ACCOUNTS_JSON, arr.toString()).commit()
    }

    fun addAccount(): Result<MuseAccount> {
        val current = getAccounts().toMutableList()
        if (current.size >= MAX_ACCOUNTS) {
            return Result.failure(IllegalStateException("Maksimal $MAX_ACCOUNTS akun sudah tercapai."))
        }
        val usedSlots = current.map { it.slot }.toSet()
        val freeSlot = (1..MAX_ACCOUNTS).firstOrNull { it !in usedSlots }
            ?: return Result.failure(IllegalStateException("Tidak ada slot akun tersisa."))

        val usedNames = current.map { it.name.lowercase() }.toSet()
        var candidateName = "akun_$freeSlot"
        var num = freeSlot
        while (candidateName.lowercase() in usedNames) {
            num++
            candidateName = "akun_$num"
        }

        val newAcc = MuseAccount(slot = freeSlot, name = candidateName, suffix = "akun_$freeSlot")
        current.add(newAcc)
        saveAccounts(current.sortedBy { it.slot })
        return Result.success(newAcc)
    }

    fun renameAccount(slot: Int, newNameRaw: String): Result<Pair<String, String>> {
        val newName = newNameRaw.trim()
        if (newName.isEmpty()) {
            return Result.failure(IllegalArgumentException("Nama akun tidak boleh kosong."))
        }
        if (newName.any { it.isWhitespace() }) {
            return Result.failure(IllegalArgumentException("Nama akun tidak boleh mengandung spasi."))
        }
        val current = getAccounts().toMutableList()
        val idx = current.indexOfFirst { it.slot == slot }
        if (idx < 0) {
            return Result.failure(IllegalArgumentException("Slot akun tidak ditemukan."))
        }
        if (current.any { it.slot != slot && it.name.equals(newName, ignoreCase = true) }) {
            return Result.failure(IllegalArgumentException("Nama '$newName' sudah dipakai akun lain."))
        }
        val oldName = current[idx].name
        current[idx] = current[idx].copy(name = newName)
        saveAccounts(current)
        return Result.success(oldName to newName)
    }

    fun deleteAccount(slot: Int): Result<MuseAccount> {
        val current = getAccounts().toMutableList()
        val idx = current.indexOfFirst { it.slot == slot }
        if (idx < 0) {
            return Result.failure(IllegalArgumentException("Slot akun tidak ditemukan."))
        }
        val removed = current.removeAt(idx)
        saveAccounts(current)
        plainPrefs.edit()
            .remove("$KEY_LOGIN_STATUS_PREFIX$slot")
            .remove("$KEY_TOKEN_USAGE_PREFIX$slot")
            .apply()
        wipeAccountWebViewData(removed.suffix)
        return Result.success(removed)
    }

    fun getAccountTokenUsage(slot: Int): String {
        return plainPrefs.getString("$KEY_TOKEN_USAGE_PREFIX$slot", "-") ?: "-"
    }

    fun setAccountTokenUsage(slot: Int, usage: String) {
        val cleaned = usage.trim().ifBlank { "tidak tersedia" }
        plainPrefs.edit().putString("$KEY_TOKEN_USAGE_PREFIX$slot", cleaned).apply()
        ActivityLogger.notifyAccountStatusChanged()
    }

    fun getTaskHistory(): List<TaskHistoryEntry> {
        val raw = plainPrefs.getString(KEY_TASK_HISTORY_JSON, null) ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            val list = ArrayList<TaskHistoryEntry>(arr.length())
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                list.add(
                    TaskHistoryEntry(
                        timestamp = obj.optString("ts", ""),
                        taskId = obj.optString("id", ""),
                        accountName = obj.optString("acc", ""),
                        promptPreview = obj.optString("prompt", ""),
                        success = obj.optBoolean("ok", false),
                        resultSummary = obj.optString("res", ""),
                        durationMs = obj.optLong("dur", 0L)
                    )
                )
            }
            list
        } catch (_: Throwable) {
            emptyList()
        }
    }

    fun addTaskHistory(entry: TaskHistoryEntry) {
        val current = getTaskHistory().toMutableList()
        current.add(0, entry)
        if (current.size > MAX_HISTORY_ENTRIES) {
            current.subList(MAX_HISTORY_ENTRIES, current.size).clear()
        }
        val arr = JSONArray()
        for (item in current) {
            arr.put(
                JSONObject().apply {
                    put("ts", item.timestamp)
                    put("id", item.taskId)
                    put("acc", item.accountName)
                    put("prompt", item.promptPreview)
                    put("ok", item.success)
                    put("res", item.resultSummary)
                    put("dur", item.durationMs)
                }
            )
        }
        plainPrefs.edit().putString(KEY_TASK_HISTORY_JSON, arr.toString()).apply()
    }

    fun clearTaskHistory() {
        plainPrefs.edit().remove(KEY_TASK_HISTORY_JSON).apply()
    }

    fun getAccountLoginStatus(slot: Int): String {
        return plainPrefs.getString("$KEY_LOGIN_STATUS_PREFIX$slot", STATUS_UNKNOWN) ?: STATUS_UNKNOWN
    }

    fun setAccountLoginStatus(slot: Int, status: String): Boolean {
        val prev = getAccountLoginStatus(slot)
        if (prev == status) return false
        plainPrefs.edit().putString("$KEY_LOGIN_STATUS_PREFIX$slot", status).apply()
        ActivityLogger.notifyAccountStatusChanged()
        return true
    }

    fun findAccountByName(accountId: String): MuseAccount? {
        val target = accountId.trim()
        return getAccounts().firstOrNull { it.name.equals(target, ignoreCase = true) }
    }

    private fun wipeAccountWebViewData(suffix: String) {
        try {
            val dataDir = File(appContext.applicationInfo.dataDir)
            File(dataDir, "app_webview_$suffix").deleteRecursively()
            File(appContext.cacheDir, "WebView_$suffix").deleteRecursively()
        } catch (_: Throwable) {
        }
    }

    companion object {
        const val MAX_ACCOUNTS = 10
        const val MAX_HISTORY_ENTRIES = 200
        const val DEFAULT_GROUP_CHAT_ID = "-5597488706"
        const val STATUS_LOGIN = "LOGIN"
        const val STATUS_EXPIRED = "EXPIRED"
        const val STATUS_UNKNOWN = "UNKNOWN"

        private const val PLAIN_PREFS_NAME = "muse_worker_plain_prefs"
        private const val ENCRYPTED_PREFS_NAME = "muse_worker_secure_prefs"
        private const val KEY_BOT_TOKEN = "worker_bot_token"
        private const val KEY_GROUP_CHAT_ID = "group_chat_id"
        private const val KEY_LAST_UPDATE_ID = "last_update_id"
        private const val KEY_WORKER_ENABLED = "worker_enabled"
        private const val KEY_ACCOUNTS_JSON = "muse_accounts_json"
        private const val KEY_LOGIN_STATUS_PREFIX = "account_login_status_"
        private const val KEY_TOKEN_USAGE_PREFIX = "account_token_usage_"
        private const val KEY_TASK_HISTORY_JSON = "task_history_json"
        private const val KEY_SUBSCRIPTION_ACTION_ID = "subscription_action_id"
    }
}
