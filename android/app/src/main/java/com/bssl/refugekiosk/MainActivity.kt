package com.bssl.refugekiosk

import android.annotation.SuppressLint
import android.app.admin.DevicePolicyManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.KeyEvent
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsControllerCompat

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView

    companion object {
        // Keeps the whole fixed-size cabinet visible (letterbox instead of cropping).
        private const val FIT_SCRIPT = """
            (function() {
              function fit() {
                var el = document.querySelector('main[data-purpose="industrial-cabinet-container"]');
                if (!el) return;
                el.style.width = '1250px';
                el.style.height = '770px';
                var w = window.innerWidth || document.documentElement.clientWidth || 1250;
                var h = window.innerHeight || document.documentElement.clientHeight || 800;
                var s = Math.min(w / 1250, h / 770);
                if (!isFinite(s) || s <= 0) return;
                el.style.transformOrigin = 'center center';
                el.style.transform = 'scale(' + s + ')';
              }
              fit();
              setTimeout(fit, 50);
              setTimeout(fit, 300);
              setTimeout(fit, 1000);
              window.addEventListener('resize', fit);
              window.addEventListener('orientationchange', fit);
              document.addEventListener('visibilitychange', fit);
              window.addEventListener('pageshow', fit);
            })();
        """
    }
    private var webAppInterface: WebAppInterface? = null

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // 1. Lock to Landscape Orientation for industrial panel mount
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE

        // 2. Keep Screen Always On (never sleep or dim during emergency)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        // 3. Immersive sticky fullscreen (applied after setContentView)

        // 4. Intercept Back Button to prevent accidental exit
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                // Do nothing: stay locked in kiosk mode
            }
        })

        // 5. Initialize WebView
        webView = WebView(this).apply {
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                allowFileAccess = true
                allowContentAccess = true
                mediaPlaybackRequiresUserGesture = false
                cacheMode = WebSettings.LOAD_NO_CACHE
                useWideViewPort = true
                loadWithOverviewMode = true
                builtInZoomControls = false
                displayZoomControls = false
            }
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            setBackgroundColor(0xFF0C0D10.toInt()) // Matches console mine-bg
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    // Fit the fixed 1250x770 industrial panel to any tablet aspect ratio
                    view?.evaluateJavascript(FIT_SCRIPT, null)
                    view?.postDelayed({ view?.evaluateJavascript(FIT_SCRIPT, null) }, 350)
                }
            }
            webChromeClient = WebChromeClient()
        }

        // 6. Connect Native TTS & Audio Bridge
        webAppInterface = WebAppInterface(this)
        webView.addJavascriptInterface(webAppInterface!!, "AndroidBridge")

        // 7. Load local offline assets
        try {
            // Feed the page a fixed 1250px viewport (the design's native width) without editing the asset.
            val html = assets.open("index.html").bufferedReader().use { it.readText() }
                .replace("width=device-width, initial-scale=1.0", "width=1250, initial-scale=1.0")
            webView.loadDataWithBaseURL("file:///android_asset/", html, "text/html", "UTF-8", null)
        } catch (e: Exception) {
            Log.w("RefugeKiosk", "Falling back to direct asset load: ${e.message}")
            webView.loadUrl("file:///android_asset/index.html")
        }

        setContentView(webView)

        // 7.1 Immersive fullscreen after the window content exists
        setupImmersiveFullscreen()

        // 8. Enforce LockTask / Kiosk Mode
        enforceKioskLock()
    }

    override fun onResume() {
        super.onResume()
        setupImmersiveFullscreen()
        enforceKioskLock()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) {
            setupImmersiveFullscreen()
        } else {
            // Block and collapse notification shade pull-down
            val closeDialog = Intent(Intent.ACTION_CLOSE_SYSTEM_DIALOGS)
            sendBroadcast(closeDialog)
            try {
                @SuppressLint("WrongConstant")
                val statusBarService = getSystemService("statusbar")
                val statusBarManager = Class.forName("android.app.StatusBarManager")
                val collapse = statusBarManager.getMethod("collapsePanels")
                collapse.invoke(statusBarService)
            } catch (e: Exception) {
                // Ignore if not accessible
            }
        }
    }

    // Intercept hardware keys: Back, Overview/Recent Apps ("quadradinho"), and Menu
    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode == KeyEvent.KEYCODE_BACK ||
            keyCode == KeyEvent.KEYCODE_APP_SWITCH ||
            keyCode == KeyEvent.KEYCODE_MENU ||
            keyCode == KeyEvent.KEYCODE_WINDOW) {
            return true // Consume and block exiting
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.keyCode == KeyEvent.KEYCODE_APP_SWITCH ||
            event.keyCode == KeyEvent.KEYCODE_BACK) {
            return true // Consume and block recent apps
        }
        return super.dispatchKeyEvent(event)
    }

    private fun enforceKioskLock() {
        try {
            val dpm = getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
            val adminComponent = ComponentName(this, AdminReceiver::class.java)

            if (dpm.isDeviceOwnerApp(packageName)) {
                // Whitelist packages for LockTask (our app + Settings for Bluetooth pairing)
                dpm.setLockTaskPackages(adminComponent, arrayOf(packageName, "com.android.settings"))
                // Disable status bar expansion completely
                dpm.setStatusBarDisabled(adminComponent, true)
                // Disable lock screen/keyguard
                dpm.setKeyguardDisabled(adminComponent, true)
                Log.i("RefugeKiosk", "Device Owner Kiosk Mode configured successfully")
            }

            // Start LockTask mode (disables Recent Apps / "quadradinho")
            startLockTask()
        } catch (e: Exception) {
            Log.w("RefugeKiosk", "Kiosk lock enforcement note: ${e.message}")
        }
    }

    private fun setupImmersiveFullscreen() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.setDecorFitsSystemWindows(false)
            val controller = WindowCompat.getInsetsController(window, window.decorView)
            controller.hide(WindowInsets.Type.statusBars() or WindowInsets.Type.navigationBars())
            controller.systemBarsBehavior =
                WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = (
                View.SYSTEM_UI_FLAG_IMMERSIVE_STICKY
                    or View.SYSTEM_UI_FLAG_FULLSCREEN
                    or View.SYSTEM_UI_FLAG_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_LAYOUT_STABLE
                    or View.SYSTEM_UI_FLAG_LAYOUT_HIDE_NAVIGATION
                    or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
            )
        }
    }

    override fun onDestroy() {
        webAppInterface?.shutdown()
        webView.destroy()
        super.onDestroy()
    }
}
