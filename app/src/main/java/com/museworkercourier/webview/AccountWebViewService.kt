package com.museworkercourier.webview

import android.app.Service
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.os.SystemClock
import android.util.Base64
import android.view.MotionEvent
import android.webkit.CookieManager
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import org.json.JSONTokener
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

abstract class AccountWebViewService(private val accountId: String) : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var webView: WebView
    private lateinit var messenger: Messenger

    private val downloadHttpClient = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    @Volatile
    private var pendingUploadFile: File? = null

    @Volatile
    private var fileChooserConsumed = false

    @Volatile
    private var capturedDownload: CapturedDownload? = null

    @Volatile
    private var activeReplyTo: Messenger? = null

    @Volatile
    private var activeRequestId: String = ""

    private fun sendLog(message: String) {
        val replyTo = activeReplyTo ?: return
        val reqId = activeRequestId
        if (reqId.isBlank()) return
        val msg = Message.obtain(null, MSG_TASK_LOG).apply {
            data = Bundle().apply {
                putString(KEY_REQUEST_ID, reqId)
                putString(KEY_LOG_MESSAGE, "[$accountId] $message")
            }
        }
        try {
            replyTo.send(msg)
        } catch (_: Throwable) {
        }
    }

    private fun dispatchTouchTap(cssX: Double, cssY: Double) {
        val density = resources.displayMetrics.density.coerceAtLeast(1f)
        val viewX = (cssX * density).toFloat().coerceIn(1f, 1079f)
        val viewY = (cssY * density).toFloat().coerceIn(1f, 1919f)
        val downTime = SystemClock.uptimeMillis()
        val downEvent = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, viewX, viewY, 0)
        val upEvent = MotionEvent.obtain(downTime, downTime + 45L, MotionEvent.ACTION_UP, viewX, viewY, 0)
        webView.dispatchTouchEvent(downEvent)
        webView.dispatchTouchEvent(upEvent)
        downEvent.recycle()
        upEvent.recycle()
    }

    private data class CapturedDownload(
        val url: String,
        val userAgent: String,
        val contentDisposition: String,
        val mimeType: String
    )

    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                WebView.setDataDirectorySuffix(accountId)
            } catch (_: IllegalStateException) {
                // Already initialized in this process
            }
        }

        webView = WebView(applicationContext).apply {
            WebViewConfigurator.configure(this)
            webViewClient = object : WebViewClient() {
                override fun onReceivedError(
                    view: WebView?,
                    request: WebResourceRequest?,
                    error: WebResourceError?
                ) {
                    super.onReceivedError(view, request, error)
                }
            }
            webChromeClient = object : WebChromeClient() {
                override fun onShowFileChooser(
                    webView: WebView?,
                    filePathCallback: ValueCallback<Array<Uri>>?,
                    fileChooserParams: FileChooserParams?
                ): Boolean {
                    val accept = fileChooserParams?.acceptTypes?.joinToString(",").orEmpty()
                    sendLog("onShowFileChooser dipanggil (accept='$accept')")
                    val file = pendingUploadFile
                    pendingUploadFile = null
                    if (file != null && file.exists()) {
                        fileChooserConsumed = true
                        filePathCallback?.onReceiveValue(arrayOf(Uri.fromFile(file)))
                        sendLog("File dipilih ke WebView: ${file.name}")
                    } else {
                        sendLog("onShowFileChooser: tidak ada pendingUploadFile")
                        filePathCallback?.onReceiveValue(null)
                    }
                    return true
                }
            }
            setDownloadListener { url, userAgent, contentDisposition, mimetype, _ ->
                if (!url.isNullOrBlank()) {
                    capturedDownload = CapturedDownload(
                        url = url,
                        userAgent = userAgent.orEmpty(),
                        contentDisposition = contentDisposition.orEmpty(),
                        mimeType = mimetype.orEmpty()
                    )
                }
            }
            measure(
                android.view.View.MeasureSpec.makeMeasureSpec(1080, android.view.View.MeasureSpec.EXACTLY),
                android.view.View.MeasureSpec.makeMeasureSpec(1920, android.view.View.MeasureSpec.EXACTLY)
            )
            layout(0, 0, 1080, 1920)
            onPause()
        }

        messenger = Messenger(IncomingHandler(Looper.getMainLooper()))
    }

    override fun onBind(intent: Intent?): IBinder = messenger.binder

    override fun onDestroy() {
        serviceScope.cancel()
        try {
            webView.loadUrl("about:blank")
            webView.stopLoading()
            webView.destroy()
        } catch (_: Throwable) {
        }
        super.onDestroy()
    }

    private inner class IncomingHandler(looper: Looper) : Handler(looper) {
        override fun handleMessage(msg: Message) {
            when (msg.what) {
                MSG_CHECK_LOGIN -> {
                    val replyTo = msg.replyTo ?: return
                    val requestId = msg.data.getString(KEY_REQUEST_ID).orEmpty()
                    val cachedActionId = msg.data.getString(KEY_CACHED_ACTION_ID).orEmpty()
                    serviceScope.launch {
                        activeReplyTo = replyTo
                        activeRequestId = requestId
                        val checkRes = checkLoginStateOnMuse(cachedActionId)
                        activeReplyTo = null
                        activeRequestId = ""
                        val replyMsg = Message.obtain(null, MSG_CHECK_LOGIN_RESULT).apply {
                            data = Bundle().apply {
                                putString(KEY_REQUEST_ID, requestId)
                                putBoolean(KEY_IS_LOGGED_IN, checkRes.isLoggedIn)
                                putString(KEY_RESULT_OR_ERROR, checkRes.reason)
                                checkRes.tokenUsage?.let { putString(KEY_TOKEN_USAGE, it) }
                                checkRes.foundActionId?.let { putString(KEY_FOUND_ACTION_ID, it) }
                                checkRes.tokenReason?.let { putString(KEY_TOKEN_REASON, it) }
                            }
                        }
                        try {
                            replyTo.send(replyMsg)
                        } catch (_: Throwable) {
                        }
                    }
                }

                MSG_EXECUTE_TASK -> {
                    val replyTo = msg.replyTo ?: return
                    val prompt = msg.data.getString(KEY_PROMPT).orEmpty()
                    val requestId = msg.data.getString(KEY_REQUEST_ID).orEmpty()
                    val inputFilePath = msg.data.getString(KEY_INPUT_FILE_PATH)
                    val cachedActionId = msg.data.getString(KEY_CACHED_ACTION_ID).orEmpty()

                    serviceScope.launch {
                        activeReplyTo = replyTo
                        activeRequestId = requestId
                        val execResult = executePromptOnMuse(prompt, inputFilePath, cachedActionId)
                        activeReplyTo = null
                        activeRequestId = ""
                        val replyMsg = Message.obtain(null, MSG_TASK_RESULT).apply {
                            data = Bundle().apply {
                                putString(KEY_REQUEST_ID, requestId)
                                putBoolean(KEY_SUCCESS, execResult.success)
                                putString(KEY_RESULT_OR_ERROR, execResult.textOrError)
                                putBoolean(KEY_IS_LOGGED_IN, execResult.isLoggedIn)
                                execResult.tokenUsage?.let { putString(KEY_TOKEN_USAGE, it) }
                                execResult.foundActionId?.let { putString(KEY_FOUND_ACTION_ID, it) }
                                execResult.tokenReason?.let { putString(KEY_TOKEN_REASON, it) }
                                execResult.outputFilePath?.let { putString(KEY_OUTPUT_FILE_PATH, it) }
                            }
                        }
                        try {
                            replyTo.send(replyMsg)
                        } catch (_: Throwable) {
                        }
                    }
                }

                else -> super.handleMessage(msg)
            }
        }
    }

    private fun cleanAnswerText(raw: String, prompt: String): String {
        var t = raw.replace(Regex("""\s+"""), " ").trim()
        val p = prompt.replace(Regex("""\s+"""), " ").trim()
        if (p.length >= 2) {
            val escaped = Regex.escape(p)
            t = t.replace(Regex("""(?i)(?:^|\s)(?:Pesan\s+pengguna|Anda|You|User)\s*:\s*$escaped"""), " ").trim()
            if (t.startsWith(p)) {
                t = t.removePrefix(p).trim()
            }
            val tailIdx = t.lastIndexOf(p)
            if (tailIdx > 0 && tailIdx >= t.length - p.length - 24) {
                val prefix = t.substring(0, tailIdx)
                    .replace(Regex("""(?i)(?:Pesan\s+pengguna|Anda|You|User)\s*:\s*$"""), "")
                    .trim()
                if (prefix.isNotEmpty()) t = prefix
            }
        }
        t = t.replace(Regex("""(?i)(?:^|\s)(?:Pesan\s+pengguna|Pesan\s+asisten|Assistant|User|Muse|Boone|Anda|You)\s*:\s*"""), " ").trim()
        t = t.replace(
            Regex("""(?i)(?:^|\s)(?:\d{1,2}\s+(?:Jan|Feb|Mar|Apr|Mei|May|Jun|Jul|Agu|Aug|Sep|Okt|Oct|Nov|Des|Dec)(?:\s+\d{4})?(?:\s+\d{1,2}[:.]\d{2})?|\d{1,2}[:.]\d{2}(?:\s*(?:AM|PM))?)(?=\s|$)"""),
            " "
        ).trim()
        t = t.replace(Regex("""\s{2,}"""), " ").trim()
        return t.ifBlank { raw.trim() }
    }

    private data class TokenFetchResult(
        val usage: String?,
        val reason: String,
        val foundActionId: String? = null
    )

    private suspend fun fetchTokenUsageOnce(cachedActionId: String): TokenFetchResult {
        return try {
            val varName = "__courierSubUsage_${System.currentTimeMillis()}"
            evaluateJsRaw(MuseJsBridge.buildFetchSubscriptionActionToWindowJs(varName, cachedActionId))
            val deadline = System.currentTimeMillis() + 20_000L
            while (System.currentTimeMillis() < deadline) {
                val res = evaluateJsString("window['$varName'] || ''")
                if (res.startsWith("OK_JSON:")) {
                    val obj = try {
                        JSONObject(res.removePrefix("OK_JSON:"))
                    } catch (_: Throwable) {
                        JSONObject()
                    }
                    val display = obj.optString("display", "").trim()
                    val hasPct = obj.optBoolean("hasPct", false)
                    val snippet = obj.optString("snippet", "").trim()
                    val actionId = obj.optString("actionId", "").trim().ifBlank { null }
                    if (!hasPct && snippet.isNotBlank()) {
                        sendLog("Diagnostik token ($accountId, persen tidak ketemu): $snippet")
                    }
                    return if (display.isNotBlank()) {
                        TokenFetchResult(display, "ok", actionId)
                    } else {
                        TokenFetchResult(null, "empty_value", actionId)
                    }
                }
                if (res.startsWith("OK:")) {
                    val value = res.removePrefix("OK:").trim()
                    return if (value.isNotBlank()) TokenFetchResult(value, "ok") else TokenFetchResult(null, "empty_value")
                }
                if (res.startsWith("NONE_JSON:")) {
                    val obj = try {
                        JSONObject(res.removePrefix("NONE_JSON:"))
                    } catch (_: Throwable) {
                        JSONObject()
                    }
                    val reason = obj.optString("reason", "empty_parse").ifBlank { "empty_parse" }
                    val snippet = obj.optString("snippet", "").trim()
                    if (snippet.isNotBlank()) {
                        sendLog("Diagnostik token ($accountId, $reason): $snippet")
                    }
                    return TokenFetchResult(null, reason)
                }
                if (res.startsWith("NONE:")) {
                    return TokenFetchResult(null, res.removePrefix("NONE:").ifBlank { "unknown" })
                }
                delay(250L)
            }
            TokenFetchResult(null, "timeout_20s")
        } catch (t: Throwable) {
            TokenFetchResult(null, "exception:${t.message ?: t.javaClass.simpleName}")
        }
    }

    private suspend fun fetchTokenUsageViaServerAction(cachedActionId: String): TokenFetchResult {
        val first = fetchTokenUsageOnce(cachedActionId)
        if (first.usage != null) return first
        sendLog("Pemakaian token ($accountId) percobaan 1 gagal (alasan: ${first.reason}), coba ulang dalam 5 detik...")
        delay(5_000L)
        return fetchTokenUsageOnce("")
    }

    private data class LoginCheckResult(
        val isLoggedIn: Boolean,
        val reason: String,
        val tokenUsage: String? = null,
        val foundActionId: String? = null,
        val tokenReason: String? = null
    )

    private suspend fun checkLoginStateOnMuse(cachedActionId: String): LoginCheckResult {
        return withContext(Dispatchers.Main.immediate) {
            try {
                webView.onResume()
                webView.resumeTimers()
                webView.loadUrl(MuseJsBridge.MUSE_URL)

                val deadline = System.currentTimeMillis() + LOGIN_CHECK_TIMEOUT_MS
                var lastReason = "halaman belum termuat"
                while (System.currentTimeMillis() < deadline) {
                    val raw = evaluateJsString(MuseJsBridge.CHECK_LOGIN_STATE_JS)
                    if (raw.isNotBlank()) {
                        val obj = try {
                            JSONObject(raw)
                        } catch (_: Throwable) {
                            JSONObject()
                        }
                        val status = obj.optString("status", "LOADING")
                        val reason = obj.optString("reason", "")
                        if (reason.isNotBlank()) lastReason = reason
                        if (status == "LOGIN") {
                            delay(1000L)
                            val tokenRes = fetchTokenUsageViaServerAction(cachedActionId)
                            if (tokenRes.usage != null) {
                                sendLog("Pemakaian token ($accountId): ${tokenRes.usage}")
                            } else {
                                sendLog("Pemakaian token ($accountId): tidak tersedia (alasan: ${tokenRes.reason})")
                            }
                            return@withContext LoginCheckResult(
                                isLoggedIn = true,
                                reason = lastReason,
                                tokenUsage = tokenRes.usage,
                                foundActionId = tokenRes.foundActionId,
                                tokenReason = tokenRes.reason
                            )
                        }
                        if (status == "EXPIRED") {
                            return@withContext LoginCheckResult(false, lastReason)
                        }
                    }
                    delay(500L)
                }
                LoginCheckResult(false, "timeout cek login ($lastReason)")
            } catch (t: Throwable) {
                LoginCheckResult(false, "error cek login (${t.message ?: t.javaClass.simpleName})")
            } finally {
                try {
                    webView.stopLoading()
                    webView.loadUrl("about:blank")
                    webView.onPause()
                } catch (_: Throwable) {
                }
            }
        }
    }

    private data class ExecResult(
        val success: Boolean,
        val textOrError: String,
        val outputFilePath: String? = null,
        val isLoggedIn: Boolean = true,
        val tokenUsage: String? = null,
        val foundActionId: String? = null,
        val tokenReason: String? = null
    )

    private suspend fun executePromptOnMuse(
        prompt: String,
        inputFilePath: String?,
        cachedActionId: String
    ): ExecResult {
        return withContext(Dispatchers.Main.immediate) {
            try {
                pendingUploadFile = null
                fileChooserConsumed = false
                capturedDownload = null

                webView.onResume()
                webView.resumeTimers()
                webView.loadUrl(MuseJsBridge.MUSE_URL)

                val ready = waitForCondition(
                    js = MuseJsBridge.CHECK_READY_JS,
                    timeoutMs = PAGE_READY_TIMEOUT_MS,
                    pollIntervalMs = 500L
                )
                if (!ready) {
                    val isExpired = evaluateJsRaw(MuseJsBridge.CHECK_LOGIN_EXPIRED_JS).equals("true", ignoreCase = true)
                    if (isExpired) {
                        sendLog("Sesi login habis/logout terdeteksi pada $accountId")
                        return@withContext ExecResult(
                            success = false,
                            textOrError = "$accountId logout/expired, perlu login ulang.",
                            isLoggedIn = false
                        )
                    }
                    return@withContext ExecResult(
                        false,
                        "Timeout 25 detik menunggu muse.ai siap ($accountId). Pastikan akun sudah login."
                    )
                }

                // Wait for existing chat history to finish rendering and stabilize before snapshotting old bubbles
                delay(3000L)
                var prevMarkRaw = evaluateJsString(MuseJsBridge.MARK_OLD_BUBBLES_JS)
                var stableCycles = 0
                val settleDeadline = System.currentTimeMillis() + 8_000L
                while (System.currentTimeMillis() < settleDeadline && stableCycles < 3) {
                    delay(500L)
                    val curMarkRaw = evaluateJsString(MuseJsBridge.MARK_OLD_BUBBLES_JS)
                    if (curMarkRaw == prevMarkRaw) {
                        stableCycles++
                    } else {
                        stableCycles = 0
                        prevMarkRaw = curMarkRaw
                    }
                }

                val markObj = try {
                    JSONObject(prevMarkRaw)
                } catch (_: Throwable) {
                    JSONObject()
                }
                val oldCount = markObj.optInt("count", 0)
                val oldSigsJson = markObj.optJSONArray("sigs")?.toString() ?: "[]"
                val pollNewJs = MuseJsBridge.buildPollNewBubbleJs(oldSigsJson, prompt)

                // Attach input file via WebChromeClient.onShowFileChooser if provided
                if (!inputFilePath.isNullOrBlank()) {
                    val file = File(inputFilePath)
                    if (!file.exists()) {
                        return@withContext ExecResult(
                            false,
                            "File input tidak ditemukan ($accountId): $inputFilePath"
                        )
                    }
                    pendingUploadFile = file
                    fileChooserConsumed = false

                    val targetsRaw = evaluateJsString(MuseJsBridge.FIND_ATTACH_TARGETS_JS)
                    val targetsObj = try {
                        JSONObject(targetsRaw)
                    } catch (_: Throwable) {
                        JSONObject()
                    }
                    val attachBtn = targetsObj.optJSONObject("attachBtn")
                    val fileInput = targetsObj.optJSONObject("fileInput")

                    val btnDesc = attachBtn?.let {
                        "tag=${it.optString("tag")}, id=${it.optString("id")}, aria=${it.optString("aria")}, testId=${it.optString("testId")}, class=${it.optString("className")}, rect=(${it.optDouble("left").toInt()},${it.optDouble("top").toInt()},${it.optDouble("width").toInt()}x${it.optDouble("height").toInt()})"
                    } ?: "null"
                    val inputDesc = fileInput?.let {
                        "tag=${it.optString("tag")}, type=${it.optString("type")}, id=${it.optString("id")}, class=${it.optString("className")}, rect=(${it.optDouble("left").toInt()},${it.optDouble("top").toInt()},${it.optDouble("width").toInt()}x${it.optDouble("height").toInt()})"
                    } ?: "null"

                    sendLog("Elemen upload ditemukan | attachBtn=[$btnDesc] | fileInput=[$inputDesc]")

                    // Strategy 1: Real MotionEvent touch on visible attach button (carries user gesture)
                    if (attachBtn != null && attachBtn.optDouble("width", 0.0) > 0.0) {
                        val cx = attachBtn.optDouble("left") + attachBtn.optDouble("width") / 2.0
                        val cy = attachBtn.optDouble("top") + attachBtn.optDouble("height") / 2.0
                        sendLog("Tap attachBtn via MotionEvent di (${cx.toInt()}, ${cy.toInt()})")
                        dispatchTouchTap(cx, cy)
                        val d1 = System.currentTimeMillis() + 2_500L
                        while (!fileChooserConsumed && System.currentTimeMillis() < d1) {
                            delay(200L)
                        }
                    }

                    // Strategy 2: Move hidden input[type="file"] into viewport & tap via real MotionEvent
                    if (!fileChooserConsumed) {
                        val prepRaw = evaluateJsString(MuseJsBridge.PREPARE_FILE_INPUT_FOR_TAP_JS)
                        val prepObj = try {
                            JSONObject(prepRaw)
                        } catch (_: Throwable) {
                            JSONObject()
                        }
                        if (prepObj.optBoolean("found", false)) {
                            val cx = prepObj.optDouble("left", 16.0) + prepObj.optDouble("width", 64.0) / 2.0
                            val cy = prepObj.optDouble("top", 16.0) + prepObj.optDouble("height", 64.0) / 2.0
                            sendLog("Tap input[type=file] via MotionEvent di (${cx.toInt()}, ${cy.toInt()})")
                            dispatchTouchTap(cx, cy)
                            val d2 = System.currentTimeMillis() + 2_500L
                            while (!fileChooserConsumed && System.currentTimeMillis() < d2) {
                                delay(200L)
                            }
                        } else {
                            sendLog("PREPARE_FILE_INPUT: input[type=file] tidak ditemukan di DOM")
                        }
                    }

                    // Strategy 3: Fallback JS input.click()
                    if (!fileChooserConsumed) {
                        val jsClickRes = evaluateJsString(MuseJsBridge.TRIGGER_FILE_ATTACH_JS)
                        sendLog("Fallback JS click: $jsClickRes")
                        val d3 = System.currentTimeMillis() + 2_000L
                        while (!fileChooserConsumed && System.currentTimeMillis() < d3) {
                            delay(200L)
                        }
                    }

                    evaluateJsString(MuseJsBridge.RESTORE_FILE_INPUT_JS)
                    pendingUploadFile = null

                    if (!fileChooserConsumed) {
                        return@withContext ExecResult(
                            false,
                            "Gagal melampirkan file ke muse.ai ($accountId): onShowFileChooser tidak terpanggil. attachBtn=[$btnDesc], fileInput=[$inputDesc]"
                        )
                    }

                    // Give Muse UI time to upload/attach the file preview before sending
                    delay(2500L)
                }

                val setResult = evaluateJsString(MuseJsBridge.buildSetPromptJs(prompt))
                if (setResult != "OK") {
                    val diag = evaluateJsString(MuseJsBridge.DIAGNOSE_COMPOSER_JS)
                    return@withContext ExecResult(false, "Gagal mengisi prompt ($accountId): $setResult | $diag")
                }
                sendLog("Prompt diketik ke textarea (${prompt.replace("\n", " ").take(40)})")

                // Start MutationObserver on chat container before clicking Send
                evaluateJsRaw(MuseJsBridge.START_CHAT_OBSERVER_JS)

                // Poll for Send button to appear & become enabled (up to 6 seconds)
                var clickResult = ""
                val clickDeadline = System.currentTimeMillis() + SEND_BUTTON_TIMEOUT_MS
                while (System.currentTimeMillis() < clickDeadline) {
                    clickResult = evaluateJsString(MuseJsBridge.CLICK_SEND_JS)
                    if (clickResult.startsWith("CLICKED")) {
                        break
                    }
                    delay(250L)
                }

                if (!clickResult.startsWith("CLICKED")) {
                    val diag = evaluateJsString(MuseJsBridge.DIAGNOSE_COMPOSER_JS)
                    return@withContext ExecResult(false, "Gagal klik tombol Send ($accountId): $clickResult | $diag")
                }
                sendLog("Tombol kirim ditekan ($clickResult)")

                // Verify within 8s that the prompt actually appeared in the chat as a user bubble
                var promptAppeared = false
                val verifyDeadline = System.currentTimeMillis() + PROMPT_VERIFY_TIMEOUT_MS
                while (System.currentTimeMillis() < verifyDeadline) {
                    val state = readNewBubbleState(pollNewJs)
                    if (state.hasPromptInDom || state.hasNew) {
                        promptAppeared = true
                        break
                    }
                    delay(400L)
                }

                if (!promptAppeared) {
                    sendLog("Prompt tidak muncul di chat setelah tombol kirim ditekan")
                    return@withContext ExecResult(
                        false,
                        "Gagal mengirim prompt ke muse.ai ($accountId): prompt tidak muncul di chat"
                    )
                }
                val isVideoTaskPrompt = isVideoPrompt(prompt)
                var isVideoTask = isVideoTaskPrompt
                if (isVideoTaskPrompt) {
                    sendLog("Tugas video terdeteksi, batas tunggu jawaban 420 detik")
                } else {
                    sendLog("Prompt muncul di chat, menunggu jawaban Muse (maks 120 detik)...")
                }

                // Phase 1: Wait for generation to start OR for a new assistant bubble / media to appear
                val phase1TimeoutMs = if (isVideoTask) VIDEO_GENERATION_TIMEOUT_MS else RESPONSE_START_TIMEOUT_MS
                var started = false
                val startDeadline = System.currentTimeMillis() + phase1TimeoutMs
                while (System.currentTimeMillis() < startDeadline) {
                    val state = readNewBubbleState(pollNewJs)
                    if (state.inlineVideos.isNotEmpty() || state.hasCanvas) {
                        isVideoTask = true
                    }
                    if (state.generating || state.hasNew || state.inlineVideos.isNotEmpty() || state.hasCanvas || state.downloadLinks.isNotEmpty() || capturedDownload != null) {
                        started = true
                        break
                    }
                    delay(500L)
                }

                if (!started) {
                    val diag = evaluateJsString(MuseJsBridge.DIAGNOSE_CHAT_DOM_JS)
                    sendLog("Diagnostik timeout Fase 1 ($accountId): $diag")
                    return@withContext if (isVideoTask) {
                        val msg = "[Info: Tugas video menunggu 420 detik di $accountId, namun belum ada video maupun jawaban baru dari muse.ai.]"
                        sendLog("Timeout 420 detik: tidak ada video/jawaban baru")
                        ExecResult(true, msg)
                    } else {
                        ExecResult(
                            false,
                            "Timeout 90 detik menunggu pesan asisten baru dari muse.ai ($accountId, pesan_lama=$oldCount) | $diag"
                        )
                    }
                }

                // Phase 2: Poll until generation finishes AND new answer/video is present (120s text / 420s video)
                val genStartMs = System.currentTimeMillis()
                var phase2TimeoutMs = if (isVideoTask) VIDEO_GENERATION_TIMEOUT_MS else GENERATION_TIMEOUT_MS
                while (System.currentTimeMillis() - genStartMs < phase2TimeoutMs) {
                    tryAutoClickAllowUpload()
                    val state = readNewBubbleState(pollNewJs)
                    if (!isVideoTask && (state.inlineVideos.isNotEmpty() || state.hasCanvas || state.downloadLinks.any { isVideoDownloadLink(it) })) {
                        isVideoTask = true
                        phase2TimeoutMs = VIDEO_GENERATION_TIMEOUT_MS
                        sendLog("Elemen video/kanvas terdeteksi, batas tunggu jawaban jadi 420 detik")
                    }
                    val hasVideoResult = state.inlineVideos.isNotEmpty() ||
                        state.downloadLinks.any { isVideoDownloadLink(it) } ||
                        capturedDownload != null
                    val hasAnswerOrVideo = (state.hasNew && state.newText.isNotBlank()) || hasVideoResult
                    if (!state.generating && hasAnswerOrVideo) {
                        break
                    }
                    delay(500L)
                }

                // Wait briefly for final streaming characters & any DownloadListener callback to settle
                delay(700L)
                var finalState = readNewBubbleState(pollNewJs)
                CookieManager.getInstance().flush()

                val hasAnyMedia = capturedDownload != null ||
                    finalState.downloadLinks.isNotEmpty() ||
                    finalState.inlineImages.isNotEmpty() ||
                    finalState.inlineVideos.isNotEmpty() ||
                    finalState.hasCanvas

                if (finalState.generating || (!finalState.hasNew && !hasAnyMedia)) {
                    val diag = evaluateJsString(MuseJsBridge.DIAGNOSE_CHAT_DOM_JS)
                    sendLog("Diagnostik timeout Fase 2 ($accountId): $diag")
                    return@withContext if (isVideoTask) {
                        val msg = "[Info: Tugas video menunggu 420 detik di $accountId, namun video atau jawaban baru belum selesai/tersedia dari muse.ai.]"
                        sendLog("Timeout 420 detik tugas video: membalas RESULT penjelasan singkat")
                        ExecResult(true, msg)
                    } else {
                        ExecResult(
                            false,
                            "Timeout 120 detik menunggu jawaban muse.ai selesai ($accountId, hasNew=${finalState.hasNew}, total=${finalState.totalCount}) | $diag"
                        )
                    }
                }
                if (finalState.newText.isBlank() && !hasAnyMedia) {
                    return@withContext if (isVideoTask) {
                        ExecResult(
                            true,
                            "[Info: Tugas video menunggu 420 detik di $accountId, namun tidak ada video maupun jawaban teks yang muncul.]"
                        )
                    } else {
                        ExecResult(
                            false,
                            "Timeout: tidak ada pesan asisten baru setelah prompt dikirim ($accountId, pesan_lama=$oldCount, total=${finalState.totalCount})."
                        )
                    }
                }

                val answerText = finalState.newText.ifBlank { "Video/media berhasil dibuat oleh Muse." }
                sendLog("Jawaban teks dibaca: '${answerText.replace("\n", " ").take(60)}'")

                // Poll for media in the newest assistant message:
                // - For video tasks: wait for video link (.mp4/.webm), <video>, <canvas>, or DownloadListener (NEVER stop at thumbnail <img>!)
                // - For text/image tasks: wait up to 30s for inline <img> or download link
                var extraNote: String? = null
                val hasVideoReadyNow = capturedDownload != null ||
                    finalState.inlineVideos.isNotEmpty() ||
                    finalState.downloadLinks.any { isVideoDownloadLink(it) } ||
                    finalState.hasCanvas
                val needMediaWait = if (isVideoTask) {
                    !hasVideoReadyNow
                } else {
                    capturedDownload == null &&
                        finalState.downloadLinks.isEmpty() &&
                        finalState.inlineImages.isEmpty() &&
                        finalState.inlineVideos.isEmpty() &&
                        !finalState.hasCanvas
                }

                if (needMediaWait) {
                    val waitMs = if (isVideoTask) {
                        (VIDEO_GENERATION_TIMEOUT_MS - (System.currentTimeMillis() - genStartMs))
                            .coerceAtLeast(IMAGE_WAIT_TIMEOUT_MS)
                    } else {
                        IMAGE_WAIT_TIMEOUT_MS
                    }
                    sendLog("Menunggu ${if (isVideoTask) "video/tautan MP4" else "media/gambar"} di pesan terbaru (maks ${waitMs / 1000} detik)...")
                    val mediaDeadline = System.currentTimeMillis() + waitMs
                    while (System.currentTimeMillis() < mediaDeadline) {
                        tryAutoClickAllowUpload()
                        delay(500L)
                        val polled = readNewBubbleState(pollNewJs)
                        val foundVideo = capturedDownload != null ||
                            polled.inlineVideos.isNotEmpty() ||
                            polled.downloadLinks.any { isVideoDownloadLink(it) } ||
                            polled.hasCanvas
                        val foundAnyMedia = foundVideo ||
                            (!isVideoTask && (polled.downloadLinks.isNotEmpty() || polled.inlineImages.isNotEmpty()))
                        if (foundAnyMedia) {
                            finalState = polled
                            break
                        }
                    }
                    val stillNoVideo = capturedDownload == null &&
                        finalState.inlineVideos.isEmpty() &&
                        finalState.downloadLinks.none { isVideoDownloadLink(it) } &&
                        !finalState.hasCanvas
                    if (isVideoTask && stillNoVideo) {
                        extraNote = "[Info: Tidak ada video maupun tautan unduh video yang muncul di pesan terbaru dalam batas tunggu.]"
                        sendLog("Tidak ada video/tautan MP4 dalam batas tunggu, lanjut kirim RESULT teks")
                    } else if (!isVideoTask && capturedDownload == null && finalState.downloadLinks.isEmpty() && finalState.inlineImages.isEmpty()) {
                        sendLog("Tidak ada media/gambar/video dalam 30 detik, lanjut kirim RESULT teks")
                    }
                }

                // Path 2: Interactive canvas animation (Three.js + Download Video .webm)
                if (capturedDownload == null &&
                    finalState.inlineVideos.isEmpty() &&
                    finalState.downloadLinks.none { isVideoDownloadLink(it) } &&
                    finalState.hasCanvas
                ) {
                    extraNote = handleCanvasVideoRecording()
                    // Refresh state in case a download link was also added
                    finalState = readNewBubbleState(pollNewJs)
                }

                // Resolve output file (NEVER return thumbnail <img> on a video task!)
                val outputFilePath = resolveOutputFileIfAny(finalState, isVideoTask)
                val cleanedAnswer = cleanAnswerText(answerText, prompt)
                val finalText = if (outputFilePath == null && !extraNote.isNullOrBlank()) {
                    "$cleanedAnswer\n\n$extraNote"
                } else {
                    cleanedAnswer
                }
                val tokenRes = fetchTokenUsageViaServerAction(cachedActionId)
                if (!tokenRes.usage.isNullOrBlank()) {
                    sendLog("Pemakaian token ($accountId): ${tokenRes.usage}")
                } else {
                    sendLog("Pemakaian token ($accountId): tidak tersedia (alasan: ${tokenRes.reason})")
                }
                ExecResult(
                    success = true,
                    textOrError = finalText,
                    outputFilePath = outputFilePath,
                    isLoggedIn = true,
                    tokenUsage = tokenRes.usage?.ifBlank { null },
                    foundActionId = tokenRes.foundActionId,
                    tokenReason = tokenRes.reason
                )
            } catch (t: Throwable) {
                ExecResult(false, "Error WebView ($accountId): ${t.message ?: t.javaClass.simpleName}")
            } finally {
                pendingUploadFile = null
                // Free RAM immediately after finishing task
                try {
                    webView.stopLoading()
                    webView.loadUrl("about:blank")
                    webView.onPause()
                } catch (_: Throwable) {
                }
            }
        }
    }

    private suspend fun handleCanvasVideoRecording(): String? {
        sendLog("Video terdeteksi (animasi kanvas)")
        val playRes = evaluateJsString(MuseJsBridge.CLICK_CANVAS_PLAY_JS)
        if (playRes.startsWith("CLICKED_PLAY")) {
            sendLog("Tombol Play/Replay ditekan ($playRes)")
        } else {
            sendLog("Animasi auto-play (tanpa tombol Play), lanjut menunggu rekaman...")
        }

        sendLog("Menunggu rekaman selesai & tombol Download aktif (maks 180 detik)...")
        val deadline = System.currentTimeMillis() + VIDEO_WAIT_TIMEOUT_MS
        var downloadReady = false
        var lastFound = false
        while (System.currentTimeMillis() < deadline) {
            val statusRaw = evaluateJsString(MuseJsBridge.CHECK_CANVAS_DOWNLOAD_READY_JS)
            val statusObj = try {
                JSONObject(statusRaw)
            } catch (_: Throwable) {
                JSONObject()
            }
            val found = statusObj.optBoolean("found", false)
            val enabled = statusObj.optBoolean("enabled", false)
            val hasReady = statusObj.optBoolean("hasReady", false)
            val label = statusObj.optString("label", "")
            if (found) lastFound = true

            if (found && enabled) {
                sendLog("Tombol Download aktif (label='$label', ready=$hasReady)")
                downloadReady = true
                break
            }
            delay(500L)
        }

        if (!downloadReady) {
            val reason = if (lastFound) {
                "[Info: Animasi kanvas terdeteksi, namun rekaman/tombol Download Video belum aktif dalam 180 detik.]"
            } else {
                "[Info: Animasi kanvas terdeteksi, namun tidak ada video maupun tombol Download Video dalam 180 detik.]"
            }
            sendLog("Timeout 180 detik menunggu rekaman kanvas: $reason")
            return reason
        }

        capturedDownload = null
        val clickDlRes = evaluateJsString(MuseJsBridge.CLICK_CANVAS_DOWNLOAD_JS)
        sendLog("Mengklik Download Video: $clickDlRes")

        // Wait up to 15s for WebView DownloadListener to capture the .webm file
        val dlDeadline = System.currentTimeMillis() + 15_000L
        while (capturedDownload == null && System.currentTimeMillis() < dlDeadline) {
            delay(250L)
        }

        if (capturedDownload == null) {
            sendLog("DownloadListener belum menangkap file setelah klik Download Video")
        }
        return null
    }

    private suspend fun tryAutoClickAllowUpload() {
        val res = evaluateJsString(MuseJsBridge.AUTO_CLICK_ALLOW_UPLOAD_JS)
        if (res.startsWith("CLICKED_ALLOW")) {
            sendLog("Dialog izin unggah ditemukan, menekan tombol Izinkan ($res)")
            delay(500L)
        }
    }

    private fun isVideoDownloadLink(link: DownloadLink): Boolean {
        val combined = "${link.name} ${link.rawText} ${link.url}"
        return VIDEO_LINK_REGEX.containsMatchIn(combined)
    }

    private fun ensureMp4Filename(rawName: String): String {
        val cleaned = rawName.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        return when {
            cleaned.endsWith(".mp4", ignoreCase = true) -> cleaned
            cleaned.endsWith(".webm", ignoreCase = true) ||
                cleaned.endsWith(".mov", ignoreCase = true) ||
                cleaned.endsWith(".bin", ignoreCase = true) ->
                "${cleaned.substringBeforeLast('.')}.mp4"
            cleaned.contains('.') -> "${cleaned.substringBeforeLast('.')}.mp4"
            else -> "$cleaned.mp4"
        }
    }

    private suspend fun resolveOutputFileIfAny(
        finalState: NewBubbleState,
        isVideoTask: Boolean
    ): String? {
        val dl = capturedDownload
        val videoLink = finalState.downloadLinks.firstOrNull { isVideoDownloadLink(it) }
        val inlineVid = finalState.inlineVideos.firstOrNull()
        val otherLink = if (!isVideoTask) finalState.downloadLinks.firstOrNull() else null
        val inlineImg = if (!isVideoTask) finalState.inlineImages.firstOrNull() else null

        if (dl != null) {
            sendLog("Video/file terdeteksi (DownloadListener): ${dl.url.take(80)}")
        } else if (videoLink != null) {
            val labelText = videoLink.rawText.ifBlank { videoLink.name }
            sendLog("Video terdeteksi (kartu/tautan unduh MP4): teks='$labelText', url=${videoLink.url.take(100)}")
        } else if (inlineVid != null) {
            sendLog(
                "Video terdeteksi (video player langsung): ${inlineVid.width}x${inlineVid.height}, durasi=${String.format(java.util.Locale.US, "%.1f", inlineVid.duration)}s, src=${inlineVid.src.take(80)}"
            )
        } else if (otherLink != null) {
            sendLog("File unduhan ditemukan: ${otherLink.url.take(60)}")
        } else if (inlineImg != null) {
            sendLog(
                "Gambar inline ditemukan (${finalState.inlineImages.size}): ${inlineImg.width}x${inlineImg.height}, src=${inlineImg.src.take(60)}"
            )
        } else {
            return null
        }

        val targetUrl = dl?.url ?: videoLink?.url ?: inlineVid?.src ?: otherLink?.url ?: inlineImg?.src ?: return null
        val isVideoOutput = dl != null || videoLink != null || inlineVid != null
        val suggestedName = when {
            dl != null -> {
                val guessed = URLUtil.guessFileName(dl.url, dl.contentDisposition, dl.mimeType)
                val base = if (guessed == "downloadfile.bin" || guessed.isBlank()) {
                    "muse_video_${System.currentTimeMillis()}.mp4"
                } else {
                    guessed
                }
                if (isVideoTask || dl.mimeType.contains("video", ignoreCase = true) || base.endsWith(".webm", ignoreCase = true)) {
                    ensureMp4Filename(base)
                } else {
                    base
                }
            }
            videoLink != null -> {
                val raw = videoLink.name.ifBlank { "muse_video_${System.currentTimeMillis()}.mp4" }
                ensureMp4Filename(raw)
            }
            inlineVid != null -> "muse_video_${System.currentTimeMillis()}.mp4"
            otherLink != null && otherLink.name.isNotBlank() -> otherLink.name
            inlineImg != null -> "muse_image_${System.currentTimeMillis()}.png"
            else -> "muse_output"
        }

        val outDir = File(cacheDir, "courier_outputs/${UUID.randomUUID()}")
        if (!outDir.exists()) outDir.mkdirs()

        val savedFile: File? = try {
            when {
                targetUrl.startsWith("data:") -> saveDataUrlToFile(targetUrl, outDir, suggestedName)
                targetUrl.startsWith("blob:") -> {
                    val varName = "__courierBlob_${System.currentTimeMillis()}"
                    evaluateJsRaw(MuseJsBridge.buildFetchBlobToWindowJs(targetUrl, varName))
                    var dataUrl = ""
                    val deadline = System.currentTimeMillis() + 15_000L
                    while (System.currentTimeMillis() < deadline) {
                        val res = evaluateJsString("window['$varName'] || ''")
                        if (res.isNotBlank()) {
                            dataUrl = res
                            break
                        }
                        delay(250L)
                    }
                    if (dataUrl.startsWith("data:")) {
                        saveDataUrlToFile(dataUrl, outDir, suggestedName)
                    } else if (inlineImg != null) {
                        captureImageViaCanvas(inlineImg.src, outDir, suggestedName)
                    } else {
                        null
                    }
                }
                targetUrl.startsWith("CLICK_CARD:") -> {
                    capturedDownload = null
                    val clickCardRes = evaluateJsString(MuseJsBridge.CLICK_VIDEO_DOWNLOAD_CARD_JS)
                    sendLog("Mengklik kartu unduh video: $clickCardRes")
                    val dlWait = System.currentTimeMillis() + 15_000L
                    while (capturedDownload == null && System.currentTimeMillis() < dlWait) {
                        delay(250L)
                    }
                    val cap = capturedDownload
                    if (cap != null) {
                        val cookie = CookieManager.getInstance().getCookie(cap.url).orEmpty()
                        val ua = cap.userAgent.ifBlank { webView.settings.userAgentString.orEmpty() }
                        downloadHttpFile(cap.url, cookie, ua, outDir, suggestedName)
                    } else {
                        null
                    }
                }
                targetUrl.startsWith("http://") || targetUrl.startsWith("https://") -> {
                    val cookie = CookieManager.getInstance().getCookie(targetUrl).orEmpty()
                    val ua = dl?.userAgent?.ifBlank { null } ?: webView.settings.userAgentString.orEmpty()
                    val httpFile = downloadHttpFile(targetUrl, cookie, ua, outDir, suggestedName)
                    if (httpFile != null && httpFile.exists() && httpFile.length() > 0L) {
                        httpFile
                    } else if (isVideoOutput) {
                        // Link might be a viewer page or trigger JS download on click
                        capturedDownload = null
                        val clickCardRes = evaluateJsString(MuseJsBridge.CLICK_VIDEO_DOWNLOAD_CARD_JS)
                        sendLog("Fallback klik tautan unduh di WebView: $clickCardRes")
                        val dlWait = System.currentTimeMillis() + 15_000L
                        while (capturedDownload == null && System.currentTimeMillis() < dlWait) {
                            delay(250L)
                        }
                        val cap = capturedDownload
                        if (cap != null) {
                            val c2 = CookieManager.getInstance().getCookie(cap.url).orEmpty()
                            val ua2 = cap.userAgent.ifBlank { ua }
                            downloadHttpFile(cap.url, c2, ua2, outDir, suggestedName)
                        } else {
                            null
                        }
                    } else if (inlineImg != null) {
                        captureImageViaCanvas(inlineImg.src, outDir, suggestedName)
                    } else {
                        null
                    }
                }
                else -> if (inlineImg != null) {
                    captureImageViaCanvas(inlineImg.src, outDir, suggestedName)
                } else {
                    null
                }
            }
        } catch (t: Throwable) {
            sendLog("Gagal unduh gambar/file: ${t.message ?: t.javaClass.simpleName}")
            null
        }

        val finalSavedFile = if (savedFile != null && savedFile.exists() && isVideoOutput && !savedFile.name.endsWith(".mp4", ignoreCase = true)) {
            val mp4File = File(savedFile.parentFile, ensureMp4Filename(savedFile.name))
            if (savedFile.renameTo(mp4File)) mp4File else savedFile
        } else {
            savedFile
        }

        if (finalSavedFile != null && finalSavedFile.exists() && finalSavedFile.length() > 0L) {
            val kind = if (isVideoOutput) "File MP4" else "File/gambar"
            sendLog("$kind diunduh (${finalSavedFile.name}, ${finalSavedFile.length()} bytes)")
            return finalSavedFile.absolutePath
        }
        sendLog("Gagal menyimpan file/gambar output, fallback ke RESULT teks")
        return null
    }

    private suspend fun captureImageViaCanvas(imgSrc: String, outDir: File, fallbackName: String): File? {
        val varName = "__courierCanvas_${System.currentTimeMillis()}"
        evaluateJsRaw(MuseJsBridge.buildCaptureImgCanvasToWindowJs(imgSrc, varName))
        val dataUrl = evaluateJsString("window['$varName'] || ''")
        return if (dataUrl.startsWith("data:")) {
            saveDataUrlToFile(dataUrl, outDir, fallbackName)
        } else {
            null
        }
    }

    private fun saveDataUrlToFile(dataUrl: String, outDir: File, fallbackName: String): File? {
        val commaIdx = dataUrl.indexOf(',')
        if (commaIdx <= 0) return null
        val meta = dataUrl.substring(5, commaIdx)
        val payload = dataUrl.substring(commaIdx + 1)
        val bytes = if (meta.contains(";base64")) {
            Base64.decode(payload, Base64.DEFAULT)
        } else {
            Uri.decode(payload).toByteArray(Charsets.UTF_8)
        }
        val safeName = fallbackName.replace(Regex("[^a-zA-Z0-9._-]"), "_")
        val outFile = File(outDir, safeName)
        outFile.writeBytes(bytes)
        return outFile
    }

    private suspend fun downloadHttpFile(
        url: String,
        cookie: String,
        userAgent: String,
        outDir: File,
        fallbackName: String
    ): File? = withContext(Dispatchers.IO) {
        val reqBuilder = Request.Builder().url(url).get()
        if (cookie.isNotBlank()) reqBuilder.header("Cookie", cookie)
        if (userAgent.isNotBlank()) reqBuilder.header("User-Agent", userAgent)

        downloadHttpClient.newCall(reqBuilder.build()).execute().use { resp ->
            if (!resp.isSuccessful) return@withContext null
            val disp = resp.header("Content-Disposition")
            val mime = resp.header("Content-Type") ?: ""
            if (mime.contains("text/html", ignoreCase = true)) {
                return@withContext null
            }
            val guessed = URLUtil.guessFileName(url, disp, mime).ifBlank { fallbackName }
            val safeName = guessed.replace(Regex("[^a-zA-Z0-9._-]"), "_")
            val outFile = File(outDir, safeName)
            val stream = resp.body?.byteStream() ?: return@withContext null
            outFile.outputStream().use { out -> stream.copyTo(out) }
            outFile
        }
    }

    private data class DownloadLink(
        val url: String,
        val name: String,
        val rawText: String = ""
    )

    private data class InlineImage(
        val src: String,
        val width: Int,
        val height: Int,
        val alt: String
    )

    private data class InlineVideo(
        val src: String,
        val width: Int,
        val height: Int,
        val duration: Double
    )

    private data class NewBubbleState(
        val totalCount: Int,
        val hasNew: Boolean,
        val hasPromptInDom: Boolean,
        val newText: String,
        val downloadLinks: List<DownloadLink>,
        val inlineImages: List<InlineImage>,
        val inlineVideos: List<InlineVideo>,
        val hasCanvas: Boolean,
        val generating: Boolean
    )

    private suspend fun readNewBubbleState(pollNewJs: String): NewBubbleState {
        val jsonStr = evaluateJsString(pollNewJs)
        if (jsonStr.isBlank()) {
            return NewBubbleState(0, false, false, "", emptyList(), emptyList(), emptyList(), false, false)
        }
        return try {
            val obj = JSONObject(jsonStr)
            val linksArr = obj.optJSONArray("downloadLinks")
            val links = mutableListOf<DownloadLink>()
            if (linksArr != null) {
                for (i in 0 until linksArr.length()) {
                    val item = linksArr.optJSONObject(i) ?: continue
                    val u = item.optString("url", "")
                    if (u.isNotBlank()) {
                        links.add(DownloadLink(u, item.optString("name", ""), item.optString("rawText", "")))
                    }
                }
            }
            val imgsArr = obj.optJSONArray("inlineImages")
            val imgs = mutableListOf<InlineImage>()
            if (imgsArr != null) {
                for (i in 0 until imgsArr.length()) {
                    val item = imgsArr.optJSONObject(i) ?: continue
                    val s = item.optString("src", "")
                    if (s.isNotBlank()) {
                        imgs.add(
                            InlineImage(
                                src = s,
                                width = item.optInt("width", 0),
                                height = item.optInt("height", 0),
                                alt = item.optString("alt", "")
                            )
                        )
                    }
                }
            }
            val vidsArr = obj.optJSONArray("inlineVideos")
            val vids = mutableListOf<InlineVideo>()
            if (vidsArr != null) {
                for (i in 0 until vidsArr.length()) {
                    val item = vidsArr.optJSONObject(i) ?: continue
                    val s = item.optString("src", "")
                    if (s.isNotBlank()) {
                        vids.add(
                            InlineVideo(
                                src = s,
                                width = item.optInt("width", 0),
                                height = item.optInt("height", 0),
                                duration = item.optDouble("duration", 0.0)
                            )
                        )
                    }
                }
            }
            NewBubbleState(
                totalCount = obj.optInt("totalCount", 0),
                hasNew = obj.optBoolean("hasNew", false),
                hasPromptInDom = obj.optBoolean("hasPromptInDom", false),
                newText = obj.optString("newText", ""),
                downloadLinks = links,
                inlineImages = imgs,
                inlineVideos = vids,
                hasCanvas = obj.optBoolean("hasCanvas", false),
                generating = obj.optBoolean("generating", false)
            )
        } catch (_: Throwable) {
            NewBubbleState(0, false, false, "", emptyList(), emptyList(), emptyList(), false, false)
        }
    }

    private suspend fun waitForCondition(
        js: String,
        timeoutMs: Long,
        pollIntervalMs: Long
    ): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            val raw = evaluateJsRaw(js)
            if (raw.equals("true", ignoreCase = true)) {
                return true
            }
            delay(pollIntervalMs)
        }
        return false
    }

    private suspend fun evaluateJsRaw(script: String): String =
        suspendCancellableCoroutine { cont ->
            webView.evaluateJavascript(script) { value ->
                if (cont.isActive) {
                    cont.resume(value ?: "null")
                }
            }
        }

    private suspend fun evaluateJsString(script: String): String {
        val raw = evaluateJsRaw(script)
        if (raw == "null" || raw.isBlank()) return ""
        return try {
            val parsed = JSONTokener(raw).nextValue()
            parsed?.toString() ?: ""
        } catch (_: Throwable) {
            raw.trim('"')
        }
    }

    private fun isVideoPrompt(prompt: String): Boolean {
        return VIDEO_PROMPT_REGEX.containsMatchIn(prompt)
    }

    companion object {
        const val MSG_EXECUTE_TASK = 1
        const val MSG_TASK_RESULT = 2
        const val MSG_TASK_LOG = 3
        const val MSG_CHECK_LOGIN = 4
        const val MSG_CHECK_LOGIN_RESULT = 5

        const val KEY_REQUEST_ID = "request_id"
        const val KEY_PROMPT = "prompt"
        const val KEY_INPUT_FILE_PATH = "input_file_path"
        const val KEY_SUCCESS = "success"
        const val KEY_RESULT_OR_ERROR = "result_or_error"
        const val KEY_OUTPUT_FILE_PATH = "output_file_path"
        const val KEY_LOG_MESSAGE = "log_message"
        const val KEY_IS_LOGGED_IN = "is_logged_in"
        const val KEY_TOKEN_USAGE = "token_usage"
        const val KEY_CACHED_ACTION_ID = "cached_action_id"
        const val KEY_FOUND_ACTION_ID = "found_action_id"
        const val KEY_TOKEN_REASON = "token_reason"

        private val VIDEO_PROMPT_REGEX = Regex(
            """\b(video|animasi|animation|clip|movie|footage|mp4|webm|render\s+video|generate\s+(a\s+)?video|buat(kan)?\s+video)\b""",
            RegexOption.IGNORE_CASE
        )

        private val VIDEO_LINK_REGEX = Regex(
            """(download|unduh).*?\.(mp4|webm|mov)|\.(mp4|webm|mov)|video""",
            RegexOption.IGNORE_CASE
        )

        private const val PAGE_READY_TIMEOUT_MS = 25_000L
        private const val LOGIN_CHECK_TIMEOUT_MS = 20_000L
        private const val SEND_BUTTON_TIMEOUT_MS = 6_000L
        private const val PROMPT_VERIFY_TIMEOUT_MS = 8_000L
        private const val RESPONSE_START_TIMEOUT_MS = 90_000L
        private const val GENERATION_TIMEOUT_MS = 120_000L
        private const val VIDEO_GENERATION_TIMEOUT_MS = 420_000L
        private const val IMAGE_WAIT_TIMEOUT_MS = 30_000L
        private const val VIDEO_WAIT_TIMEOUT_MS = 180_000L
    }
}

class WorkerSlot1Service : AccountWebViewService("akun_1")
class WorkerSlot2Service : AccountWebViewService("akun_2")
class WorkerSlot3Service : AccountWebViewService("akun_3")
class WorkerSlot4Service : AccountWebViewService("akun_4")
class WorkerSlot5Service : AccountWebViewService("akun_5")
class WorkerSlot6Service : AccountWebViewService("akun_6")
class WorkerSlot7Service : AccountWebViewService("akun_7")
class WorkerSlot8Service : AccountWebViewService("akun_8")
class WorkerSlot9Service : AccountWebViewService("akun_9")
class WorkerSlot10Service : AccountWebViewService("akun_10")
