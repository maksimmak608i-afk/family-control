package ru.family.control.child.commands

import android.content.Context
import android.content.Intent
import android.app.admin.DevicePolicyManager
import android.media.AudioManager
import android.media.RingtoneManager
import android.os.Build
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.delay
import ru.family.control.child.location.LocationForegroundService
import ru.family.control.child.network.FamilyVpnService
import javax.inject.Inject
import javax.inject.Singleton

@Singleton
class RemoteCommandDispatcher @Inject constructor(
    @ApplicationContext private val context: Context,
    private val repository: RemoteCommandRepository
) {
    suspend fun execute(command: RemoteCommand) {
        when (command.type) {
            "LOCK_SCREEN" -> lockScreen(command)
            "RING" -> ring(command)
            "SHOW_LOCATION" -> showLocation(command)
            "PAUSE_INTERNET" -> pauseInternet(command)
            "REQUEST_CAMERA" -> {
                val intent = Intent(context, RemoteCaptureConsentActivity::class.java)
                    .putExtra(RemoteCaptureConsentActivity.EXTRA_COMMAND_ID, command.id)
                    .putExtra(RemoteCaptureConsentActivity.EXTRA_TYPE, "camera")
                    .putExtra(RemoteCaptureConsentActivity.EXTRA_DURATION, command.durationSeconds)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
            }
            "REQUEST_MICROPHONE" -> {
                val intent = Intent(context, RemoteCaptureConsentActivity::class.java)
                    .putExtra(RemoteCaptureConsentActivity.EXTRA_COMMAND_ID, command.id)
                    .putExtra(RemoteCaptureConsentActivity.EXTRA_TYPE, "microphone")
                    .putExtra(RemoteCaptureConsentActivity.EXTRA_DURATION, command.durationSeconds)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
            }
        }
    }

    private suspend fun lockScreen(command: RemoteCommand) {
        val dpm = context.getSystemService(Context.DEVICE_POLICY_SERVICE) as DevicePolicyManager
        var result = "unsupported"
        try {
            dpm.lockNow()
            result = "locked"
        } catch (_: Throwable) {
            // Active Device Admin or Device Owner mode is required.
        }
        repository.reportResult(command, result)
    }

    private suspend fun ring(command: RemoteCommand) {
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val oldVolume = audio.getStreamVolume(AudioManager.STREAM_ALARM)
        audio.setStreamVolume(
            AudioManager.STREAM_ALARM,
            audio.getStreamMaxVolume(AudioManager.STREAM_ALARM),
            0
        )
        val ringtone = RingtoneManager.getRingtone(
            context,
            RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
        )
        ringtone.play()
        delay((command.durationSeconds.coerceIn(5, 60)) * 1000L)
        ringtone.stop()
        audio.setStreamVolume(AudioManager.STREAM_ALARM, oldVolume, 0)
        repository.reportResult(command, "rung")
    }

    private suspend fun showLocation(command: RemoteCommand) {
        LocationForegroundService.start(context)
        repository.reportResult(command, "requested")
    }

    private suspend fun pauseInternet(command: RemoteCommand) {
        context.stopService(Intent(context, FamilyVpnService::class.java))
        repository.reportResult(command, "paused")
    }

    private fun startService(intent: Intent) {
        if (Build.VERSION.SDK_INT >= 26) {
            context.startForegroundService(intent)
        } else {
            context.startService(intent)
        }
    }
}
