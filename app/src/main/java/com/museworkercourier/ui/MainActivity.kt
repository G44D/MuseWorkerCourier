package com.museworkercourier.ui

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.museworkercourier.courier.CourierForegroundService
import com.museworkercourier.data.ActivityLogger
import com.museworkercourier.data.AppConfig
import com.museworkercourier.databinding.ActivityMainBinding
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

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityMainBinding.inflate(layoutInflater)
        setContentView(binding.root)

        config = AppConfig(applicationContext)
        val versionName = getAppVersion()
        binding.tvAppTitle.text = "MuseWorkerCourier v$versionName"
        ActivityLogger.log("App dibuka: MuseWorkerCourier v$versionName")
        loadConfigToUi()
        setupListeners()
        observeState()
        requestNotificationPermissionIfNeeded()
    }

    private fun loadConfigToUi() {
        binding.etBotToken.setText(config.botToken)
        binding.etChatId.setText(config.groupChatId)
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

        binding.btnLoginAkun1.setOnClickListener {
            startActivity(Intent(this, LoginAkun1Activity::class.java))
        }
        binding.btnLoginAkun2.setOnClickListener {
            startActivity(Intent(this, LoginAkun2Activity::class.java))
        }
        binding.btnLoginAkun3.setOnClickListener {
            startActivity(Intent(this, LoginAkun3Activity::class.java))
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

    private fun requestNotificationPermissionIfNeeded() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val permission = Manifest.permission.POST_NOTIFICATIONS
            if (ContextCompat.checkSelfPermission(this, permission) != PackageManager.PERMISSION_GRANTED) {
                notificationPermissionLauncher.launch(permission)
            }
        }
    }
}
