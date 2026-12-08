package com.yt8492.healthcheck

import android.content.ActivityNotFoundException
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.core.net.toUri
import androidx.lifecycle.lifecycleScope
import healthcheck.AndroidHealthTheme
import healthcheck.App
import healthcheck.Background
import healthcheck.DashboardNavigation
import healthcheck.Selection
import healthcheck.androidHealthRepository
import java.io.IOException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity(), DashboardNavigation {
    private val selection = Bundle()
    private val notifications by lazy { HeartNotifications(this) }
    private var allowed by mutableStateOf(false)
    private var settings by mutableStateOf<HeartSettings?>(null)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val bar = SystemBarStyle.dark(Color.TRANSPARENT)
        enableEdgeToEdge(statusBarStyle = bar, navigationBarStyle = bar)
        savedInstanceState?.getBundle("selection")?.let(selection::putAll)
        notifications.createChannel()
        val repository = androidHealthRepository(BuildConfig.API_ORIGIN)
        val store = HeartSettingsStore(heartPreferences)
        lifecycleScope.launch {
            try {
                applySettings(store.settings.first())
            } catch (_: IOException) {
                showError("心拍通知の設定を読み込めませんでした。")
            }
        }
        setContent {
            AndroidHealthTheme {
                var editing by rememberSaveable { mutableStateOf(false) }
                val current = settings
                Box(Modifier.fillMaxSize().background(Background).safeDrawingPadding()) {
                    App(repository, this@MainActivity) {
                        OutlinedButton(onClick = { editing = true }, enabled = current != null) {
                            Text(
                                when {
                                    current?.enabled != true -> "心拍通知の設定"
                                    !allowed -> "心拍通知・許可が必要です"
                                    else -> "心拍通知・${current.threshold} bpm 未満"
                                },
                            )
                        }
                    }
                }
                if (editing && current != null) {
                    HeartSettingsDialog(
                        current, notifications, allowed,
                        dismiss = { editing = false },
                        save = { enabled, minutes, bpm ->
                            lifecycleScope.launch {
                                try {
                                    applySettings(store.save(enabled, minutes, bpm))
                                    editing = false
                                } catch (_: IOException) {
                                    showError("心拍通知の設定を保存できませんでした。")
                                }
                            }
                        },
                    )
                }
            }
        }
    }

    // Reconcile on launch as well as on save so a process death between the
    // DataStore edit and the WorkManager update cannot leave an orphaned schedule.
    private fun applySettings(value: HeartSettings) {
        settings = value
        allowed = notifications.allowed()
        schedulePolling(applicationContext, value)
    }

    override fun onResume() {
        super.onResume()
        allowed = notifications.allowed()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBundle("selection", selection)
        super.onSaveInstanceState(outState)
    }

    override fun readQuery() = selection.keySet().associateWith { selection.getString(it).orEmpty() }

    override fun writeSelection(selection: Selection, replace: Boolean) {
        this.selection.apply {
            putString("from", selection.range.from)
            putString("to", selection.range.to)
            putString("resolution", selection.resolution)
            putString("activityMetric", selection.metric)
        }
    }

    override fun navigate(path: String) {
        val origin = if (path.startsWith("/api/")) BuildConfig.API_ORIGIN else BuildConfig.SITE_ORIGIN
        try {
            startActivity(Intent(Intent.ACTION_VIEW, (origin + path).toUri()))
        } catch (_: ActivityNotFoundException) {
            showError("リンクを開けるブラウザがありません。")
        }
    }

    private fun showError(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_LONG).show()
    }
}
