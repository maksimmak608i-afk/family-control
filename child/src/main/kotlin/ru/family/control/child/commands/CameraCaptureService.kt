package ru.family.control.child.commands

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleService
import com.google.firebase.storage.FirebaseStorage
import dagger.hilt.android.AndroidEntryPoint
import kotlinx.coroutines.tasks.await
import ru.family.control.child.MainActivity
import java.io.File
import java.util.UUID
import javax.inject.Inject
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

@AndroidEntryPoint
class CameraCaptureService : LifecycleService() {
    @Inject lateinit var repository: RemoteCommandRepository

    override fun onCreate() {
        super.onCreate()
        createChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        super.onStartCommand(intent, flags, startId)
        val commandId = intent?.getStringExtra(EXTRA_COMMAND_ID).orEmpty()
        startForegroundNotification()
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            repositoryResult(commandId, "permission_denied")
            stopSelf()
            return START_NOT_STICKY
        }
        capturePhoto(commandId)
        return START_NOT_STICKY
    }

    private fun capturePhoto(commandId: String) {
        val cameraProviderFuture = ProcessCameraProvider.getInstance(this)
        cameraProviderFuture.addListener({
            val provider = cameraProviderFuture.get()
            val capture = ImageCapture.Builder()
                .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                .build()
            try {
                provider.unbindAll()
                provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, capture)
                val file = File(cacheDir, "family_control_${UUID.randomUUID()}.jpg")
                val output = ImageCapture.OutputFileOptions.Builder(file).build()
                capture.takePicture(
                    output,
                    ContextCompat.getMainExecutor(this),
                    object : ImageCapture.OnImageSavedCallback {
                        override fun onImageSaved(outputFileResults: ImageCapture.OutputFileResults) {
                            uploadPhoto(commandId, file)
                        }

                        override fun onError(exception: ImageCaptureException) {
                            repositoryResult(commandId, "camera_error", exception.message)
                            provider.unbindAll()
                            stopSelf()
                        }
                    }
                )
            } catch (error: Throwable) {
                repositoryResult(commandId, "camera_error", error.message)
                stopSelf()
            }
        }, ContextCompat.getMainExecutor(this))
    }

    private fun uploadPhoto(commandId: String, file: File) {
        val deviceId = repository.deviceId() ?: run {
            stopSelf()
            return
        }
        val frameId = UUID.randomUUID().toString()
        val ref = FirebaseStorage.getInstance().reference
            .child("devices/$deviceId/camera/$frameId.jpg")
        kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO
        ).launch {
            runCatching {
                ref.putFile(android.net.Uri.fromFile(file)).await()
                repository.sendEvent(
                    "CAMERA_PHOTO_READY",
                    mapOf(
                        "commandId" to commandId,
                        "storagePath" to ref.path,
                        "frameId" to frameId
                    )
                )
                repositoryResult(commandId, "photo_uploaded")
            }.onFailure {
                repositoryResult(commandId, "camera_error", it.message)
            }
            file.delete()
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun repositoryResult(commandId: String, result: String, details: String? = null) {
        kotlinx.coroutines.CoroutineScope(
            kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.IO
        ).launch {
            val command = RemoteCommand(commandId, "REQUEST_CAMERA", System.currentTimeMillis(), 15, null)
            repository.reportResult(command, result, details)
        }
    }

    private fun createChannel() {
        val channel = NotificationChannel(
            CHANNEL_ID,
            "Камера",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Краткий снимок после удалённой команды родителя"
        }
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun startForegroundNotification() {
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentTitle("Телефон под родительским контролем")
            .setContentText("Камера запускается только после разрешения родителем")
            .setContentIntent(open)
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= 29) {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
    }

    companion object {
        const val EXTRA_COMMAND_ID = "command_id"
        const val EXTRA_DURATION = "duration"
        const val CHANNEL_ID = "family_control_camera"
        const val NOTIFICATION_ID = 1007
    }
}
