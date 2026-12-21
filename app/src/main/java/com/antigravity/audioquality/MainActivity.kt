package com.antigravity.audioquality

import android.Manifest
import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Intent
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
import androidx.appcompat.app.AppCompatActivity

class MainActivity : AppCompatActivity() {

    private lateinit var previewBadge: TextView
    private lateinit var previewDevice: TextView
    private lateinit var previewPrimary: TextView
    private lateinit var previewSecondary: TextView
    private lateinit var previewNowPlaying: TextView
    private lateinit var tvBtStatus: TextView
    private lateinit var tvNotifStatus: TextView
    private lateinit var btnGrantBt: Button

    private var audioManager: AudioManager? = null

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
        btnGrantBt = findViewById(R.id.btn_grant_bt)

        audioManager = getSystemService(AUDIO_SERVICE) as? AudioManager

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
