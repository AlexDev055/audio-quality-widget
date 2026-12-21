package com.antigravity.audioquality

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioMixerAttributes
import android.media.AudioTrack
import android.os.Build

object UsbMixerHelper {

    private var silentTrack: AudioTrack? = null

    fun findUsbOutputDevice(context: Context): AudioDeviceInfo? {
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        return am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull {
            it.type == AudioDeviceInfo.TYPE_USB_DEVICE ||
                it.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                it.type == AudioDeviceInfo.TYPE_USB_ACCESSORY
        }
    }

    fun getSupportedMixerLabels(context: Context): List<Pair<String, AudioMixerAttributes?>> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) return emptyList()
        val device = findUsbOutputDevice(context) ?: return emptyList()
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        return try {
            val list = am.getSupportedMixerAttributes(device)
            list.map { attr ->
                val fmt = attr.format
                val rate = if (fmt.sampleRate % 1000 == 0) "${fmt.sampleRate / 1000} kHz" else "${fmt.sampleRate / 1000.0} kHz"
                val enc = when (fmt.encoding) {
                    AudioFormat.ENCODING_PCM_16BIT -> "16-bit"
                    AudioFormat.ENCODING_PCM_24BIT_PACKED -> "24-bit"
                    AudioFormat.ENCODING_PCM_32BIT -> "32-bit"
                    AudioFormat.ENCODING_PCM_FLOAT -> "Float"
                    else -> "PCM"
                }
                val behavior = if (attr.mixerBehavior == AudioMixerAttributes.MIXER_BEHAVIOR_BIT_PERFECT) {
                    "BIT-PERFECT"
                } else {
                    "DEFAULT"
                }
                "$rate · $enc · $behavior" to attr
            }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    fun applyMixerAndHoldDoor(
        context: Context,
        targetAttrs: AudioMixerAttributes?
    ): String {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            return "Requiere Android 14+."
        }
        val device = findUsbOutputDevice(context) ?: return "No hay DAC USB-C conectado."
        val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val mediaAttrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()

        stopSilentHold()

        if (targetAttrs == null) {
            return try {
                am.clearPreferredMixerAttributes(mediaAttrs, device)
                "Mixer USB restaurado a automático."
            } catch (t: Throwable) {
                "No se pudo restaurar: ${t.message}"
            }
        }

        return try {
            val ok = am.setPreferredMixerAttributes(mediaAttrs, device, targetAttrs)
            if (ok) {
                startSilentHold(device, mediaAttrs, targetAttrs.format)
                "Puerta abierta: ${targetAttrs.format.sampleRate} Hz (stream silencioso activo)."
            } else {
                "El sistema rechazó ese perfil de mixer."
            }
        } catch (t: Throwable) {
            "Error al configurar mixer: ${t.message}"
        }
    }

    private fun startSilentHold(
        device: AudioDeviceInfo,
        mediaAttrs: AudioAttributes,
        format: AudioFormat
    ) {
        try {
            val minBuf = AudioTrack.getMinBufferSize(
                format.sampleRate,
                format.channelMask,
                format.encoding
            ).coerceAtLeast(4096)

            val track = AudioTrack.Builder()
                .setAudioAttributes(mediaAttrs)
                .setAudioFormat(format)
                .setBufferSizeInBytes(minBuf)
                .setTransferMode(AudioTrack.MODE_STATIC)
                .build()

            val silence = ByteArray(minBuf)
            track.write(silence, 0, silence.size)
            track.setLoopPoints(0, minBuf / 4, -1)
            track.preferredDevice = device
            track.play()
            silentTrack = track
        } catch (_: Throwable) {
            silentTrack = null
        }
    }

    fun stopSilentHold() {
        try {
            silentTrack?.stop()
            silentTrack?.release()
        } catch (_: Throwable) {
        }
        silentTrack = null
    }
}
