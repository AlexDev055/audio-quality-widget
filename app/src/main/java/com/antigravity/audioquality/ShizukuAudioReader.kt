package com.antigravity.audioquality

import android.content.ComponentName
import android.content.Context
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.IBinder
import rikka.shizuku.Shizuku
import java.util.concurrent.Executors

data class AudioFlingerInfo(
    val deviceTypeLabel: String,
    val threadType: String?,
    val sampleRateHz: Int?,
    val formatLabel: String?,
    val halFormatLabel: String?,
    val channelLabel: String?,
    val latencyMs: Int?,
    val flags: String?,
    val isStandby: Boolean,
    val trackSampleRateHz: Int?,
    val activeTracksCount: Int?
)

data class BtDumpsysCodec(
    val codecName: String,
    val sampleRate: String?,
    val bitsPerSample: String?,
    val channelMode: String?
)

object ShizukuAudioReader {

    private val executor = Executors.newSingleThreadExecutor()

    @Volatile
    private var shellService: IShellService? = null

    @Volatile
    private var bindingInProgress = false

    private val pendingCallbacks = mutableListOf<(IShellService?) -> Unit>()

    fun isShizukuRunning(): Boolean {
        return try {
            Shizuku.pingBinder()
        } catch (_: Throwable) {
            false
        }
    }

    fun hasShizukuPermission(): Boolean {
        if (!isShizukuRunning()) return false
        return try {
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        } catch (_: Throwable) {
            false
        }
    }

