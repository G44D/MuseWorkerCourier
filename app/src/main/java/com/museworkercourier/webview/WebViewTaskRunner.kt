package com.museworkercourier.webview

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import com.museworkercourier.data.ActivityLogger
import com.museworkercourier.data.AppConfig
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import java.util.UUID
import kotlin.coroutines.resume

data class WebViewResult(
    val text: String,
    val outputFilePath: String? = null,
    val tokenUsage: String? = null
)

class AccountLoginExpiredException(
    val accountName: String,
    message: String
) : RuntimeException(message)

class WebViewTaskRunner(private val context: Context) {

    suspend fun checkLoginStatus(slot: Int, accountName: String): Pair<Boolean, String> {
        val appConfig = AppConfig(context)
        val serviceClass = serviceClassForSlot(slot)
            ?: return false to "Slot tidak valid: $slot"

        return try {
            withTimeout(30_000L) {
                executeLoginCheckCall(appConfig, slot, accountName, serviceClass)
            }
        } catch (t: Throwable) {
            false to (t.message ?: t.javaClass.simpleName)
        }
    }

    private fun serviceClassForSlot(slot: Int): Class<*>? = when (slot) {
        1 -> WorkerSlot1Service::class.java
        2 -> WorkerSlot2Service::class.java
        3 -> WorkerSlot3Service::class.java
        4 -> WorkerSlot4Service::class.java
        5 -> WorkerSlot5Service::class.java
        6 -> WorkerSlot6Service::class.java
        7 -> WorkerSlot7Service::class.java
        8 -> WorkerSlot8Service::class.java
        9 -> WorkerSlot9Service::class.java
        10 -> WorkerSlot10Service::class.java
        else -> null
    }

