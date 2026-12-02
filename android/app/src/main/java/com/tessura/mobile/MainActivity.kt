package com.tessura.mobile

import android.content.Intent
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.tessura.mobile.ui.TessuraMainScreen
import com.tessura.mobile.ui.theme.TessuraTheme

class MainActivity : ComponentActivity() {
    /** Text shared into the app from a browser: opens the Add links sheet with it pasted. */
    private var shared by mutableStateOf<String?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Match the bars to the app: deep blue at the top, the bottom bar's colour below.
        window.statusBarColor = 0xFF06142A.toInt()
        window.navigationBarColor = 0xFF080A11.toInt()
        // Only on a fresh start: after a rotation the same intent must not open the Add sheet again.
        if (savedInstanceState == null) shared = sharedTextOf(intent)
        setContent {
            TessuraTheme {
                TessuraMainScreen(sharedText = shared)
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        shared = sharedTextOf(intent)
    }

    private fun sharedTextOf(intent: Intent?): String? =
        if (intent != null && intent.action == Intent.ACTION_SEND && intent.type == "text/plain") {
            intent.getStringExtra(Intent.EXTRA_TEXT)
        } else {
            null
        }
}
