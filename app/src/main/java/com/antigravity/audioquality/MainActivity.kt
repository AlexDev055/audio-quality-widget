package com.antigravity.audioquality

import android.Manifest
import android.appwidget.AppWidgetManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import rikka.shizuku.Shizuku

class MainActivity : AppCompatActivity() {

    private lateinit var previewBadge: TextView
    private lateinit var previewDevice: TextView
    private lateinit var previewPrimary: TextView
    private lateinit var previewSecondary: TextView
    private lateinit var previewNowPlaying: TextView
    private lateinit var tvBtStatus: TextView
    private lateinit var tvNotifStatus: TextView
    private lateinit var tvShizukuStatus: TextView
    private lateinit var tvUsbMixerStatus: TextView
    private lateinit var btnGrantBt: Button
    private lateinit var btnGrantShizuku: Button

    private var audioManager: AudioManager? = null

    private val shizukuPermissionListener = Shizuku.OnRequestPermissionResultListener { _, grantResult ->
        runOnUiThread {
            updatePermissionLabels()
            refreshPreviewAndWidget()
            if (grantResult == PackageManager.PERMISSION_GRANTED) {
                Toast.makeText(this, "Shizuku autorizado ✓", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private val btPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        updatePermissionLabels()
        refreshPreviewAndWidget()
        if (!granted) {
            Toast.makeText(
                this,
                "Sin permiso Bluetooth no se puede leer el códec A2DP",
                Toast.LENGTH_SHORT
            ).show()
        }
    }

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>?) {
            refreshPreviewAndWidget()
        }

        override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>?) {
            refreshPreviewAndWidget()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        previewBadge = findViewById(R.id.preview_badge)
        previewDevice = findViewById(R.id.preview_device)
        previewPrimary = findViewById(R.id.preview_primary)
        previewSecondary = findViewById(R.id.preview_secondary)
        previewNowPlaying = findViewById(R.id.preview_now_playing)
        tvBtStatus = findViewById(R.id.tv_bt_perm_status)
        tvNotifStatus = findViewById(R.id.tv_notif_perm_status)
        tvShizukuStatus = findViewById(R.id.tv_shizuku_status)
        tvUsbMixerStatus = findViewById(R.id.tv_usb_mixer_status)
        btnGrantBt = findViewById(R.id.btn_grant_bt)
        btnGrantShizuku = findViewById(R.id.btn_grant_shizuku)

        audioManager = getSystemService(AUDIO_SERVICE) as? AudioManager

        Shizuku.addRequestPermissionResultListener(shizukuPermissionListener)

        findViewById<Button>(R.id.btn_app_refresh).setOnClickListener {
            refreshPreviewAndWidget()
        }

        findViewById<Button>(R.id.btn_pin_widget).setOnClickListener {
            pinWidgetToHomeScreen()
        }

        btnGrantBt.setOnClickListener {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                btPermissionLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
            } else {
                Toast.makeText(this, "No se requiere permiso adicional en esta versión", Toast.LENGTH_SHORT).show()
            }
        }

        findViewById<Button>(R.id.btn_grant_notif).setOnClickListener {
            startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS))
        }

        btnGrantShizuku.setOnClickListener {
            if (!ShizukuAudioReader.isShizukuRunning()) {
                Toast.makeText(
                    this,
                    "Abre la app de Shizuku e iníciala primero (Depuración inalámbrica).",
                    Toast.LENGTH_LONG
                ).show()
            } else {
                ShizukuAudioReader.requestPermission()
            }
        }

        findViewById<Button>(R.id.btn_raw_af).setOnClickListener {
            ShizukuAudioReader.readRawDiagnosticAsync(this) { raw ->
                runOnUiThread {
                    AlertDialog.Builder(this)
                        .setTitle("AudioFlinger / Códec (En vivo)")
                        .setMessage(raw)
                        .setNeutralButton("Copiar") { _, _ ->
                            val clipboard = getSystemService(CLIPBOARD_SERVICE) as ClipboardManager
                            clipboard.setPrimaryClip(ClipData.newPlainText("AudioFlinger", raw))
                            Toast.makeText(this, "Copiado al portapapeles", Toast.LENGTH_SHORT).show()
                        }
                        .setPositiveButton("Cerrar", null)
                        .show()
                }
            }
        }

        findViewById<Button>(R.id.btn_usb_mixer_test).setOnClickListener {
            showUsbMixerPicker()
        }

        findViewById<Button>(R.id.btn_usb_mixer_reset).setOnClickListener {
            val msg = UsbMixerHelper.applyMixerAndHoldDoor(this, null)
            tvUsbMixerStatus.text = msg
            refreshPreviewAndWidget()
        }
    }

    override fun onDestroy() {
        Shizuku.removeRequestPermissionResultListener(shizukuPermissionListener)
        UsbMixerHelper.stopSilentHold()
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        audioManager?.registerAudioDeviceCallback(deviceCallback, Handler(Looper.getMainLooper()))
        updatePermissionLabels()
        refreshPreviewAndWidget()
    }

    override fun onPause() {
        audioManager?.unregisterAudioDeviceCallback(deviceCallback)
        super.onPause()
    }

    private fun showUsbMixerPicker() {
        val options = UsbMixerHelper.getSupportedMixerLabels(this)
        if (options.isEmpty()) {
            Toast.makeText(
                this,
                "Conecta tu DAC USB-C (o el sistema no reportó perfiles de mixer).",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        val labels = options.map { it.first }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Perfiles de Mixer USB-C")
            .setItems(labels) { _, idx ->
                val chosen = options[idx].second
                val msg = UsbMixerHelper.applyMixerAndHoldDoor(this, chosen)
                tvUsbMixerStatus.text = msg
                refreshPreviewAndWidget()
            }
            .setNegativeButton("Cancelar", null)
            .show()
    }

    private fun updatePermissionLabels() {
        val btOk = AudioInspector.hasBluetoothPermission(this)
        if (btOk) {
            tvBtStatus.text = "Bluetooth (Dispositivos cercanos): Concedido ✓"
            tvBtStatus.setTextColor(Color.parseColor("#34D399"))
            btnGrantBt.isEnabled = false
            btnGrantBt.text = "Permiso concedido"
        } else {
            tvBtStatus.text = "Bluetooth (Dispositivos cercanos): Pendiente"
            tvBtStatus.setTextColor(Color.parseColor("#FBBF24"))
            btnGrantBt.isEnabled = true
            btnGrantBt.text = "Conceder permiso Bluetooth"
        }

        val notifOk = AudioInspector.hasNotificationAccess(this)
        if (notifOk) {
            tvNotifStatus.text = "Acceso a notificaciones: Concedido ✓"
            tvNotifStatus.setTextColor(Color.parseColor("#34D399"))
        } else {
            tvNotifStatus.text = "Acceso a notificaciones: Pendiente"
            tvNotifStatus.setTextColor(Color.parseColor("#FBBF24"))
        }

        when {
            !ShizukuAudioReader.isShizukuRunning() -> {
                tvShizukuStatus.text = "Shizuku: No iniciado"
                tvShizukuStatus.setTextColor(Color.parseColor("#FBBF24"))
                btnGrantShizuku.isEnabled = true
                btnGrantShizuku.text = "Conectar Shizuku"
            }
            !ShizukuAudioReader.hasShizukuPermission() -> {
                tvShizukuStatus.text = "Shizuku: Iniciado (falta permiso)"
                tvShizukuStatus.setTextColor(Color.parseColor("#FBBF24"))
                btnGrantShizuku.isEnabled = true
                btnGrantShizuku.text = "Autorizar Shizuku"
            }
            else -> {
                tvShizukuStatus.text = "Shizuku: Conectado y autorizado ✓"
                tvShizukuStatus.setTextColor(Color.parseColor("#34D399"))
                btnGrantShizuku.isEnabled = false
                btnGrantShizuku.text = "Shizuku activo"
            }
        }
    }

    private fun refreshPreviewAndWidget() {
        AudioInspector.inspectAsync(this) { snapshot ->
            runOnUiThread {
                previewBadge.text = snapshot.outputBadge
                previewDevice.text = snapshot.deviceName
                previewPrimary.text = snapshot.primaryQuality
                previewSecondary.text = snapshot.secondaryDetails
                previewNowPlaying.text = snapshot.nowPlaying
            }
        }
        AudioQualityWidgetProvider.refreshAllWidgets(this)
    }

    private fun pinWidgetToHomeScreen() {
        val appWidgetManager = AppWidgetManager.getInstance(this)
        val provider = ComponentName(this, AudioQualityWidgetProvider::class.java)
        if (appWidgetManager.isRequestPinAppWidgetSupported) {
            appWidgetManager.requestPinAppWidget(provider, null, null)
        } else {
            Toast.makeText(
                this,
                "Mantén presionada la pantalla de inicio -> Widgets -> Calidad de Audio",
                Toast.LENGTH_LONG
            ).show()
        }
    }
}
