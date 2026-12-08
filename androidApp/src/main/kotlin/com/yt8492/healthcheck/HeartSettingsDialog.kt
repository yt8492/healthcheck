package com.yt8492.healthcheck

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp

@Composable
internal fun HeartSettingsDialog(
    current: HeartSettings,
    notifications: HeartNotifications,
    allowed: Boolean,
    dismiss: () -> Unit,
    save: (Boolean, Int, Int?) -> Unit,
) {
    val context = LocalContext.current
    var enabled by rememberSaveable { mutableStateOf(current.enabled) }
    var interval by rememberSaveable { mutableStateOf(current.intervalMinutes.toString()) }
    var threshold by rememberSaveable { mutableStateOf(current.threshold?.toString().orEmpty()) }
    var denied by rememberSaveable { mutableStateOf(false) }
    val minutes = interval.toIntOrNull()?.takeIf { it >= MIN_INTERVAL }
    val bpm = threshold.toIntOrNull()?.takeIf { it > 0 }
    val blocked = enabled && !allowed && (denied || current.enabled || !notifications.needsPermission())
    fun commit() {
        save(enabled, minutes ?: current.intervalMinutes, bpm ?: current.threshold)
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted && notifications.allowed()) {
            commit()
        } else {
            denied = true
        }
    }

    AlertDialog(
        onDismissRequest = dismiss,
        title = { Text("心拍通知の設定") },
        text = {
            Column(
                modifier = Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    Modifier.fillMaxWidth().toggleable(enabled, role = Role.Switch) { enabled = it },
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("心拍通知を受け取る", Modifier.weight(1f))
                    Switch(checked = enabled, onCheckedChange = null)
                }
                Text("マヤミトの公開記録を定期的に確認し、1分間の平均心拍数が設定値を下回ったときに通知します。")
                OutlinedTextField(
                    value = interval, onValueChange = { interval = it },
                    modifier = Modifier.fillMaxWidth(), enabled = enabled, singleLine = true,
                    label = { Text("確認間隔（分）") },
                    supportingText = {
                        Text(
                            if (minutes != null && minutes > 48 * 60) {
                                "確認できるのは直近48時間です"
                            } else {
                                "15分以上、1分単位"
                            },
                        )
                    },
                    isError = enabled && minutes == null,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                )
                OutlinedTextField(
                    value = threshold, onValueChange = { threshold = it },
                    modifier = Modifier.fillMaxWidth(), enabled = enabled, singleLine = true,
                    label = { Text("しきい値（bpm）") },
                    supportingText = { Text("1以上の整数") },
                    isError = enabled && threshold.isNotEmpty() && bpm == null,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                )
                Text("設定値以上に戻るまで、同じ低下では再通知しません。同期や省電力設定により、通知が遅れたり届かなかったりします。緊急時の判断には使えません。")
                if (blocked) {
                    Text("Androidの設定で通知を許可してください。", color = MaterialTheme.colorScheme.error)
                    TextButton(onClick = { context.startActivity(notifications.settingsIntent()) }) {
                        Text("通知設定を開く")
                    }
                }
            }
        },
        dismissButton = { TextButton(onClick = dismiss) { Text("キャンセル") } },
        confirmButton = {
            Button(
                enabled = !enabled || (minutes != null && bpm != null && !blocked),
                onClick = {
                    if (enabled && Build.VERSION.SDK_INT >= 33 && notifications.needsPermission()) {
                        permission.launch(Manifest.permission.POST_NOTIFICATIONS)
                    } else {
                        commit()
                    }
                },
            ) { Text("保存") }
        },
    )
}
