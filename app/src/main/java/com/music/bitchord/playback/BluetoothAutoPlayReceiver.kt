package com.music.bitchord.playback

import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.media3.session.MediaController
import androidx.media3.session.SessionToken
import com.music.bitchord.data.settings.AppSettings

class BluetoothAutoPlayReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (!AppSettings.autoPlayOnBluetoothConnect.value ||
            intent.action != BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED ||
            intent.getIntExtra(BluetoothProfile.EXTRA_STATE, BluetoothProfile.STATE_DISCONNECTED) !=
            BluetoothProfile.STATE_CONNECTED
        ) {
            return
        }

        val appContext = context.applicationContext
        val pendingResult = goAsync()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
            appContext.checkSelfPermission(BLUETOOTH_CONNECT_PERMISSION) != PackageManager.PERMISSION_GRANTED
        ) {
            Log.w(TAG, "Bluetooth auto-play is enabled but Bluetooth permission is no longer granted")
            pendingResult.finish()
            return
        }
        val audioManager = appContext.getSystemService(AudioManager::class.java)
        if (audioManager == null) {
            pendingResult.finish()
            return
        }

        val handler = Handler(Looper.getMainLooper())
        var attempts = 0
        val routeCheck = object : Runnable {
            override fun run() {
                if (!AppSettings.autoPlayOnBluetoothConnect.value) {
                    pendingResult.finish()
                    return
                }
                val hasOutput = try {
                    audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any(::isBluetoothAudioOutput)
                } catch (failure: SecurityException) {
                    Log.w(TAG, "Bluetooth permission was revoked during auto-play", failure)
                    pendingResult.finish()
                    return
                }
                if (hasOutput) {
                    connectToPlaybackSession(appContext, pendingResult)
                } else if (++attempts < ROUTE_CHECK_ATTEMPTS) {
                    handler.postDelayed(this, ROUTE_CHECK_DELAY_MS)
                } else {
                    pendingResult.finish()
                }
            }
        }
        handler.post(routeCheck)
    }

    private fun connectToPlaybackSession(context: Context, pendingResult: PendingResult) {
        val future = try {
            MediaController.Builder(
                context,
                SessionToken(context, ComponentName(context, PlaybackService::class.java)),
            ).buildAsync()
        } catch (failure: Exception) {
            Log.w(TAG, "Could not connect to the playback session for Bluetooth auto-play", failure)
            pendingResult.finish()
            return
        }

        try {
            future.addListener(
                {
                    try {
                        future.get().play()
                    } catch (failure: Exception) {
                        Log.w(TAG, "Could not resume playback after Bluetooth connected", failure)
                    } finally {
                        MediaController.releaseFuture(future)
                        pendingResult.finish()
                    }
                },
                ContextCompat.getMainExecutor(context),
            )
        } catch (failure: Exception) {
            MediaController.releaseFuture(future)
            pendingResult.finish()
            Log.w(TAG, "Could not schedule Bluetooth auto-play", failure)
        }
    }

    private fun isBluetoothAudioOutput(device: AudioDeviceInfo): Boolean = when (device.type) {
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
        AudioDeviceInfo.TYPE_BLE_HEADSET,
        AudioDeviceInfo.TYPE_BLE_SPEAKER,
        -> true
        else -> false
    }

    private companion object {
        const val BLUETOOTH_CONNECT_PERMISSION = "android.permission.BLUETOOTH_CONNECT"
        const val ROUTE_CHECK_ATTEMPTS = 12
        const val ROUTE_CHECK_DELAY_MS = 250L
        const val TAG = "BluetoothAutoPlay"
    }
}
