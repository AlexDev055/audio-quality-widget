package com.antigravity.audioquality

import android.Manifest
import android.bluetooth.BluetoothA2dp
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothCodecConfig
import android.bluetooth.BluetoothCodecStatus
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.session.MediaController
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.os.Build
import android.provider.Settings
import androidx.core.content.ContextCompat
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

object AudioInspector {

    fun hasBluetoothPermission(context: Context): Boolean {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.BLUETOOTH_CONNECT
            ) == PackageManager.PERMISSION_GRANTED
        } else {
            true
        }
    }

    fun hasNotificationAccess(context: Context): Boolean {
        val enabledListeners = Settings.Secure.getString(
            context.contentResolver,
            "enabled_notification_listeners"
        ) ?: return false
        val componentName = ComponentName(context, AudioNotificationListener::class.java)
        return enabledListeners.contains(componentName.flattenToString()) ||
            enabledListeners.contains(componentName.flattenToShortString())
    }

    fun inspectAsync(context: Context, onResult: (AudioQualitySnapshot) -> Unit) {
        val appContext = context.applicationContext
        val audioManager = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val devices = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).toList()

        val nowPlaying = readNowPlaying(appContext)
        val timeStr = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date())

        val usbDevice = devices.firstOrNull {
            it.type == AudioDeviceInfo.TYPE_USB_DEVICE ||
                it.type == AudioDeviceInfo.TYPE_USB_HEADSET ||
                it.type == AudioDeviceInfo.TYPE_USB_ACCESSORY
        }

        val btA2dpDevice = devices.firstOrNull {
            it.type == AudioDeviceInfo.TYPE_BLUETOOTH_A2DP
        }

        val bleAudioDevice = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            devices.firstOrNull {
                it.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                    it.type == AudioDeviceInfo.TYPE_BLE_SPEAKER ||
                    it.type == AudioDeviceInfo.TYPE_BLE_BROADCAST
            }
        } else {
            null
        }

        val wiredDevice = devices.firstOrNull {
            it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                it.type == AudioDeviceInfo.TYPE_LINE_ANALOG ||
                it.type == AudioDeviceInfo.TYPE_LINE_DIGITAL ||
                it.type == AudioDeviceInfo.TYPE_HDMI
        }

        // Priority: USB-C DAC -> Bluetooth A2DP -> BLE Audio -> Wired -> Speaker
        when {
            usbDevice != null -> {
                inspectUsbWithShizuku(appContext, audioManager, usbDevice, nowPlaying, timeStr, onResult)
            }

            btA2dpDevice != null -> {
                inspectBluetoothA2dp(appContext, btA2dpDevice, nowPlaying, timeStr, onResult)
            }

            bleAudioDevice != null -> {
                val name = bleAudioDevice.productName?.toString()?.ifBlank { "Bluetooth LE Audio" }
                    ?: "Bluetooth LE Audio"
                val rates = formatSampleRates(bleAudioDevice.sampleRates)
                val bits = formatEncodings(bleAudioDevice.encodings)
                onResult(
                    AudioQualitySnapshot(
                        outputBadge = "BT LE",
                        deviceName = name,
                        primaryQuality = "LC3 / LE Audio",
                        secondaryDetails = listOfNotNull(
                            rates.takeIf { it.isNotBlank() },
                            bits.takeIf { it.isNotBlank() }
                        ).joinToString(" · ").ifBlank { "Conectado vía LE Audio" },
                        nowPlaying = nowPlaying,
                        updatedTime = timeStr
                    )
                )
            }

            wiredDevice != null -> {
                val name = wiredDevice.productName?.toString()?.ifBlank { "Audífonos / Jack" }
                    ?: "Audífonos / Jack"
                val rates = formatSampleRates(wiredDevice.sampleRates)
                val bits = formatEncodings(wiredDevice.encodings)
                val sysRate = audioManager.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)
                    ?.toIntOrNull()
                val primary = if (sysRate != null) {
                    "${formatHz(sysRate)} · Salida analógica"
                } else {
                    "Salida por cable"
                }
                onResult(
                    AudioQualitySnapshot(
                        outputBadge = "CABLE",
                        deviceName = name,
                        primaryQuality = primary,
                        secondaryDetails = listOfNotNull(
                            rates.takeIf { it.isNotBlank() }?.let { "Soportado: $it" },
                            bits.takeIf { it.isNotBlank() }
                        ).joinToString(" · ").ifBlank { "Audio alámbrico" },
                        nowPlaying = nowPlaying,
                        updatedTime = timeStr
                    )
                )
            }

            else -> {
                val sysRate = audioManager.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)
                    ?.toIntOrNull() ?: 48000
                val frames = audioManager.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER)
                val detail = buildString {
                    append("Mezclador del sistema")
                    if (!frames.isNullOrBlank()) {
                        append(" · Buffer $frames frames")
                    }
                    if (audioManager.isMusicActive) {
                        append(" · Reproduciendo")
                    }
                }
                onResult(
                    AudioQualitySnapshot(
                        outputBadge = "ALTAVOZ",
                        deviceName = "Altavoz del dispositivo",
                        primaryQuality = "${formatHz(sysRate)} · Sistema",
                        secondaryDetails = detail,
                        nowPlaying = nowPlaying,
                        updatedTime = timeStr
                    )
                )
            }
        }
    }

    private fun inspectUsbWithShizuku(
        context: Context,
        audioManager: AudioManager,
        device: AudioDeviceInfo,
        nowPlaying: String,
        timeStr: String,
        onResult: (AudioQualitySnapshot) -> Unit
    ) {
        val base = buildUsbSnapshot(audioManager, device, nowPlaying, timeStr)
        if (!ShizukuAudioReader.hasShizukuPermission()) {
            onResult(base)
            return
        }

        ShizukuAudioReader.readAudioFlingerAsync(
            context = context,
            preferUsb = true,
            preferBt = false
        ) { af ->
            if (af?.sampleRateHz == null) {
                onResult(base)
                return@readAudioFlingerAsync
            }

            val rateStr = formatHz(af.sampleRateHz)
            val bitsStr = normalizeAfBits(af.halFormatLabel ?: af.formatLabel)
            val isBitPerfect = af.flags?.contains("BIT_PERFECT", ignoreCase = true) == true
            val isDirect = af.threadType.equals("DIRECT", ignoreCase = true) ||
                af.flags?.contains("DIRECT", ignoreCase = true) == true
            val isHiRes = af.sampleRateHz >= 88200
            val modeTag = when {
                isBitPerfect -> "BIT-PERFECT"
                isDirect -> "DIRECT"
                af.isStandby -> "En espera"
                isHiRes -> "Hi-Res"
                else -> "En vivo"
            }

            val primary = listOfNotNull(rateStr, bitsStr, modeTag).joinToString(" · ")

            val extraParts = mutableListOf<String>()
            if (af.trackSampleRateHz != null) {
                if (af.trackSampleRateHz == af.sampleRateHz) {
                    extraParts.add("Sin resampleo")
                } else {
                    extraParts.add("Resampleado (${formatHz(af.trackSampleRateHz)} → $rateStr)")
                }
            }
            af.channelLabel?.let { extraParts.add(it) }
            af.latencyMs?.let { extraParts.add("${it} ms") }

            val ratesText = formatSampleRates(device.sampleRates)
            if (ratesText.isNotBlank()) extraParts.add("DAC: $ratesText")

            val secondary = extraParts.joinToString(" · ").ifBlank { base.secondaryDetails }

            onResult(
                base.copy(
                    primaryQuality = primary,
                    secondaryDetails = secondary
                )
            )
        }
    }

    private fun normalizeAfBits(rawFormat: String?): String? {
        if (rawFormat.isNullOrBlank()) return null
        val lower = rawFormat.lowercase()
        return when {
            lower.contains("float") -> "32-bit Float"
            lower.contains("8.24") || lower.contains("24-bit") || lower.contains("24_bit") -> "24-bit"
            lower.contains("32-bit") || lower.contains("32_bit") -> "32-bit"
            lower.contains("16-bit") || lower.contains("16_bit") -> "16-bit"
            lower.contains("dsd") -> "DSD"
            else -> rawFormat.replace("PCM ", "").trim().takeIf { it.isNotBlank() }
        }
    }

    private fun buildUsbSnapshot(
        audioManager: AudioManager,
        device: AudioDeviceInfo,
        nowPlaying: String,
        timeStr: String
    ): AudioQualitySnapshot {
        val name = device.productName?.toString()?.ifBlank { "DAC / Audio USB-C" }
            ?: "DAC / Audio USB-C"

        val maxRate = device.sampleRates.maxOrNull()
        val ratesText = formatSampleRates(device.sampleRates)
        val bitsText = formatEncodings(device.encodings)

        var mixerLine: String? = null
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            try {
                val mediaAttrs = AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
                val mixerAttrs = audioManager.getPreferredMixerAttributes(mediaAttrs, device)
                if (mixerAttrs != null) {
                    val fmt = mixerAttrs.format
                    val rate = formatHz(fmt.sampleRate)
                    val enc = formatSingleEncoding(fmt.encoding) ?: "PCM"
                    mixerLine = "Mixer activo: $rate / $enc"
                }
            } catch (_: Throwable) {
                // Ignore if device/ROM doesn't expose mixer attributes
            }
        }

        val primary = when {
            mixerLine != null -> mixerLine.removePrefix("Mixer activo: ")
            maxRate != null -> "Hasta ${formatHz(maxRate)} · USB DAC"
            else -> "Audio USB-C conectado"
        }

        val secondaryParts = mutableListOf<String>()
        if (ratesText.isNotBlank()) secondaryParts.add("DAC: $ratesText")
        if (bitsText.isNotBlank()) secondaryParts.add(bitsText)
        if (secondaryParts.isEmpty()) {
            secondaryParts.add("Dispositivo de audio USB-C")
        }

        return AudioQualitySnapshot(
            outputBadge = "USB-C",
            deviceName = name,
            primaryQuality = primary,
            secondaryDetails = secondaryParts.joinToString(" · "),
            nowPlaying = nowPlaying,
            updatedTime = timeStr
        )
    }

    private fun inspectBluetoothA2dp(
        context: Context,
        a2dpDeviceInfo: AudioDeviceInfo,
        nowPlaying: String,
        timeStr: String,
        onResult: (AudioQualitySnapshot) -> Unit
    ) {
        val fallbackName = a2dpDeviceInfo.productName?.toString()?.ifBlank { "Bluetooth A2DP" }
            ?: "Bluetooth A2DP"

        if (!hasBluetoothPermission(context)) {
            onResult(
                AudioQualitySnapshot(
                    outputBadge = "BLUETOOTH",
                    deviceName = fallbackName,
                    primaryQuality = "Permiso Bluetooth requerido",
                    secondaryDetails = "Abre la app y concede 'Dispositivos cercanos' para ver el códec",
                    nowPlaying = nowPlaying,
                    updatedTime = timeStr
                )
            )
            return
        }

        val btManager = context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
        val adapter: BluetoothAdapter? = btManager?.adapter
        if (adapter == null || !adapter.isEnabled) {
            onResult(
                AudioQualitySnapshot(
                    outputBadge = "BLUETOOTH",
                    deviceName = fallbackName,
                    primaryQuality = "Bluetooth conectado",
                    secondaryDetails = "No se pudo consultar el adaptador",
                    nowPlaying = nowPlaying,
                    updatedTime = timeStr
                )
            )
            return
        }

        try {
            adapter.getProfileProxy(
                context,
                object : BluetoothProfile.ServiceListener {
                    override fun onServiceConnected(profile: Int, proxy: BluetoothProfile?) {
                        var snapshot: AudioQualitySnapshot? = null
                        var resolvedDeviceName = fallbackName
                        try {
                            val a2dp = proxy as? BluetoothA2dp
                            val connected = a2dp?.connectedDevices.orEmpty()
                            val activeDevice = connected.firstOrNull {
                                it.name == fallbackName
                            } ?: connected.firstOrNull()

                            val deviceName = activeDevice?.name?.ifBlank { fallbackName } ?: fallbackName
                            resolvedDeviceName = deviceName
                            val codecStatus = getCodecStatusViaReflection(a2dp, activeDevice)
                            val codecConfig = codecStatus?.codecConfig

                            if (codecConfig != null) {
                                val codecName = mapCodecName(codecConfig.codecType)
                                val rateStr = mapBtSampleRate(codecConfig.sampleRate)
                                val bitsStr = mapBtBitsPerSample(codecConfig.bitsPerSample)
                                val chStr = mapBtChannelMode(codecConfig.channelMode)
                                val ldacBitrate = mapLdacQuality(codecConfig.codecType, codecConfig.codecSpecific1)

                                val primary = listOfNotNull(codecName, rateStr, bitsStr)
                                    .joinToString(" · ")
                                val secondary = listOfNotNull(chStr, ldacBitrate)
                                    .joinToString(" · ")
                                    .ifBlank { "A2DP activo" }

                                snapshot = AudioQualitySnapshot(
                                    outputBadge = "BLUETOOTH",
                                    deviceName = deviceName,
                                    primaryQuality = primary,
                                    secondaryDetails = secondary,
                                    nowPlaying = nowPlaying,
                                    updatedTime = timeStr
                                )
                            }
                        } catch (_: SecurityException) {
                            snapshot = AudioQualitySnapshot(
                                outputBadge = "BLUETOOTH",
                                deviceName = fallbackName,
                                primaryQuality = "Permiso Bluetooth requerido",
                                secondaryDetails = "Concede 'Dispositivos cercanos' en la app",
                                nowPlaying = nowPlaying,
                                updatedTime = timeStr
                            )
                        } catch (_: Throwable) {
                            // Will try Shizuku fallback below
                        } finally {
                            if (proxy != null) {
                                adapter.closeProfileProxy(BluetoothProfile.A2DP, proxy)
                            }
                        }

                        if (snapshot != null) {
                            onResult(snapshot)
                        } else if (ShizukuAudioReader.hasShizukuPermission()) {
                            ShizukuAudioReader.readBluetoothCodecAsync(context) { bt ->
                                if (bt != null) {
                                    val primary = listOfNotNull(
                                        bt.codecName,
                                        bt.sampleRate,
                                        bt.bitsPerSample
                                    ).joinToString(" · ")
                                    val secondary = listOfNotNull(
                                        bt.channelMode,
                                        "Leído vía Shizuku"
                                    ).joinToString(" · ")
                                    onResult(
                                        AudioQualitySnapshot(
                                            outputBadge = "BLUETOOTH",
                                            deviceName = resolvedDeviceName,
                                            primaryQuality = primary,
                                            secondaryDetails = secondary,
                                            nowPlaying = nowPlaying,
                                            updatedTime = timeStr
                                        )
                                    )
                                } else {
                                    onResult(
                                        AudioQualitySnapshot(
                                            outputBadge = "BLUETOOTH",
                                            deviceName = resolvedDeviceName,
                                            primaryQuality = "A2DP conectado",
                                            secondaryDetails = "El dispositivo no reportó detalles del códec",
                                            nowPlaying = nowPlaying,
                                            updatedTime = timeStr
                                        )
                                    )
                                }
                            }
                        } else {
                            onResult(
                                AudioQualitySnapshot(
                                    outputBadge = "BLUETOOTH",
                                    deviceName = resolvedDeviceName,
                                    primaryQuality = "A2DP conectado",
                                    secondaryDetails = "Activa Shizuku para leer códec en Android 17",
                                    nowPlaying = nowPlaying,
                                    updatedTime = timeStr
                                )
                            )
                        }
                    }

                    override fun onServiceDisconnected(profile: Int) {}
                },
                BluetoothProfile.A2DP
            )
        } catch (_: Throwable) {
            onResult(
                AudioQualitySnapshot(
                    outputBadge = "BLUETOOTH",
                    deviceName = fallbackName,
                    primaryQuality = "Bluetooth A2DP",
                    secondaryDetails = "Error al consultar perfil A2DP",
                    nowPlaying = nowPlaying,
                    updatedTime = timeStr
                )
            )
        }
    }

    private fun getCodecStatusViaReflection(
        a2dp: BluetoothA2dp?,
        device: BluetoothDevice?
    ): BluetoothCodecStatus? {
        if (a2dp == null || device == null) return null
        return try {
            val method = a2dp.javaClass.getMethod("getCodecStatus", BluetoothDevice::class.java)
            method.invoke(a2dp, device) as? BluetoothCodecStatus
        } catch (_: Throwable) {
            try {
                val methodNoArg = a2dp.javaClass.getMethod("getCodecStatus")
                methodNoArg.invoke(a2dp) as? BluetoothCodecStatus
            } catch (_: Throwable) {
                null
            }
        }
    }

    private fun readNowPlaying(context: Context): String {
        if (!hasNotificationAccess(context)) {
            return "♪ Activa acceso a notificaciones para ver pista"
        }
        return try {
            val msm = context.getSystemService(Context.MEDIA_SESSION_SERVICE) as MediaSessionManager
            val component = ComponentName(context, AudioNotificationListener::class.java)
            val controllers: List<MediaController> = msm.getActiveSessions(component)
            val active = controllers.firstOrNull {
                it.playbackState?.state == PlaybackState.STATE_PLAYING
            } ?: controllers.firstOrNull()

            if (active == null) {
                "♪ Sin reproducción activa"
            } else {
                val appLabel = friendlyAppName(context, active.packageName)
                val meta = active.metadata
                val title = meta?.getString(MediaMetadata.METADATA_KEY_TITLE)
                val artist = meta?.getString(MediaMetadata.METADATA_KEY_ARTIST)
                val isPlaying = active.playbackState?.state == PlaybackState.STATE_PLAYING
                val icon = if (isPlaying) "▶" else "⏸"

                when {
                    !title.isNullOrBlank() && !artist.isNullOrBlank() ->
                        "$icon $appLabel: $title · $artist"
                    !title.isNullOrBlank() ->
                        "$icon $appLabel: $title"
                    else ->
                        "$icon $appLabel"
                }
            }
        } catch (_: SecurityException) {
            "♪ Activa acceso a notificaciones para ver pista"
        } catch (_: Throwable) {
            "♪ Sin reproducción activa"
        }
    }

    private fun friendlyAppName(context: Context, packageName: String): String {
        return when (packageName) {
            "com.apple.android.music" -> "Apple Music"
            "com.spotify.music" -> "Spotify"
            "com.aspiro.tidal" -> "TIDAL"
            "com.google.android.apps.youtube.music" -> "YT Music"
            "com.amazon.mp3" -> "Amazon Music"
            "deezer.android.app" -> "Deezer"
            else -> try {
                val pm = context.packageManager
                val appInfo = pm.getApplicationInfo(packageName, 0)
                pm.getApplicationLabel(appInfo).toString()
            } catch (_: Throwable) {
                packageName.substringAfterLast('.')
            }
        }
    }

    private fun formatHz(hz: Int): String {
        return if (hz % 1000 == 0) {
            "${hz / 1000} kHz"
        } else {
            String.format(Locale.US, "%.1f kHz", hz / 1000.0)
        }
    }

    private fun formatSampleRates(rates: IntArray): String {
        if (rates.isEmpty()) return ""
        val sorted = rates.distinct().sorted()
        return if (sorted.size <= 4) {
            sorted.joinToString(" / ") { formatHz(it) }
        } else {
            "${formatHz(sorted.first())} – ${formatHz(sorted.last())}"
        }
    }

    private fun formatEncodings(encodings: IntArray): String {
        if (encodings.isEmpty()) return ""
        val labels = encodings.toList().mapNotNull { formatSingleEncoding(it) }.distinct()
        return labels.joinToString(", ")
    }

    private fun formatSingleEncoding(encoding: Int): String? {
        return when (encoding) {
            AudioFormat.ENCODING_PCM_16BIT -> "16-bit"
            AudioFormat.ENCODING_PCM_8BIT -> "8-bit"
            AudioFormat.ENCODING_PCM_FLOAT -> "32-bit Float"
            AudioFormat.ENCODING_PCM_24BIT_PACKED -> "24-bit"
            AudioFormat.ENCODING_PCM_32BIT -> "32-bit"
            AudioFormat.ENCODING_DSD -> "DSD"
            else -> null
        }
    }

    private fun mapCodecName(codecType: Int): String {
        return when (codecType) {
            BluetoothCodecConfig.SOURCE_CODEC_TYPE_SBC -> "SBC"
            BluetoothCodecConfig.SOURCE_CODEC_TYPE_AAC -> "AAC"
            BluetoothCodecConfig.SOURCE_CODEC_TYPE_APTX -> "aptX"
            BluetoothCodecConfig.SOURCE_CODEC_TYPE_APTX_HD -> "aptX HD"
            BluetoothCodecConfig.SOURCE_CODEC_TYPE_LDAC -> "LDAC"
            BluetoothCodecConfig.SOURCE_CODEC_TYPE_LC3 -> "LC3"
            BluetoothCodecConfig.SOURCE_CODEC_TYPE_OPUS -> "Opus"
            else -> "Códec #$codecType"
        }
    }

    private fun mapBtSampleRate(sampleRate: Int): String? {
        return when (sampleRate) {
            BluetoothCodecConfig.SAMPLE_RATE_44100 -> "44.1 kHz"
            BluetoothCodecConfig.SAMPLE_RATE_48000 -> "48 kHz"
            BluetoothCodecConfig.SAMPLE_RATE_88200 -> "88.2 kHz"
            BluetoothCodecConfig.SAMPLE_RATE_96000 -> "96 kHz"
            BluetoothCodecConfig.SAMPLE_RATE_176400 -> "176.4 kHz"
            BluetoothCodecConfig.SAMPLE_RATE_192000 -> "192 kHz"
            else -> null
        }
    }

    private fun mapBtBitsPerSample(bits: Int): String? {
        return when (bits) {
            BluetoothCodecConfig.BITS_PER_SAMPLE_16 -> "16-bit"
            BluetoothCodecConfig.BITS_PER_SAMPLE_24 -> "24-bit"
            BluetoothCodecConfig.BITS_PER_SAMPLE_32 -> "32-bit"
            else -> null
        }
    }

    private fun mapBtChannelMode(mode: Int): String? {
        return when (mode) {
            BluetoothCodecConfig.CHANNEL_MODE_MONO -> "Mono"
            BluetoothCodecConfig.CHANNEL_MODE_STEREO -> "Estéreo"
            else -> null
        }
    }

    private fun mapLdacQuality(codecType: Int, specific1: Long): String? {
        if (codecType != BluetoothCodecConfig.SOURCE_CODEC_TYPE_LDAC) return null
        return when (specific1) {
            1000L -> "990 kbps (Calidad)"
            1001L -> "660 kbps (Normal)"
            1002L -> "330 kbps (Conexión)"
            1003L -> "Adaptativo (ABR)"
            else -> null
        }
    }
}