    fun requestPermission(requestCode: Int = 1001) {
        if (!isShizukuRunning()) return
        try {
            if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
                Shizuku.requestPermission(requestCode)
            }
        } catch (_: Throwable) {
        }
    }

    private fun withShellService(context: Context, callback: (IShellService?) -> Unit) {
        if (!hasShizukuPermission()) {
            callback(null)
            return
        }

        val existing = shellService
        if (existing != null && existing.asBinder().pingBinder()) {
            callback(existing)
            return
        }

        synchronized(pendingCallbacks) {
            pendingCallbacks.add(callback)
            if (bindingInProgress) return
            bindingInProgress = true
        }

        val args = Shizuku.UserServiceArgs(
            ComponentName(context.packageName, ShellUserService::class.java.name)
        )
            .daemon(false)
            .processNameSuffix("audio_shell")
            .debuggable(BuildConfig.DEBUG)
            .version(BuildConfig.VERSION_CODE)

        val connection = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                val svc = if (service != null && service.pingBinder()) {
                    IShellService.Stub.asInterface(service)
                } else {
                    null
                }
                shellService = svc
                val toNotify: List<(IShellService?) -> Unit>
                synchronized(pendingCallbacks) {
                    bindingInProgress = false
                    toNotify = pendingCallbacks.toList()
                    pendingCallbacks.clear()
                }
                toNotify.forEach { it(svc) }
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                shellService = null
                synchronized(pendingCallbacks) {
                    bindingInProgress = false
                }
            }
        }

        try {
            Shizuku.bindUserService(args, connection)
        } catch (_: Throwable) {
            val toNotify: List<(IShellService?) -> Unit>
            synchronized(pendingCallbacks) {
                bindingInProgress = false
                toNotify = pendingCallbacks.toList()
                pendingCallbacks.clear()
            }
            toNotify.forEach { it(null) }
        }
    }

    fun readAudioFlingerAsync(
        context: Context,
        preferUsb: Boolean,
        preferBt: Boolean,
        onResult: (AudioFlingerInfo?) -> Unit
    ) {
        withShellService(context.applicationContext) { svc ->
            if (svc == null) {
                onResult(null)
                return@withShellService
            }
            executor.execute {
                val raw = try {
                    svc.exec("dumpsys media.audio_flinger")
                } catch (_: Throwable) {
                    ""
                }
                onResult(parseAudioFlinger(raw, preferUsb, preferBt))
            }
        }
    }

    fun readBluetoothCodecAsync(
        context: Context,
        onResult: (BtDumpsysCodec?) -> Unit
    ) {
        withShellService(context.applicationContext) { svc ->
            if (svc == null) {
                onResult(null)
                return@withShellService
            }
            executor.execute {
                val raw = try {
                    svc.exec("dumpsys bluetooth_manager | grep -iE 'codec|a2dp|sampleRate|bitsPerSample|channelMode' | head -n 120")
                } catch (_: Throwable) {
                    ""
                }
                onResult(parseBluetoothDumpsys(raw))
            }
        }
    }

    fun readRawDiagnosticAsync(context: Context, onResult: (String) -> Unit) {
        withShellService(context.applicationContext) { svc ->
            if (svc == null) {
                onResult("Shizuku no está conectado o sin permiso.")
                return@withShellService
            }
            executor.execute {
                val af = try {
                    svc.exec("dumpsys media.audio_flinger | grep -iE 'Output thread|Sample rate:|Format:|Output device:|Standby:|Flags:|Tracks of|Active tracks|Name|Client|bit_perfect' | head -n 120")
                } catch (t: Throwable) {
                    "Error: ${t.message}"
                }
                val bt = try {
                    svc.exec("dumpsys bluetooth_manager | grep -iE 'mCurrentCodecConfig|codecName|codecType|sampleRate|bitsPerSample' | head -n 30")
                } catch (_: Throwable) {
                    ""
                }
                val combined = buildString {
                    append("=== AudioFlinger ===\n")
                    append(af.ifBlank { "(sin salida)" })
                    if (bt.isNotBlank()) {
                        append("\n\n=== Bluetooth Codec ===\n")
                        append(bt)
                    }
                }
                onResult(combined)
            }
        }
    }

    private fun parseAudioFlinger(
        raw: String,
        preferUsb: Boolean,
        preferBt: Boolean
    ): AudioFlingerInfo? {
        if (raw.isBlank()) return null

        val blocks = raw.split(Regex("(?=(?:- )?Output thread )"))
            .filter { it.startsWith("Output thread ") || it.startsWith("- Output thread ") }

        if (blocks.isEmpty()) return null

        val parsed = blocks.map { block ->
            val deviceMatch = Regex("""Output device:.*?\(([^)]+)\)""").find(block)
            val deviceLabel = deviceMatch?.groupValues?.get(1)?.trim() ?: ""

            val threadTypeMatch = Regex("""type \d+ \(([^)]+)\)""").find(block)
            val threadType = threadTypeMatch?.groupValues?.get(1)?.trim()

            val rateMatch = Regex("""Sample rate:\s*(\d+)\s*Hz""").find(block)
            val sampleRate = rateMatch?.groupValues?.get(1)?.toIntOrNull()

            val formatMatch = Regex("""(?<!HAL )Format:\s*0x[0-9a-fA-F]+\s*\(([^)]+)\)""").find(block)
            val format = formatMatch?.groupValues?.get(1)?.trim()

            val halFormatMatch = Regex("""HAL format:\s*0x[0-9a-fA-F]+\s*\(([^)]+)\)""").find(block)
            val halFormat = halFormatMatch?.groupValues?.get(1)?.trim()

            val channelCountMatch = Regex("""Channel count:\s*(\d+)""").find(block)
            val channelMaskMatch = Regex("""Channel mask:.*?\(([^)]+)\)""").find(block)
            val channelLabel = when {
                channelMaskMatch?.groupValues?.get(1)?.contains("STEREO", ignoreCase = true) == true -> "Estéreo"
                channelMaskMatch?.groupValues?.get(1)?.contains("MONO", ignoreCase = true) == true -> "Mono"
                channelCountMatch != null -> "${channelCountMatch.groupValues[1]} ch"
                else -> null
            }

            val latencyMatch = Regex("""Latency:\s*(\d+)\s*ms""").find(block)
            val latencyMs = latencyMatch?.groupValues?.get(1)?.toIntOrNull()

            val standbyMatch = Regex("""Standby:\s*(yes|no)""", RegexOption.IGNORE_CASE).find(block)
            val isStandby = standbyMatch?.groupValues?.get(1)?.equals("yes", ignoreCase = true) ?: true

            val flagsMatch = Regex("""Flags:\s*([^\n]+)""").find(block)
            val flags = flagsMatch?.groupValues?.get(1)?.trim()

            val activeTracksMatch = Regex("""activeTracks:(\d+)|(\d+)\s+active tracks""", RegexOption.IGNORE_CASE).find(block)
            val activeTracksCount = (activeTracksMatch?.groupValues?.get(1)?.takeIf { it.isNotBlank() }
                ?: activeTracksMatch?.groupValues?.get(2)?.takeIf { it.isNotBlank() })?.toIntOrNull()

            // Try to find active track sample rate inside the thread block
            val trackRateMatch = Regex("""\s(\d{4,6})\s+(?:PCM|0x)""").find(block)
            val trackRate = trackRateMatch?.groupValues?.get(1)?.toIntOrNull()

            AudioFlingerInfo(
                deviceTypeLabel = deviceLabel,
                threadType = threadType,
                sampleRateHz = sampleRate,
                formatLabel = format,
                halFormatLabel = halFormat,
                channelLabel = channelLabel,
                latencyMs = latencyMs,
                flags = flags,
                isStandby = isStandby,
                trackSampleRateHz = trackRate,
                activeTracksCount = activeTracksCount
            )
        }

        // Pick best matching thread: active tracks > not standby > device match
        val withTracks = parsed.filter { (it.activeTracksCount ?: 0) > 0 }
        val activeThreads = withTracks.ifEmpty { parsed.filter { !it.isStandby } }
        val pool = activeThreads.ifEmpty { parsed }

        return when {
            preferUsb -> pool.firstOrNull {
                it.deviceTypeLabel.contains("USB", ignoreCase = true)
            } ?: pool.firstOrNull {
                it.threadType.equals("DIRECT", ignoreCase = true)
            } ?: pool.firstOrNull()
            preferBt -> pool.firstOrNull {
                it.deviceTypeLabel.contains("BLUETOOTH", ignoreCase = true) ||
                    it.deviceTypeLabel.contains("A2DP", ignoreCase = true) ||
                    it.deviceTypeLabel.contains("BLE", ignoreCase = true)
            } ?: pool.firstOrNull()
            else -> pool.firstOrNull()
        }
    }

    private fun parseBluetoothDumpsys(raw: String): BtDumpsysCodec? {
        if (raw.isBlank()) return null

        // Strictly prioritize mCurrentCodecConfig (avoid matching mCodecsLocalCapabilities)
        val lines = raw.lines()
        val line = lines.firstOrNull { it.contains("mCurrentCodecConfig", ignoreCase = true) }
            ?: lines.firstOrNull {
                !it.contains("Capabilities", ignoreCase = true) &&
                    (it.contains("codecName", ignoreCase = true) || it.contains("codecType:", ignoreCase = true))
            }
            ?: return null

        val codecName = Regex("""codecName:([^,\s}]+)""").find(line)?.groupValues?.get(1)
            ?: Regex("""codecType:([^,\s}]+)""").find(line)?.groupValues?.get(1)
            ?: Regex("""(LDAC|APTX_HD|APTX_ADAPTIVE|APTX|LHDC|AAC|SBC|LC3|OPUS)""", RegexOption.IGNORE_CASE)
                .find(line)?.groupValues?.get(1)
            ?: return null

        val sampleRateRaw = Regex("""sampleRate:([^,\s}]+)""").find(line)?.groupValues?.get(1)
        val bitsRaw = Regex("""bitsPerSample:([^,\s}]+)""").find(line)?.groupValues?.get(1)
        val channelRaw = Regex("""channelMode:([^,\s}]+)""").find(line)?.groupValues?.get(1)

        val cleanRate = sampleRateRaw?.replace("SAMPLE_RATE_", "")?.let {
            val hz = it.toIntOrNull()
            if (hz != null) {
                if (hz % 1000 == 0) "${hz / 1000} kHz" else "${hz / 1000.0} kHz"
            } else it
        }
        val cleanBits = bitsRaw?.replace("BITS_PER_SAMPLE_", "")?.let {
            if (it.all { ch -> ch.isDigit() }) "$it-bit" else it
        }
        val cleanChannel = channelRaw?.replace("CHANNEL_MODE_", "")

        return BtDumpsysCodec(
            codecName = codecName.uppercase(),
            sampleRate = cleanRate,
            bitsPerSample = cleanBits,
            channelMode = cleanChannel
        )
    }
}
