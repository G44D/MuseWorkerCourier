package com.museworkercourier.ui

import android.os.Build
import android.os.Bundle
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import com.museworkercourier.databinding.ActivityLoginWebviewBinding
import com.museworkercourier.webview.MuseJsBridge
import com.museworkercourier.webview.WebViewConfigurator

abstract class LoginWebViewActivity(private val accountId: String) : AppCompatActivity() {

    private lateinit var binding: ActivityLoginWebviewBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        // Must be called before inflating or instantiating any WebView in this process
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            try {
                WebView.setDataDirectorySuffix(accountId)
            } catch (_: IllegalStateException) {
            }
        }

        super.onCreate(savedInstanceState)
        binding = ActivityLoginWebviewBinding.inflate(layoutInflater)
        setContentView(binding.root)

        binding.tvLoginTitle.text = "Login Muse: $accountId"
        binding.btnDoneLogin.setOnClickListener {
            CookieManager.getInstance().flush()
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
}

class LoginAkun1Activity : LoginWebViewActivity("akun_1")
class LoginAkun2Activity : LoginWebViewActivity("akun_2")
class LoginAkun3Activity : LoginWebViewActivity("akun_3")
