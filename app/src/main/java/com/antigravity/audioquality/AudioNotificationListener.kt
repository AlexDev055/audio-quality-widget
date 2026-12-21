package com.antigravity.audioquality

import android.content.ComponentName
import android.content.Context
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.os.Handler
import android.os.Looper
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification

class AudioNotificationListener : NotificationListenerService() {

    private var audioManager: AudioManager? = null
    private var mediaSessionManager: MediaSessionManager? = null
    private val activeCallbacks = mutableListOf<Pair<MediaController, MediaController.Callback>>()

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            AudioQualityWidgetProvider.refreshAllWidgets(applicationContext)
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            AudioQualityWidgetProvider.refreshAllWidgets(applicationContext)
        }
    }

    private val sessionsListener = MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
        registerControllerCallbacks(controllers.orEmpty())
        AudioQualityWidgetProvider.refreshAllWidgets(applicationContext)
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        audioManager = getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        audioManager?.registerAudioDeviceCallback(deviceCallback, Handler(Looper.getMainLooper()))

        try {
            mediaSessionManager = getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager
            val component = ComponentName(this, AudioNotificationListener::class.java)
            mediaSessionManager?.addOnActiveSessionsChangedListener(sessionsListener, component)
            val current = mediaSessionManager?.getActiveSessions(component).orEmpty()
            registerControllerCallbacks(current)
        } catch (_: Throwable) {
            // Ignore if permission was revoked
        }

        AudioQualityWidgetProvider.refreshAllWidgets(applicationContext)
    }

    override fun onListenerDisconnected() {
        audioManager?.unregisterAudioDeviceCallback(deviceCallback)
        try {
            mediaSessionManager?.removeOnActiveSessionsChangedListener(sessionsListener)
        } catch (_: Throwable) {
        }
        clearControllerCallbacks()
        super.onListenerDisconnected()
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        // Media notifications (e.g. Apple Music) may signal playback start/update
        if (sbn?.packageName == "com.apple.android.music") {
            AudioQualityWidgetProvider.refreshAllWidgets(applicationContext)
        }
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private val delayedRefreshRunnable = Runnable {
        AudioQualityWidgetProvider.refreshAllWidgets(applicationContext)
    }

    private fun triggerDelayedRefresh() {
        AudioQualityWidgetProvider.refreshAllWidgets(applicationContext)
        mainHandler.removeCallbacks(delayedRefreshRunnable)
        mainHandler.postDelayed(delayedRefreshRunnable, 1200L)
    }

    private fun registerControllerCallbacks(controllers: List<MediaController>) {
        clearControllerCallbacks()
        controllers.forEach { controller ->
            val cb = object : MediaController.Callback() {
                override fun onPlaybackStateChanged(state: android.media.session.PlaybackState?) {
                    triggerDelayedRefresh()
                }

                override fun onMetadataChanged(metadata: android.media.MediaMetadata?) {
                    triggerDelayedRefresh()
                }
            }
            controller.registerCallback(cb)
            activeCallbacks.add(controller to cb)
        }
    }

    private fun clearControllerCallbacks() {
        activeCallbacks.forEach { (controller, cb) ->
            try {
                controller.unregisterCallback(cb)
            } catch (_: Throwable) {
            }
        }
        activeCallbacks.clear()
    }
}
