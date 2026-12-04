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
import com.museworkercourier.databinding.ActivityMainBinding
import com.museworkercourier.databinding.ItemAccountBinding
import com.museworkercourier.webview.WebViewTaskRunner
import kotlinx.coroutines.launch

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
                ActivityLogger.log("Status '${acc.name}' (slot ${acc.slot}): $label ($reason)")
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
            when (config.getAccountLoginStatus(account.slot)) {
                AppConfig.STATUS_LOGIN -> {
                    rowBinding.tvAccountStatus.text = "Status: Login"
                    rowBinding.tvAccountStatus.setTextColor(Color.parseColor("#2E7D32"))
                }
                AppConfig.STATUS_EXPIRED -> {
                    rowBinding.tvAccountStatus.text = "Status: Logout/Expired"
                    rowBinding.tvAccountStatus.setTextColor(Color.parseColor("#C62828"))
                }
                else -> {
                    rowBinding.tvAccountStatus.text = "Status: Belum dicek"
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