    private suspend fun executeLoginCheckCall(
        appConfig: AppConfig,
        slot: Int,
        accountName: String,
        serviceClass: Class<*>
    ): Pair<Boolean, String> = suspendCancellableCoroutine { cont ->
        val requestId = UUID.randomUUID().toString()
        var isUnbound = false
        var serviceConnection: ServiceConnection? = null

        fun safeUnbind() {
            if (!isUnbound) {
                isUnbound = true
                serviceConnection?.let {
                    try {
                        context.unbindService(it)
                    } catch (_: Throwable) {
                    }
                }
            }
        }

        val replyHandler = object : Handler(Looper.getMainLooper()) {
            override fun handleMessage(msg: Message) {
                if (msg.what == AccountWebViewService.MSG_CHECK_LOGIN_RESULT &&
                    msg.data.getString(AccountWebViewService.KEY_REQUEST_ID) == requestId
                ) {
                    val isLoggedIn = msg.data.getBoolean(AccountWebViewService.KEY_IS_LOGGED_IN, false)
                    val reason = msg.data.getString(AccountWebViewService.KEY_RESULT_OR_ERROR).orEmpty()
                    val tokenUsage = msg.data.getString(AccountWebViewService.KEY_TOKEN_USAGE)
                    val foundActionId = msg.data.getString(AccountWebViewService.KEY_FOUND_ACTION_ID)
                    val tokenReason = msg.data.getString(AccountWebViewService.KEY_TOKEN_REASON)
                    if (!foundActionId.isNullOrBlank()) {
                        appConfig.subscriptionActionId = foundActionId
                    }
                    val newStatus = if (isLoggedIn) AppConfig.STATUS_LOGIN else AppConfig.STATUS_EXPIRED
                    appConfig.setAccountLoginStatus(slot, newStatus)
                    if (isLoggedIn) {
                        val existing = appConfig.getAccountTokenUsage(slot)
                        if (tokenUsage != null || existing == "tidak tersedia") {
                            appConfig.setAccountTokenUsage(slot, tokenUsage ?: "tidak tersedia")
                        }
                        if (tokenUsage == null && !tokenReason.isNullOrBlank()) {
                            ActivityLogger.log("Token '$accountName' gagal diperbarui: $tokenReason")
                        }
                    }
                    safeUnbind()
                    if (cont.isActive) {
                        cont.resume(isLoggedIn to reason)
                    }
                }
            }
        }
        val replyMessenger = Messenger(replyHandler)

        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                val remoteMessenger = Messenger(service)
                val message = Message.obtain(null, AccountWebViewService.MSG_CHECK_LOGIN).apply {
                    replyTo = replyMessenger
                    data = Bundle().apply {
                        putString(AccountWebViewService.KEY_REQUEST_ID, requestId)
                        putString(AccountWebViewService.KEY_CACHED_ACTION_ID, appConfig.subscriptionActionId)
                    }
                }
                try {
                    remoteMessenger.send(message)
                } catch (t: Throwable) {
                    safeUnbind()
                    if (cont.isActive) {
                        cont.resume(false to (t.message ?: "IPC error"))
                    }
                }
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                safeUnbind()
                if (cont.isActive) {
                    cont.resume(false to "WebView service terputus")
                }
            }
        }

        serviceConnection = conn
        cont.invokeOnCancellation { safeUnbind() }

        val intent = Intent(context, serviceClass)
        val bound = context.bindService(intent, conn, Context.BIND_AUTO_CREATE)
        if (!bound) {
            safeUnbind()
            if (cont.isActive) {
                cont.resume(false to "Gagal bind ke ${serviceClass.simpleName}")
            }
        }
    }

    suspend fun runPrompt(
        accountId: String,
        prompt: String,
        inputFilePath: String? = null
    ): Result<WebViewResult> {
        val appConfig = AppConfig(context)
        val account = appConfig.findAccountByName(accountId)
            ?: return Result.failure(IllegalArgumentException("Akun '$accountId' tidak ditemukan di daftar akun."))

        val serviceClass = when (account.slot) {
            1 -> WorkerSlot1Service::class.java
            2 -> WorkerSlot2Service::class.java
            3 -> WorkerSlot3Service::class.java
            4 -> WorkerSlot4Service::class.java
            5 -> WorkerSlot5Service::class.java
            6 -> WorkerSlot6Service::class.java
            7 -> WorkerSlot7Service::class.java
            8 -> WorkerSlot8Service::class.java
            9 -> WorkerSlot9Service::class.java
            10 -> WorkerSlot10Service::class.java
            else -> return Result.failure(IllegalArgumentException("Slot akun tidak valid: ${account.slot}"))
        }

        return try {
            withTimeout(RUNNER_TIMEOUT_MS) {
                executeBoundCall(appConfig, account.slot, account.name, serviceClass, prompt, inputFilePath)
            }
        } catch (t: Throwable) {
            Result.failure(t)
        }
    }

    private suspend fun executeBoundCall(
        appConfig: AppConfig,
        slot: Int,
        accountName: String,
        serviceClass: Class<*>,
        prompt: String,
        inputFilePath: String?
    ): Result<WebViewResult> = suspendCancellableCoroutine { cont ->
        val requestId = UUID.randomUUID().toString()
        var isUnbound = false
        var serviceConnection: ServiceConnection? = null

        fun safeUnbind() {
            if (!isUnbound) {
                isUnbound = true
                serviceConnection?.let {
                    try {
                        context.unbindService(it)
                    } catch (_: Throwable) {
                    }
                }
            }
        }

        val replyHandler = object : Handler(Looper.getMainLooper()) {
            override fun handleMessage(msg: Message) {
                when (msg.what) {
                    AccountWebViewService.MSG_TASK_LOG -> {
                        val respId = msg.data.getString(AccountWebViewService.KEY_REQUEST_ID)
                        if (respId == requestId) {
                            val logMsg = msg.data.getString(AccountWebViewService.KEY_LOG_MESSAGE).orEmpty()
                            if (logMsg.isNotBlank()) {
                                ActivityLogger.log(logMsg)
                            }
                        }
                    }

                    AccountWebViewService.MSG_TASK_RESULT -> {
                        val respId = msg.data.getString(AccountWebViewService.KEY_REQUEST_ID)
                        if (respId == requestId) {
                            val ok = msg.data.getBoolean(AccountWebViewService.KEY_SUCCESS, false)
                            val text = msg.data.getString(AccountWebViewService.KEY_RESULT_OR_ERROR).orEmpty()
                            val outPath = msg.data.getString(AccountWebViewService.KEY_OUTPUT_FILE_PATH)
                            val isLoggedIn = msg.data.getBoolean(AccountWebViewService.KEY_IS_LOGGED_IN, true)
                            val tokenUsage = msg.data.getString(AccountWebViewService.KEY_TOKEN_USAGE)
                            val foundActionId = msg.data.getString(AccountWebViewService.KEY_FOUND_ACTION_ID)
                            val tokenReason = msg.data.getString(AccountWebViewService.KEY_TOKEN_REASON)
                            if (!foundActionId.isNullOrBlank()) {
                                appConfig.subscriptionActionId = foundActionId
                            }
                            val newStatus = if (isLoggedIn) AppConfig.STATUS_LOGIN else AppConfig.STATUS_EXPIRED
                            if (appConfig.setAccountLoginStatus(slot, newStatus)) {
                                ActivityLogger.log("Status login '$accountName' berubah -> $newStatus")
                            }
                            if (ok) {
                                appConfig.setAccountTokenUsage(slot, tokenUsage ?: "tidak tersedia")
                                if (tokenUsage == null && !tokenReason.isNullOrBlank()) {
                                    ActivityLogger.log("Token '$accountName' gagal diperbarui: $tokenReason")
                                }
                            }
                            safeUnbind()
                            if (cont.isActive) {
                                if (ok) {
                                    cont.resume(Result.success(WebViewResult(text, outPath, tokenUsage)))
                                } else if (!isLoggedIn) {
                                    cont.resume(Result.failure(AccountLoginExpiredException(accountName, text)))
                                } else {
                                    cont.resume(Result.failure(RuntimeException(text)))
                                }
                            }
                        }
                    }
                }
            }
        }
        val replyMessenger = Messenger(replyHandler)

        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                val remoteMessenger = Messenger(service)
                val message = Message.obtain(null, AccountWebViewService.MSG_EXECUTE_TASK).apply {
                    replyTo = replyMessenger
                    data = Bundle().apply {
                        putString(AccountWebViewService.KEY_REQUEST_ID, requestId)
                        putString(AccountWebViewService.KEY_PROMPT, prompt)
                        putString(AccountWebViewService.KEY_CACHED_ACTION_ID, appConfig.subscriptionActionId)
                        inputFilePath?.let { putString(AccountWebViewService.KEY_INPUT_FILE_PATH, it) }
                    }
                }
                try {
                    remoteMessenger.send(message)
                } catch (t: Throwable) {
                    safeUnbind()
                    if (cont.isActive) {
                        cont.resume(Result.failure(t))
                    }
                }
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                safeUnbind()
                if (cont.isActive) {
                    cont.resume(Result.failure(RuntimeException("Koneksi ke WebView service terputus.")))
                }
            }
        }

        serviceConnection = conn
        cont.invokeOnCancellation { safeUnbind() }

        val intent = Intent(context, serviceClass)
        val bound = context.bindService(intent, conn, Context.BIND_AUTO_CREATE)
        if (!bound) {
            safeUnbind()
            if (cont.isActive) {
                cont.resume(Result.failure(RuntimeException("Gagal bind ke ${serviceClass.simpleName}")))
            }
        }
    }

    companion object {
        private const val RUNNER_TIMEOUT_MS = 660_000L
    }
}
