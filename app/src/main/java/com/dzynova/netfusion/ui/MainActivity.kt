package com.dzynova.netfusion.ui

import android.content.Intent
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.viewModels
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.lifecycle.lifecycleScope
import com.dzynova.netfusion.BuildConfig
import com.dzynova.netfusion.NetFusionApp
import com.dzynova.netfusion.service.DownloadService
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {

    private val sharedLink = MutableStateFlow<String?>(null)

    private val viewModel: AppViewModel by viewModels {
        AppViewModel.factory((application as NetFusionApp).container)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        // Must run before super.onCreate so the splash theme is swapped for the
        // app theme at the right moment on all API levels.
        installSplashScreen()
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        consume(intent)
        simulateBudgetTimeoutIfAsked(intent)

        setContent {
            NetFusionTheme {
                AppRoot(viewModel, sharedLink)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        consume(intent)
        simulateBudgetTimeoutIfAsked(intent)
    }

    /**
     * Debug-only: `adb shell am start -n <pkg>/…MainActivity --ez simulate_budget_timeout true`
     * runs the Android 15 dataSync timeout path without waiting six hours. Compiled out of
     * release builds.
     */
    private fun simulateBudgetTimeoutIfAsked(intent: Intent?) {
        if (!BuildConfig.DEBUG) return
        if (intent?.getBooleanExtra(EXTRA_SIMULATE_TIMEOUT, false) != true) return
        DownloadService.simulateBudgetTimeout(this)
    }

    /** Picks up ACTION_SEND text so the app appears in Android's share sheet. */
    private fun consume(intent: Intent?) {
        if (intent?.action != Intent.ACTION_SEND) return
        val text = intent.getStringExtra(Intent.EXTRA_TEXT) ?: return

        // Only accept an explicit http(s) token. Some apps send "Title https://..." — keep
        // the token; never fall back to raw text, which could smuggle a non-web scheme.
        val link = text
            .split('\n', ' ')
            .firstOrNull { it.startsWith("http://") || it.startsWith("https://") }
            ?.trim()
            ?: return
        if (link.isBlank()) return

        sharedLink.value = link
        // Allow the same link to be shared again later in the same activity.
        lifecycleScope.launch {
            delay(1_500)
            if (sharedLink.value == link) sharedLink.value = null
        }
    }

    @Suppress("unused")
    private fun isAtLeast(level: Int): Boolean = Build.VERSION.SDK_INT >= level

    private companion object {
        const val EXTRA_SIMULATE_TIMEOUT = "simulate_budget_timeout"
    }
}
