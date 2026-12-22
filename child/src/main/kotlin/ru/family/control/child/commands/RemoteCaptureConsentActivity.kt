package ru.family.control.child.commands

import android.Manifest
import androidx.activity.ComponentActivity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.result.contract.ActivityResultContracts
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import javax.inject.Inject

@AndroidEntryPoint
class RemoteCaptureConsentActivity : ComponentActivity() {
    @Inject lateinit var repository: RemoteCommandRepository
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val permission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        val commandId = intent.getStringExtra(EXTRA_COMMAND_ID).orEmpty()
        val type = intent.getStringExtra(EXTRA_TYPE).orEmpty()
        val duration = intent.getIntExtra(EXTRA_DURATION, 15)
        if (granted) {
            val serviceIntent = when (type) {
                "camera" -> Intent(this, CameraCaptureService::class.java)
                    .putExtra(CameraCaptureService.EXTRA_COMMAND_ID, commandId)
                    .putExtra(CameraCaptureService.EXTRA_DURATION, duration)
                else -> Intent(this, MicrophoneCaptureService::class.java)
                    .putExtra(MicrophoneCaptureService.EXTRA_COMMAND_ID, commandId)
                    .putExtra(MicrophoneCaptureService.EXTRA_DURATION, duration)
            }
            if (Build.VERSION.SDK_INT >= 26) startForegroundService(serviceIntent)
            else startService(serviceIntent)
        } else {
            scope.launch {
                repository.reportResultById(commandId, "permission_denied")
            }
        }
        finish()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val type = intent.getStringExtra(EXTRA_TYPE).orEmpty()
        val required = if (type == "camera") {
            Manifest.permission.CAMERA
        } else {
            Manifest.permission.RECORD_AUDIO
        }
        if (checkSelfPermission(required) == PackageManager.PERMISSION_GRANTED) {
            permission.launch(required)
        } else {
            permission.launch(required)
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        const val EXTRA_COMMAND_ID = "command_id"
        const val EXTRA_TYPE = "capture_type"
        const val EXTRA_DURATION = "duration"
    }
}
