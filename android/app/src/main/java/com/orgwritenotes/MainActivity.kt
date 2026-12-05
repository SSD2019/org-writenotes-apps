package com.orgwritenotes

import android.content.Intent
import android.net.ConnectivityManager
import android.net.Network
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import com.orgwritenotes.ink.OnyxEInkBridge
import com.orgwritenotes.sync.EmacsSyncClient
import com.orgwritenotes.ui.OrgWriteNotesTabletScreen

class MainActivity : ComponentActivity() {
    private lateinit var syncClient: EmacsSyncClient
    private val choreographerWatchdog = com.orgwritenotes.ink.ChoreographerWatchdog()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        com.orgwritenotes.sync.AppLogger.load(applicationContext)
        syncClient = EmacsSyncClient(lifecycleScope, applicationContext)
        com.orgwritenotes.ink.StrokeTuning.load(applicationContext)

        // Automatically attempt zero-config ADB USB connection on launch
        syncClient.connectAdbUsb(port = 9876)

        handleShareIntent(intent)

        com.orgwritenotes.ui.UiPrefs.load(applicationContext)
        com.orgwritenotes.ink.StrokeClipboard.load(applicationContext)

        setContent {
            // B8: user text-size multiplier on top of the system font scale.
            val base = LocalDensity.current
            val density = Density(base.density, base.fontScale * com.orgwritenotes.ui.UiPrefs.fontMultiplier)
            val colorScheme = if (OnyxEInkBridge.isEInkDevice) {
                lightColorScheme(
                    primary = Color.Black,
                    onPrimary = Color.White,
                    secondary = Color(0xFF1E293B),
                    onSecondary = Color.White,
                    background = Color.White,
                    onBackground = Color.Black,
                    surface = Color(0xFFF8FAFC),
                    onSurface = Color.Black,
                    surfaceVariant = Color(0xFFF1F5F9),
                    onSurfaceVariant = Color(0xFF1E293B),
                    outline = Color.Black
                )
            } else {
                darkColorScheme()
            }
            CompositionLocalProvider(LocalDensity provides density) {
                MaterialTheme(colorScheme = colorScheme) {
                    OrgWriteNotesTabletScreen(syncClient = syncClient)
                }
            }
        }
    }

    // Hardware keyboard shortcuts (Ctrl+K palette, C-c w chords, …) see keys before focused widgets.
    override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
        if (com.orgwritenotes.ui.TabletKeyDispatcher.handler?.invoke(event) == true) return true
        return super.dispatchKeyEvent(event)
    }

    override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean {
        if (OnyxEInkBridge.isEInkDevice) {
            choreographerWatchdog.onTouchEvent(ev)
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleShareIntent(intent)
    }

    private fun handleShareIntent(intent: Intent?) {
        if (intent?.action == Intent.ACTION_SEND && intent.type?.startsWith("image/") == true) {
            val streamUri: Uri? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
            } else {
                @Suppress("DEPRECATION")
                intent.getParcelableExtra(Intent.EXTRA_STREAM) as? Uri
            }
            if (streamUri != null) {
                lifecycleScope.launch(Dispatchers.IO) {
                    try {
                        contentResolver.openInputStream(streamUri)?.use { stream ->
                            val bytes = stream.readBytes()
                            if (bytes.isNotEmpty()) {
                                syncClient.setPendingSharedImageBytes(bytes)
                            }
                        }
                    } catch (_: Exception) {
                    }
                }
            }
        }
    }

    // D5: pause reconnect retries while backgrounded; reconnect immediately on resume.
    override fun onResume() {
        super.onResume()
        if (OnyxEInkBridge.isEInkDevice) choreographerWatchdog.start(window.decorView)
        syncClient.onAppResumed()
    }

    // D2: flush debounced sketch commits as early as ON_PAUSE.
    override fun onPause() {
        choreographerWatchdog.stop()
        syncClient.flushAllPendingCommits()
        super.onPause()
    }

    // D5: network-aware reconnect.
    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            syncClient.networkAvailable = true
        }

        override fun onLost(network: Network) {
            syncClient.networkAvailable = false
        }
    }

    override fun onStart() {
        super.onStart()
        try {
            getSystemService(ConnectivityManager::class.java)?.registerDefaultNetworkCallback(networkCallback)
        } catch (_: Exception) {
        }
    }

    override fun onStop() {
        try {
            getSystemService(ConnectivityManager::class.java)?.unregisterNetworkCallback(networkCallback)
        } catch (_: Exception) {
        }
        syncClient.flushAllPendingCommits()
        syncClient.reconnectPaused = true
        // Don't keep the microphone open while backgrounded.
        com.orgwritenotes.ink.AudioSketchRecorder.stop(applicationContext)
        com.orgwritenotes.ink.AudioSketchRecorder.stopPlayback()
        super.onStop()
    }

    override fun onDestroy() {
        if (::syncClient.isInitialized) syncClient.shutdown()
        super.onDestroy()
    }

    override fun onTrimMemory(level: Int) {
        syncClient.flushAllPendingCommits()
        super.onTrimMemory(level)
    }
}

