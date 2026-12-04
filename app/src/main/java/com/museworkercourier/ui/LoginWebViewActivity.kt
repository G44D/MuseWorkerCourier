package com.museworkercourier.ui

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import com.museworkercourier.data.MuseAccount
import com.museworkercourier.databinding.ActivityLoginWebviewBinding
import com.museworkercourier.webview.MuseJsBridge
import com.museworkercourier.webview.WebViewConfigurator

abstract class LoginWebViewActivity(private val accountSuffix: String) : AppCompatActivity() {

    private lateinit var binding: ActivityLoginWebviewBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        // Must be called before inflating or instantiating any WebView in this process
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                WebView.setDataDirectorySuffix(accountSuffix)
            } catch (_: IllegalStateException) {
            }
        }

        super.onCreate(savedInstanceState)
        binding = ActivityLoginWebviewBinding.inflate(layoutInflater)
        setContentView(binding.root)

        val displayName = intent?.getStringExtra(EXTRA_ACCOUNT_NAME)?.ifBlank { null } ?: accountSuffix
        binding.tvLoginTitle.text = "Login Muse: $displayName"
        binding.btnDoneLogin.setOnClickListener {
            CookieManager.getInstance().flush()
            setResult(
                RESULT_OK,
                Intent().putExtra(EXTRA_ACCOUNT_SLOT, intent?.getIntExtra(EXTRA_ACCOUNT_SLOT, -1) ?: -1)
            )
            finish()
        }

        binding.loginWebView.apply {
            WebViewConfigurator.configure(this)
            webViewClient = WebViewClient()
            webChromeClient = WebChromeClient()
            loadUrl(MuseJsBridge.MUSE_URL)
        }

        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (binding.loginWebView.canGoBack()) {
                    binding.loginWebView.goBack()
                } else {
                    CookieManager.getInstance().flush()
                    finish()
                }
            }
        })
    }

    override fun onPause() {
        CookieManager.getInstance().flush()
        binding.loginWebView.onPause()
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        binding.loginWebView.onResume()
    }

    override fun onDestroy() {
        try {
            binding.loginWebView.stopLoading()
            binding.loginWebView.loadUrl("about:blank")
            binding.loginWebView.destroy()
        } catch (_: Throwable) {
        }
        super.onDestroy()
    }

    companion object {
        const val EXTRA_ACCOUNT_NAME = "extra_account_name"
        const val EXTRA_ACCOUNT_SLOT = "extra_account_slot"

        fun createIntent(context: Context, account: MuseAccount): Intent {
            val cls = when (account.slot) {
                1 -> LoginSlot1Activity::class.java
                2 -> LoginSlot2Activity::class.java
                3 -> LoginSlot3Activity::class.java
                4 -> LoginSlot4Activity::class.java
                5 -> LoginSlot5Activity::class.java
                6 -> LoginSlot6Activity::class.java
                7 -> LoginSlot7Activity::class.java
                8 -> LoginSlot8Activity::class.java
                9 -> LoginSlot9Activity::class.java
                10 -> LoginSlot10Activity::class.java
                else -> LoginSlot1Activity::class.java
            }
            return Intent(context, cls).apply {
                putExtra(EXTRA_ACCOUNT_NAME, account.name)
                putExtra(EXTRA_ACCOUNT_SLOT, account.slot)
            }
        }
    }
}

class LoginSlot1Activity : LoginWebViewActivity("akun_1")
class LoginSlot2Activity : LoginWebViewActivity("akun_2")
class LoginSlot3Activity : LoginWebViewActivity("akun_3")
class LoginSlot4Activity : LoginWebViewActivity("akun_4")
class LoginSlot5Activity : LoginWebViewActivity("akun_5")
class LoginSlot6Activity : LoginWebViewActivity("akun_6")
class LoginSlot7Activity : LoginWebViewActivity("akun_7")
class LoginSlot8Activity : LoginWebViewActivity("akun_8")
class LoginSlot9Activity : LoginWebViewActivity("akun_9")
class LoginSlot10Activity : LoginWebViewActivity("akun_10")
