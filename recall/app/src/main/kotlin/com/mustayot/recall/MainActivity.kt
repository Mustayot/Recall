package com.mustayot.recall

import android.Manifest
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import com.mustayot.recall.ui.RecallApp
import com.mustayot.recall.ui.RecallStartupGate

class MainActivity : ComponentActivity() {

    private val notificationPermissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { /* result ignored */ }

    override fun onStop() {
        super.onStop()
        val container = (application as RecallApplication).container
        if (!isChangingConfigurations && container.gate is AppContainer.RecoveryGate.Ready) {
            container.autoBackups.schedule()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        val container = (application as RecallApplication).container
        setContent {
            // R2-01：恢复闸门放行前不渲染业务页面，杜绝「恢复未完成就读库」的窗口。
            RecallStartupGate(container = container) {
                RecallApp(
                    container = container,
                    onRequestNotificationPermission = {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
                        }
                    },
                )
            }
        }
    }
}
