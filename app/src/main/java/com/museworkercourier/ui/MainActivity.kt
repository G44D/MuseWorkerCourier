package com.museworkercourier.ui

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.widget.EditText
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.museworkercourier.courier.CourierForegroundService
import com.museworkercourier.data.ActivityLogger
import com.museworkercourier.data.AppConfig
import com.museworkercourier.data.MuseAccount
import com.museworkercourier.data.TaskHistoryEntry
import com.museworkercourier.databinding.ActivityMainBinding
import com.museworkercourier.databinding.ItemAccountBinding
import com.museworkercourier.webview.WebViewTaskRunner
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class MainActivity : AppCompatActivity() {

    private lateinit var binding: ActivityMainBinding
    private lateinit var config: AppConfig

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) {
            ActivityLogger.log("Izin notifikasi ditolak; notifikasi foreground mungkin tersembunyi.")
        }
    }

    private val loginActivityLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            val slot = result.data?.getIntExtra(LoginWebViewActivity.EXTRA_ACCOUNT_SLOT, -1) ?: -1
            val verified = result.data?.getBooleanExtra(LoginWebViewActivity.EXTRA_LOGIN_VERIFIED, false) ?: false
            val reason = result.data?.getStringExtra(LoginWebViewActivity.EXTRA_LOGIN_REASON).orEmpty()
            if (slot in 1..AppConfig.MAX_ACCOUNTS) {
                val status = if (verified) AppConfig.STATUS_LOGIN else AppConfig.STATUS_EXPIRED
                val label = if (verified) "Login" else "Logout/Expired"
                config.setAccountLoginStatus(slot, status)
                ActivityLogger.log("Cek status slot $slot setelah tutup WebView: $label ($reason)")
                renderAccountsList()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        config = AppConfig(applicationContext)
        val versionName = getAppVersion()
        binding.tvAppTitle.text = "MuseWorkerCourier v$versionName"
        ActivityLogger.log("App dibuka: MuseWorkerCourier v$versionName")
        loadConfigToUi()
        renderAccountsList()
        setupListeners()
        observeState()
        requestNotificationPermissionIfNeeded()
        requestBatteryOptimizationExemptionIfNeeded()
        verifyAllAccountsOnStartup()
    }

    private fun verifyAllAccountsOnStartup() {
        lifecycleScope.launch {
            val runner = WebViewTaskRunner(applicationContext)
            val accounts = config.getAccounts()
            for (acc in accounts) {
                ActivityLogger.log("Memeriksa status login '${acc.name}' (slot ${acc.slot})...")
                val (loggedIn, reason) = runner.checkLoginStatus(acc.slot, acc.name)
                val label = if (loggedIn) "Login" else "Logout/Expired"
                val usage = config.getAccountTokenUsage(acc.slot)
                ActivityLogger.log("Status '${acc.name}' (slot ${acc.slot}): $label ($reason) | Token: $usage")
                renderAccountsList()
            }
        }
    }

    private fun loadConfigToUi() {
        binding.etBotToken.setText(config.botToken)
        binding.etChatId.setText(config.groupChatId)
    }

    private fun renderAccountsList() {
        val accounts = config.getAccounts()
        binding.tvAccountsHeader.text = "Daftar Akun Muse (${accounts.size}/${AppConfig.MAX_ACCOUNTS})"
        binding.btnAddAccount.isEnabled = accounts.size < AppConfig.MAX_ACCOUNTS
        binding.accountsContainer.removeAllViews()

        for (account in accounts) {
            val rowBinding = ItemAccountBinding.inflate(
                layoutInflater,
                binding.accountsContainer,
                false
            )
            rowBinding.tvAccountName.text = "${account.name} (slot ${account.slot})"
            val tokenUsage = config.getAccountTokenUsage(account.slot)
            when (config.getAccountLoginStatus(account.slot)) {
                AppConfig.STATUS_LOGIN -> {
                    rowBinding.tvAccountStatus.text = "Status: Login  |  Token: $tokenUsage"
                    rowBinding.tvAccountStatus.setTextColor(Color.parseColor("#2E7D32"))
                }
                AppConfig.STATUS_EXPIRED -> {
                    rowBinding.tvAccountStatus.text = "Status: Logout/Expired  |  Token: $tokenUsage"
                    rowBinding.tvAccountStatus.setTextColor(Color.parseColor("#C62828"))
                }
                else -> {
                    rowBinding.tvAccountStatus.text = "Status: Belum dicek  |  Token: $tokenUsage"
                    rowBinding.tvAccountStatus.setTextColor(Color.parseColor("#757575"))
                }
            }

            rowBinding.btnAccountLogin.setOnClickListener {
                ActivityLogger.log("Membuka login WebView untuk akun '${account.name}' (slot ${account.slot})")
                loginActivityLauncher.launch(LoginWebViewActivity.createIntent(this, account))
            }

            rowBinding.btnAccountRename.setOnClickListener {
                showRenameDialog(account)
            }

            rowBinding.btnAccountDelete.setOnClickListener {
                showDeleteDialog(account)
            }

            binding.accountsContainer.addView(rowBinding.root)
        }
    }

    private fun showRenameDialog(account: MuseAccount) {
        val input = EditText(this).apply {
            setText(account.name)
            setSelection(text.length)
            hint = "Nama akun (tanpa spasi)"
        }
        AlertDialog.Builder(this)
            .setTitle("Ganti Nama Akun")
            .setMessage("Ubah nama untuk '${account.name}' (tanpa spasi):")
            .setView(input)
            .setPositiveButton("Simpan") { _, _ ->
                val newName = input.text?.toString().orEmpty()
                config.renameAccount(account.slot, newName)
                    .onSuccess { (oldName, updatedName) ->
                        ActivityLogger.log("Akun diganti nama: '$oldName' -> '$updatedName'")
                        renderAccountsList()
                        Toast.makeText(this, "Nama diubah ke $updatedName", Toast.LENGTH_SHORT).show()
                    }
                    .onFailure { err ->
                        Toast.makeText(this, err.message ?: "Gagal ganti nama", Toast.LENGTH_SHORT).show()
                    }
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    private fun showDeleteDialog(account: MuseAccount) {
        AlertDialog.Builder(this)
            .setTitle("Hapus Akun")
            .setMessage("Hapus akun '${account.name}' beserta data login WebView-nya?")
            .setPositiveButton("Hapus") { _, _ ->
                config.deleteAccount(account.slot)
                    .onSuccess { removed ->
                        ActivityLogger.log("Akun dihapus beserta data loginnya: '${removed.name}' (slot ${removed.slot})")
                        renderAccountsList()
                        Toast.makeText(this, "Akun ${removed.name} dihapus", Toast.LENGTH_SHORT).show()
                    }
                    .onFailure { err ->
                        Toast.makeText(this, err.message ?: "Gagal menghapus akun", Toast.LENGTH_SHORT).show()
                    }
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    private fun setupListeners() {
        binding.btnSaveConfig.setOnClickListener {
            saveConfigFromUi()
            Toast.makeText(this, "Konfigurasi disimpan", Toast.LENGTH_SHORT).show()
            ActivityLogger.log("Konfigurasi disimpan (Group ID: ${config.groupChatId}).")
        }

        binding.btnToggleWorker.setOnClickListener {
            if (CourierForegroundService.isRunning.value) {
                CourierForegroundService.stopService(this)
            } else {
                saveConfigFromUi()
                if (config.botToken.isBlank()) {
                    Toast.makeText(this, "Isi Worker Bot Token terlebih dahulu", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                CourierForegroundService.startService(this)
            }
        }

        binding.btnAddAccount.setOnClickListener {
            config.addAccount()
                .onSuccess { created ->
                    ActivityLogger.log("Akun ditambahkan: '${created.name}' (slot ${created.slot})")
                    renderAccountsList()
                    binding.scrollAccounts.post {
                        binding.scrollAccounts.fullScroll(android.view.View.FOCUS_DOWN)
                    }
                    Toast.makeText(this, "Akun ${created.name} ditambahkan", Toast.LENGTH_SHORT).show()
                }
                .onFailure { err ->
                    Toast.makeText(this, err.message ?: "Gagal menambah akun", Toast.LENGTH_SHORT).show()
                }
        }

        binding.btnClearLog.setOnClickListener {
            ActivityLogger.clear()
        }

        binding.btnTestAllAccounts.setOnClickListener {
            runTestAllAccounts()
        }

        binding.btnTaskHistory.setOnClickListener {
            showTaskHistoryDialog()
        }
    }

    private fun runTestAllAccounts() {
        val allAccounts = config.getAccounts()
        val loginAccounts = allAccounts.filter { config.getAccountLoginStatus(it.slot) == AppConfig.STATUS_LOGIN }
        val skippedExpired = allAccounts.filter { config.getAccountLoginStatus(it.slot) != AppConfig.STATUS_LOGIN }

        val mainAccount = loginAccounts.firstOrNull {
            it.name.equals("akun_1", ignoreCase = true) || it.slot == 1
        }
        val testAccounts = loginAccounts.filter { it != mainAccount }

        if (loginAccounts.isEmpty()) {
            Toast.makeText(this, "Tidak ada akun berstatus Login untuk dites.", Toast.LENGTH_SHORT).show()
            ActivityLogger.log("Tes Semua Akun dibatalkan: tidak ada akun berstatus Login.")
            return
        }

        binding.btnTestAllAccounts.isEnabled = false
        binding.btnTestAllAccounts.text = "Mengetes..."
        ActivityLogger.log("Tes Semua Akun dimulai (${testAccounts.size} akun dites bergiliran, akun_1 dilewati).")

        lifecycleScope.launch {
            val runner = WebViewTaskRunner(applicationContext)
            val testPrompt = "Balas singkat dengan satu kata: OK"
            val tsFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault())

            val mainSummary = if (mainAccount != null) {
                ActivityLogger.log("${mainAccount.name} dilewati (akun utama), memperbarui persen token...")
                runner.checkLoginStatus(mainAccount.slot, mainAccount.name)
                val mainUsage = config.getAccountTokenUsage(mainAccount.slot)
                ActivityLogger.log("Token ${mainAccount.name}: $mainUsage")
                renderAccountsList()
                "⏭ ${mainAccount.name}: Dilewati (akun utama)\n   Token: $mainUsage"
            } else {
                null
            }

            val results = testAccounts.mapIndexed { index, acc ->
                async {
                    val delaySec = index + 1
                    ActivityLogger.log("Menunggu jeda $delaySec detik sebelum tes ${acc.name}...")
                    delay(delaySec * 1000L)
                    ActivityLogger.log("Memulai tes ${acc.name}...")

                    val startMs = System.currentTimeMillis()
                    val res = runner.runPrompt(acc.name, testPrompt)
                    val durMs = System.currentTimeMillis() - startMs
                    val durSec = String.format(Locale.US, "%.1f dtk", durMs / 1000.0)
                    val ts = tsFormat.format(Date())

                    res.fold(
                        onSuccess = { wvRes ->
                            val preview = wvRes.text.replace("\n", " ").take(45)
                            val usageStr = wvRes.tokenUsage ?: "tidak tersedia"
                            ActivityLogger.log("Tes ${acc.name}: BERHASIL ($durSec, Token: $usageStr) -> '$preview'")
                            config.addTaskHistory(
                                TaskHistoryEntry(
                                    timestamp = ts,
                                    taskId = "TEST",
                                    accountName = acc.name,
                                    promptPreview = testPrompt,
                                    success = true,
                                    resultSummary = preview,
                                    durationMs = durMs
                                )
                            )
                            "✅ ${acc.name} ($durSec) | Token: $usageStr\n   Jawaban: $preview"
                        },
                        onFailure = { err ->
                            val errMsg = (err.message ?: err.javaClass.simpleName).replace("\n", " ").take(80)
                            ActivityLogger.log("Tes ${acc.name}: GAGAL ($durSec) -> $errMsg")
                            config.addTaskHistory(
                                TaskHistoryEntry(
                                    timestamp = ts,
                                    taskId = "TEST",
                                    accountName = acc.name,
                                    promptPreview = testPrompt,
                                    success = false,
                                    resultSummary = errMsg,
                                    durationMs = durMs
                                )
                            )
                            "❌ ${acc.name} ($durSec)\n   Error: $errMsg"
                        }
                    )
                }
            }.awaitAll()

            if (testAccounts.isNotEmpty()) {
                ActivityLogger.log("Riwayat tugas tersimpan untuk ${testAccounts.size} akun tes.")
            }
            renderAccountsList()
            binding.btnTestAllAccounts.isEnabled = true
            binding.btnTestAllAccounts.text = "Tes Semua Akun"

            val summaryText = buildString {
                if (mainSummary != null) {
                    appendLine(mainSummary)
                    appendLine()
                }
                results.forEach {
                    appendLine(it)
                    appendLine()
                }
                if (skippedExpired.isNotEmpty()) {
                    appendLine("Dilewati (Logout/Belum dicek):")
                    skippedExpired.forEach { appendLine("⏭ ${it.name}") }
                }
            }.trim()

            AlertDialog.Builder(this@MainActivity)
                .setTitle("Hasil Tes Semua Akun")
                .setMessage(summaryText)
                .setPositiveButton("Tutup", null)
                .show()
        }
    }

    private fun showTaskHistoryDialog() {
        val history = config.getTaskHistory()
        val message = if (history.isEmpty()) {
            "Belum ada riwayat tugas yang tersimpan."
        } else {
            history.joinToString("\n\n") { item ->
                val status = if (item.success) "✅ Berhasil" else "❌ Gagal"
                val durSec = String.format(Locale.US, "%.1f dtk", item.durationMs / 1000.0)
                "[${item.timestamp}] ${item.accountName} (${item.taskId}) • $status ($durSec)\nPrompt: ${item.promptPreview}\nHasil: ${item.resultSummary}"
            }
        }

        val textView = android.widget.TextView(this).apply {
            text = message
            textSize = 12f
            setPadding(36, 24, 36, 24)
            setTextIsSelectable(true)
        }
        val scroll = android.widget.ScrollView(this).apply {
            addView(textView)
        }

        AlertDialog.Builder(this)
            .setTitle("Riwayat Tugas (${history.size})")
            .setView(scroll)
            .setPositiveButton("Tutup", null)
            .setNeutralButton("Hapus Riwayat") { _, _ ->
                config.clearTaskHistory()
                ActivityLogger.log("Riwayat tugas dibersihkan.")
                Toast.makeText(this, "Riwayat tugas dihapus", Toast.LENGTH_SHORT).show()
            }
            .show()
    }

    private fun saveConfigFromUi() {
        val token = binding.etBotToken.text?.toString().orEmpty().trim()
        val chatId = binding.etChatId.text?.toString().orEmpty().trim()
        config.botToken = token
        config.groupChatId = chatId
    }

    private fun observeState() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch {
                    CourierForegroundService.isRunning.collect { running ->
                        binding.tvStatus.text = if (running) {
                            "Status: Running (Background)"
                        } else {
                            "Status: Stopped"
                        }
                        binding.btnToggleWorker.text = if (running) {
                            "Stop Worker"
                        } else {
                            "Start Worker"
                        }
                    }
                }

                launch {
                    ActivityLogger.accountStatusTick.collect {
                        renderAccountsList()
                    }
                }

                launch {
                    ActivityLogger.logs.collect { lines ->
                        binding.tvLogs.text = if (lines.isEmpty()) {
                            "Belum ada aktivitas."
                        } else {
                            lines.joinToString("\n")
                        }
                        binding.scrollLog.post {
                            binding.scrollLog.fullScroll(android.view.View.FOCUS_DOWN)
                        }
                    }
                }
            }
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

    @SuppressLint("BatteryLife")
    private fun requestBatteryOptimizationExemptionIfNeeded() {
        val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
        if (pm.isIgnoringBatteryOptimizations(packageName)) {
            ActivityLogger.log("Izin abaikan optimasi baterai sudah aktif (Tanpa batasan).")
        } else {
            ActivityLogger.log("Meminta izin abaikan optimasi baterai (Tanpa batasan)...")
            try {
                val intent = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS).apply {
                    data = Uri.parse("package:$packageName")
                }
                startActivity(intent)
            } catch (_: Throwable) {
                ActivityLogger.log("Gagal membuka dialog optimasi baterai; atur manual ke Tanpa batasan.")
            }
        }
    }

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val permission = Manifest.permission.POST_NOTIFICATIONS
            if (ContextCompat.checkSelfPermission(this, permission) != PackageManager.PERMISSION_GRANTED) {
                notificationPermissionLauncher.launch(permission)
            }
        }
    }
}
