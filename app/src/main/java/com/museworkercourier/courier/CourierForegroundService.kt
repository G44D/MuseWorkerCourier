package com.museworkercourier.courier

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.museworkercourier.R
import com.museworkercourier.data.ActivityLogger
import com.museworkercourier.data.AppConfig
import com.museworkercourier.data.TaskHistoryEntry
import com.museworkercourier.telegram.TelegramClient
import com.museworkercourier.ui.MainActivity
import com.museworkercourier.webview.AccountLoginExpiredException
import com.museworkercourier.webview.WebViewResult
import com.museworkercourier.webview.WebViewTaskRunner
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

class CourierForegroundService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val accountQueues = ConcurrentHashMap<String, Channel<CourierTask>>()
    private val activeTaskCount = AtomicInteger(0)

    private lateinit var config: AppConfig
    private lateinit var telegramClient: TelegramClient
    private lateinit var webViewRunner: WebViewTaskRunner
    private lateinit var wakeLock: PowerManager.WakeLock

    private var pollerJob: Job? = null

    override fun onCreate() {
        super.onCreate()
        config = AppConfig(applicationContext)
        telegramClient = TelegramClient()
        webViewRunner = WebViewTaskRunner(applicationContext)

        val powerManager = getSystemService(Context.POWER_SERVICE) as PowerManager
        wakeLock = powerManager.newWakeLock(
            PowerManager.PARTIAL_WAKE_LOCK,
            "MuseWorkerCourier::TaskWakeLock"
        ).apply {
            setReferenceCounted(false)
        }

        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopWorkerAndService()
            return START_NOT_STICKY
        }

        val token = config.botToken
        if (token.isBlank()) {
            ActivityLogger.log("Worker gagal start: Bot Token kosong.")
            config.isWorkerEnabled = false
            stopSelf()
            return START_NOT_STICKY
        }

        startForegroundCompat(buildNotification("Menunggu tugas dari Telegram..."))
        config.isWorkerEnabled = true
        _isRunning.value = true

        val isSystemRestart = intent == null
        val isBootStart = intent?.action == ACTION_BOOT_START

        if (pollerJob?.isActive != true) {
            val accCount = config.getAccounts().size
            when {
                isSystemRestart -> {
                    ActivityLogger.log("Service di-restart otomatis oleh sistem (START_STICKY) | v${getAppVersion()}, $accCount akun")
                    serviceScope.launch {
                        sendTelegramAlert("🔄 MuseWorkerCourier v${getAppVersion()} di-restart otomatis oleh sistem dan kembali aktif polling.")
                    }
                }
                isBootStart -> {
                    ActivityLogger.log("Auto-start setelah boot: Worker v${getAppVersion()} dimulai ($accCount akun, Group ID: ${config.groupChatId})")
                }
                else -> {
                    ActivityLogger.log("Service dimulai: Worker v${getAppVersion()} ($accCount akun, mode paralel per-akun). Group ID: ${config.groupChatId}")
                }
            }
            startPoller()
        }

        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        _isRunning.value = false
        pollerJob?.cancel()
        accountQueues.values.forEach { it.close() }
        accountQueues.clear()
        releaseWakeLockSafely()
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun stopWorkerAndService() {
        ActivityLogger.log("Worker dihentikan oleh pengguna.")
        config.isWorkerEnabled = false
        _isRunning.value = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun startPoller() {
        pollerJob = serviceScope.launch {
            var loggedFirstEmptyPoll = false
            var consecutiveErrors = 0
            while (isActive) {
                val token = config.botToken
                val targetChatId = config.groupChatId
                if (token.isBlank()) {
                    ActivityLogger.log("Bot Token kosong, menghentikan poller.")
                    break
                }

                try {
                    val lastId = config.lastUpdateId
                    val offset = if (lastId > 0L) lastId + 1L else 0L
                    val updates = telegramClient.getUpdates(token, offset)

                    if (consecutiveErrors > 0) {
                        consecutiveErrors = 0
                        ActivityLogger.log("Jaringan kembali normal, lanjut polling.")
                    }

                    if (updates.isEmpty() && !loggedFirstEmptyPoll) {
                        loggedFirstEmptyPoll = true
                        ActivityLogger.log("Polling aktif (offset=$offset, belum ada update baru).")
                    }

                    for (update in updates) {
                        if (update.updateId > config.lastUpdateId) {
                            config.lastUpdateId = update.updateId
                        }

                        val preview = update.text.replace("\n", " ").take(45)
                        val senderInfo = if (update.senderName.isNotBlank()) {
                            " dari=${update.senderName}"
                        } else {
                            ""
                        }
                        ActivityLogger.log(
                            "update diterima: ${update.updateType} (id=${update.updateId}, chat=${update.chatId}$senderInfo, teks='$preview')"
                        )

                        if (update.chatId != targetChatId) {
                            ActivityLogger.log(
                                "Update #${update.updateId} diabaikan: chat=${update.chatId} != target=$targetChatId"
                            )
                            continue
                        }

                        if (update.text.isBlank()) {
                            ActivityLogger.log("Update #${update.updateId} diabaikan: tidak ada teks.")
                            continue
                        }

                        val parsed = TaskParser.parseTask(
                            text = update.text,
                            messageId = update.messageId,
                            chatId = update.chatId,
                            fileId = update.documentFileId,
                            fileName = update.documentFileName,
                            fileSize = update.documentFileSize
                        )
                        if (parsed != null) {
                            val label = if (parsed.isFileTask) "FILETASK" else "TASK"
                            ActivityLogger.log("$label diterima: ${parsed.taskId} -> ${parsed.accountId}")
                            enqueueForAccount(parsed)
                        } else {
                            ActivityLogger.log("Pesan diabaikan (bukan format TASK/FILETASK): '$preview'")
                        }
                    }
                } catch (t: Throwable) {
                    consecutiveErrors++
                    val waitMs = if (consecutiveErrors == 1) 10_000L else 30_000L
                    ActivityLogger.log(
                        "Jaringan/Telegram putus (${t.message ?: t.javaClass.simpleName}) — coba lagi dalam ${waitMs / 1000} detik"
                    )
                    delay(waitMs)
                }
            }
        }
    }

    private suspend fun enqueueForAccount(task: CourierTask) {
        val key = task.accountId.lowercase()
        val channel = accountQueues.computeIfAbsent(key) { accountKey ->
            val ch = Channel<CourierTask>(Channel.UNLIMITED)
            serviceScope.launch {
                for (queuedTask in ch) {
                    processSingleTask(queuedTask)
                }
            }
            ActivityLogger.log("Worker paralel siap untuk $accountKey")
            ch
        }
        channel.send(task)
    }

    private suspend fun processSingleTask(task: CourierTask) {
        val taskStartMs = System.currentTimeMillis()
        val runningCount = activeTaskCount.incrementAndGet()
        acquireWakeLockSafely()
        updateNotification("Memproses $runningCount tugas aktif (${task.accountId})...")
        val promptPreview = task.prompt.replace("\n", " ").take(80)
        val label = if (task.isFileTask) "FILETASK" else "TASK"
        ActivityLogger.log("Mulai $label ${task.taskId} pada ${task.accountId} | Prompt: '$promptPreview'")

        var downloadedInputFile: File? = null
        var outputFileToCleanup: File? = null
        try {
            val token = config.botToken
            if (task.isFileTask && !task.fileId.isNullOrBlank()) {
                if (token.isBlank()) throw IllegalStateException("Bot Token kosong.")
                val inputDir = File(cacheDir, "courier_inputs/${task.taskId}")
                downloadedInputFile = telegramClient.downloadFile(
                    token = token,
                    fileId = task.fileId,
                    destDir = inputDir,
                    fallbackName = task.fileName ?: "input_${task.taskId}"
                )
                ActivityLogger.log(
                    "File input diunduh (${downloadedInputFile.name}, ${downloadedInputFile.length()} bytes)"
                )
            }

            val finalResult = try {
                executeWithOptionalDelegation(task, downloadedInputFile?.absolutePath)
            } catch (expired: AccountLoginExpiredException) {
                throw expired
            } catch (firstErr: Throwable) {
                val errTxt = firstErr.message ?: firstErr.javaClass.simpleName
                ActivityLogger.log("Percobaan ke-1 gagal ($label ${task.taskId}): $errTxt — retry otomatis...")
                executeWithOptionalDelegation(task, downloadedInputFile?.absolutePath)
            }
            val answerPreview = finalResult.text.replace("\n", " ").take(100)
            ActivityLogger.log("Jawaban dibaca (${task.taskId}): '$answerPreview'")

            val outPath = finalResult.outputFilePath
            val outFile = if (!outPath.isNullOrBlank()) File(outPath) else null
            outputFileToCleanup = outFile

            if (token.isNotBlank()) {
                if (outFile != null && outFile.exists() && outFile.length() > 0L) {
                    telegramClient.sendDocument(
                        token = token,
                        chatId = task.chatId,
                        replyToMessageId = task.messageId,
                        file = outFile,
                        caption = TaskParser.formatFileResultCaption(task.taskId, finalResult.text)
                    )
                    ActivityLogger.log(
                        "RESULT_FILE ${task.taskId} terkirim (${outFile.name}, reply_to=${task.messageId})"
                    )
                } else {
                    val replyText = TaskParser.formatResult(task.taskId, finalResult.text)
                    telegramClient.sendMessage(
                        token = token,
                        chatId = task.chatId,
                        replyToMessageId = task.messageId,
                        text = replyText
                    )
                    ActivityLogger.log("RESULT ${task.taskId} terkirim (reply_to=${task.messageId})")
                }
            } else {
                ActivityLogger.log("Gagal kirim RESULT ${task.taskId}: Bot Token kosong.")
            }
            recordHistory(task, true, finalResult.text.replace("\n", " ").take(80), System.currentTimeMillis() - taskStartMs)
        } catch (expired: AccountLoginExpiredException) {
            val errMsg = expired.message ?: "${expired.accountName} logout/expired"
            ActivityLogger.log("Akun logout/expired: $errMsg")
            sendTelegramAlert("⚠️ ${expired.accountName} logout/expired, perlu login ulang.")
            recordHistory(task, false, errMsg, System.currentTimeMillis() - taskStartMs)
            try {
                val token = config.botToken
                if (token.isNotBlank()) {
                    telegramClient.sendMessage(
                        token = token,
                        chatId = task.chatId,
                        replyToMessageId = task.messageId,
                        text = TaskParser.formatResult(task.taskId, "[ERROR] $errMsg")
                    )
                }
            } catch (_: Throwable) {
            }
        } catch (t: Throwable) {
            val errMsg = t.message ?: t.javaClass.simpleName
            ActivityLogger.log("Gagal $label ${task.taskId} setelah retry: $errMsg")
            sendTelegramAlert("❌ Tugas ${task.taskId} (${task.accountId}) gagal setelah retry: $errMsg")
            recordHistory(task, false, errMsg, System.currentTimeMillis() - taskStartMs)
            try {
                val token = config.botToken
                if (token.isNotBlank()) {
                    telegramClient.sendMessage(
                        token = token,
                        chatId = task.chatId,
                        replyToMessageId = task.messageId,
                        text = TaskParser.formatResult(task.taskId, "[ERROR] $errMsg")
                    )
                }
            } catch (_: Throwable) {
            }
        } finally {
            downloadedInputFile?.parentFile?.deleteRecursively()
            outputFileToCleanup?.parentFile?.deleteRecursively()
            val remaining = activeTaskCount.decrementAndGet().coerceAtLeast(0)
            if (remaining == 0) {
                releaseWakeLockSafely()
                updateNotification("Menunggu tugas dari Telegram...")
            } else {
                updateNotification("Memproses $remaining tugas aktif...")
            }
        }
    }

    private suspend fun executeWithOptionalDelegation(
        task: CourierTask,
        inputFilePath: String?
    ): WebViewResult {
        val primaryResult = webViewRunner.runPrompt(task.accountId, task.prompt, inputFilePath)
            .getOrElse { throw it }

        if (task.accountId != "akun_1") {
            return primaryResult
        }

        return when (val delegation = TaskParser.parseDelegation(primaryResult.text)) {
            is DelegationDirective.Kerjakan -> {
                ActivityLogger.log(
                    "Delegasi KERJAKAN: akun_1 -> ${delegation.targetAccount} (TASK ${task.taskId})"
                )
                webViewRunner.runPrompt(delegation.targetAccount, delegation.instruction)
                    .getOrElse { throw it }
            }

            is DelegationDirective.Lanjut -> {
                ActivityLogger.log(
                    "Delegasi LANJUT: ${delegation.firstAccount} -> ${delegation.secondAccount} (TASK ${task.taskId})"
                )
                val firstOutput = webViewRunner.runPrompt(
                    delegation.firstAccount,
                    delegation.initialInstruction
                ).getOrElse { throw it }

                ActivityLogger.log(
                    "Meneruskan output ${delegation.firstAccount} ke ${delegation.secondAccount}..."
                )
                webViewRunner.runPrompt(delegation.secondAccount, firstOutput.text)
                    .getOrElse { throw it }
            }

            null -> primaryResult
        }
    }

    private fun recordHistory(
        task: CourierTask,
        success: Boolean,
        resultSummary: String,
        durationMs: Long
    ) {
        val ts = java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss", java.util.Locale.getDefault())
            .format(java.util.Date())
        config.addTaskHistory(
            TaskHistoryEntry(
                timestamp = ts,
                taskId = task.taskId,
                accountName = task.accountId,
                promptPreview = task.prompt.replace("\n", " ").take(80),
                success = success,
                resultSummary = resultSummary.take(100),
                durationMs = durationMs
            )
        )
        ActivityLogger.log("Riwayat tugas tersimpan (${task.taskId}, ${task.accountId}, ${if (success) "Berhasil" else "Gagal"})")
    }

    private fun sendTelegramAlert(message: String) {
        val token = config.botToken
        val chatId = config.groupChatId
        if (token.isBlank() || chatId.isBlank()) return
        try {
            telegramClient.sendMessage(
                token = token,
                chatId = chatId,
                replyToMessageId = 0L,
                text = message
            )
            ActivityLogger.log("Notifikasi Telegram terkirim: ${message.take(60)}")
        } catch (t: Throwable) {
            ActivityLogger.log("Gagal kirim notifikasi Telegram: ${t.message ?: t.javaClass.simpleName}")
        }
    }

    private fun getAppVersion(): String {
        return try {
            @Suppress("DEPRECATION")
            packageManager.getPackageInfo(packageName, 0).versionName ?: "?"
        } catch (_: Throwable) {
            "?"
        }
    }

    private fun acquireWakeLockSafely() {
        try {
            if (!wakeLock.isHeld) {
                wakeLock.acquire(WAKE_LOCK_TIMEOUT_MS)
            }
        } catch (_: Throwable) {
        }
    }

    private fun releaseWakeLockSafely() {
        try {
            if (wakeLock.isHeld) {
                wakeLock.release()
            }
        } catch (_: Throwable) {
        }
    }

    private fun startForegroundCompat(notification: Notification) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun updateNotification(contentText: String) {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIFICATION_ID, buildNotification(contentText))
    }

    private fun buildNotification(contentText: String): Notification {
        val openAppIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pendingIntent = PendingIntent.getActivity(
            this,
            0,
            openAppIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        return NotificationCompat.Builder(this, getString(R.string.notification_channel_id))
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(contentText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(pendingIntent)
            .build()
    }

    private fun createNotificationChannel() {
        val channel = NotificationChannel(
            getString(R.string.notification_channel_id),
            getString(R.string.notification_channel_name),
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Status background worker MuseWorkerCourier"
        }
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.createNotificationChannel(channel)
    }

    companion object {
        const val ACTION_START = "com.museworkercourier.ACTION_START"
        const val ACTION_BOOT_START = "com.museworkercourier.ACTION_BOOT_START"
        const val ACTION_STOP = "com.museworkercourier.ACTION_STOP"

        private const val NOTIFICATION_ID = 1001
        private const val WAKE_LOCK_TIMEOUT_MS = 12 * 60 * 1000L

        private val _isRunning = MutableStateFlow(false)
        val isRunning: StateFlow<Boolean> = _isRunning.asStateFlow()

        fun startService(context: Context) {
            val intent = Intent(context, CourierForegroundService::class.java).apply {
                action = ACTION_START
            }
            context.startForegroundService(intent)
        }

        fun startServiceFromBoot(context: Context) {
            val intent = Intent(context, CourierForegroundService::class.java).apply {
                action = ACTION_BOOT_START
            }
            context.startForegroundService(intent)
        }

        fun stopService(context: Context) {
            val intent = Intent(context, CourierForegroundService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }
    }
}
