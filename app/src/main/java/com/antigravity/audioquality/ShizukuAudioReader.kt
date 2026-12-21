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
    val sampleRateHz: Int?,
    val formatLabel: String?,
    val flags: String?,
    val isStandby: Boolean,
    val trackSampleRateHz: Int?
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

        val blocks = raw.split(Regex("(?=Output thread )"))
            .filter { it.startsWith("Output thread ") }

        if (blocks.isEmpty()) return null

        val parsed = blocks.map { block ->
            val deviceMatch = Regex("""Output device:.*?\(([^)]+)\)""").find(block)
            val deviceLabel = deviceMatch?.groupValues?.get(1)?.trim() ?: ""

            val rateMatch = Regex("""Sample rate:\s*(\d+)\s*Hz""").find(block)
            val sampleRate = rateMatch?.groupValues?.get(1)?.toIntOrNull()

            val formatMatch = Regex("""Format:\s*0x[0-9a-fA-F]+\s*\(([^)]+)\)""").find(block)
            val format = formatMatch?.groupValues?.get(1)?.trim()

            val standbyMatch = Regex("""Standby:\s*(yes|no)""", RegexOption.IGNORE_CASE).find(block)
            val isStandby = standbyMatch?.groupValues?.get(1)?.equals("yes", ignoreCase = true) ?: true

            val flagsMatch = Regex("""Flags:\s*([^\n]+)""").find(block)
            val flags = flagsMatch?.groupValues?.get(1)?.trim()

            // Try to find active track sample rate inside the thread block
            val trackRateMatch = Regex("""\s(\d{4,6})\s+PCM""").find(block)
            val trackRate = trackRateMatch?.groupValues?.get(1)?.toIntOrNull()

            AudioFlingerInfo(
                deviceTypeLabel = deviceLabel,
                sampleRateHz = sampleRate,
                formatLabel = format,
                flags = flags,
                isStandby = isStandby,
                trackSampleRateHz = trackRate
            )
        }

        // Pick best matching thread
        val activeThreads = parsed.filter { !it.isStandby }
        val pool = activeThreads.ifEmpty { parsed }

        return when {
            preferUsb -> pool.firstOrNull {
                it.deviceTypeLabel.contains("USB", ignoreCase = true)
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

        // Look for mCurrentCodecConfig or codecType/codecName
        val line = raw.lines().firstOrNull {
            it.contains("mCurrentCodecConfig", ignoreCase = true) ||
                it.contains("codecType:", ignoreCase = true) ||
                it.contains("codecName", ignoreCase = true)
        } ?: return null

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
