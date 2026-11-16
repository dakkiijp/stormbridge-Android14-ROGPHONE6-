package com.example.stormbridge

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Binder
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import rikka.shizuku.Shizuku
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/** Owns USB and HID sessions independently of the monitor activity's lifecycle. */
class BridgeService : Service() {
    data class Snapshot(val state: GamepadState, val packets: Long, val hz: Long,
        val shizukuStatus: String, val usbStatus: String)

    inner class LocalBinder : Binder() {
        val service: BridgeService get() = this@BridgeService
    }

    private lateinit var usbManager: UsbManager
    private val inputInjector = InputInjector()
    private val handler = Handler(Looper.getMainLooper())
    private val listeners = linkedSetOf<(Snapshot) -> Unit>()
    @Volatile private var hasListeners = false
    @Volatile private var isShizukuReady = false
    @Volatile private var latestState = GamepadState(0, 0f, 0f, 0f, 0f, 0f, 0f)
    @Volatile private var readerGeneration = 0
    private var closed = false
    private var reader: XInputReader? = null
    private var activeDevice: UsbDevice? = null
    private val packetCount = AtomicLong()
    private val uiPending = AtomicBoolean()
    private var lastRateTime = SystemClock.elapsedRealtime()
    private var lastRateCount = 0L
    private var hz = 0L
    private var shizukuStatus = "Waiting for Shizuku..."
    private var usbStatus = "Looking for USB receiver..."

    private val binderReceived = Shizuku.OnBinderReceivedListener {
        handler.post { if (!closed) connectShizuku() }
    }
    private val binderDead = Shizuku.OnBinderDeadListener {
        handler.post {
            isShizukuReady = false
            shizukuStatus = "Shizuku disconnected (server stopped)."
            publish()
        }
    }
    private val permissionResult = Shizuku.OnRequestPermissionResultListener { code, result ->
        if (code == SHIZUKU_PERMISSION_REQUEST_CODE) handler.post {
            if (!closed) {
                if (result == PackageManager.PERMISSION_GRANTED) connectShizuku()
                else {
                    isShizukuReady = false
                    shizukuStatus = "Shizuku permission denied."
                    publish()
                }
            }
        }
    }

    private val usbReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val device = IntentCompat.getParcelableExtra(intent, UsbManager.EXTRA_DEVICE,
                UsbDevice::class.java)
            when (intent.action) {
                ACTION_USB_PERMISSION -> {
                    if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) {
                        // Re-enumerate: the permission dialog can outlive a detached device.
                        connectUsb()
                    } else {
                        usbStatus = "USB access permission denied."
                        publish()
                    }
                }
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> if (device?.isTarget() == true) connectUsb()
                UsbManager.ACTION_USB_DEVICE_DETACHED -> if (device?.isTarget() == true) {
                    stopReader()
                    usbStatus = "USB receiver removed (waiting for 0xE2B7:0x122C)."
                    publish()
                }
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        usbManager = getSystemService(UsbManager::class.java)
        Shizuku.addBinderReceivedListenerSticky(binderReceived)
        Shizuku.addBinderDeadListener(binderDead)
        Shizuku.addRequestPermissionResultListener(permissionResult)
        ContextCompat.registerReceiver(this, usbReceiver, IntentFilter().apply {
            addAction(ACTION_USB_PERMISSION)
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }, ContextCompat.RECEIVER_NOT_EXPORTED)
        connectShizuku()
        connectUsb()
    }

    override fun onBind(intent: Intent): IBinder = LocalBinder()

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopReadingByUser()
            return START_NOT_STICKY
        }
        // Promotion is requested after USB permission is granted, satisfying the
        // connectedDevice foreground-service prerequisite on Android 14 as well.
        val notifications = getSystemService(NotificationManager::class.java)
        notifications.createNotificationChannel(NotificationChannel(CHANNEL_ID,
            "Controller connection", NotificationManager.IMPORTANCE_LOW))
        val openApp = PendingIntent.getActivity(this, 0,
            Intent(this, MainActivity::class.java), PendingIntent.FLAG_UPDATE_CURRENT or
                PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(this, 1,
            Intent(this, BridgeService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        startForeground(1, Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setContentTitle("StormBridge controller bridge is running")
            .setContentText("Forwarding controller input to games. Tap to open controls.")
            .setContentIntent(openApp)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Stop bridge", stop).build())
            .build())
        return START_STICKY
    }

    fun addListener(listener: (Snapshot) -> Unit) {
        listeners.add(listener)
        hasListeners = true
        listener(snapshot())
    }

    fun removeListener(listener: (Snapshot) -> Unit) {
        listeners.remove(listener)
        hasListeners = listeners.isNotEmpty()
    }

    fun connectShizuku() {
        try {
            when {
                !Shizuku.pingBinder() -> {
                    isShizukuReady = false
                    shizukuStatus = "Shizuku is not running. Start it in the Shizuku app."
                }
                Shizuku.isPreV11() -> {
                    isShizukuReady = false
                    shizukuStatus = "Shizuku versions older than v11 are not supported."
                }
                Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED -> {
                    isShizukuReady = false
                    shizukuStatus = "Requesting Shizuku permission..."
                    Shizuku.requestPermission(SHIZUKU_PERMISSION_REQUEST_CODE)
                }
                else -> inputInjector.initShizuku { ready, message ->
                    handler.post {
                        if (!closed) {
                            isShizukuReady = ready
                            shizukuStatus = message
                            if (ready) inputInjector.dispatch(latestState)
                            publish()
                        }
                    }
                }
            }
        } catch (e: Exception) {
            isShizukuReady = false
            shizukuStatus = "Shizuku connection error: ${e.message}"
        }
        publish()
    }

    fun connectUsb() {
        val device = usbManager.deviceList.values.firstOrNull { it.isTarget() }
        if (device == null) {
            usbStatus = "Receiver 0xE2B7:0x122C not connected. Check the USB OTG connection."
        } else if (!usbManager.hasPermission(device)) {
            usbStatus = "Requesting USB permission for 0xE2B7:0x122C..."
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
            usbManager.requestPermission(device, PendingIntent.getBroadcast(this, 0,
                Intent(ACTION_USB_PERMISSION).setPackage(packageName), flags))
        } else if (reader?.isRunning != true || activeDevice?.deviceId != device.deviceId) {
            stopReader()
            val generation = readerGeneration
            val candidate = XInputReader(usbManager, device) { state -> onState(generation, state) }
            if (candidate.start()) {
                reader = candidate
                activeDevice = device
                usbStatus = "Active (0xE2B7:0x122C): ${device.productName ?: device.deviceName}"
                ContextCompat.startForegroundService(this, Intent(this, BridgeService::class.java))
            } else {
                usbStatus = "Could not open the XInput interface (0xFF/0x5D)."
            }
        }
        publish()
    }

    fun stopReadingByUser() {
        stopReader()
        usbStatus = "USB reading stopped by user."
        publish()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    @Synchronized
    private fun stopReader() {
        readerGeneration++
        reader?.stop()
        reader = null
        activeDevice = null
        latestState = GamepadState(0, 0f, 0f, 0f, 0f, 0f, 0f)
        inputInjector.releaseAll()
    }

    @Synchronized
    private fun onState(generation: Int, state: GamepadState) {
        if (generation != readerGeneration || closed) return
        if (isShizukuReady) inputInjector.dispatch(state)
        latestState = state
        packetCount.incrementAndGet()
        // No activity means no UI work; USB/HID forwarding continues in this service.
        if (hasListeners && uiPending.compareAndSet(false, true)) {
            handler.postDelayed({
                uiPending.set(false)
                if (!closed && hasListeners) publish()
            }, 16L)
        }
    }

    private fun snapshot(): Snapshot {
        val now = SystemClock.elapsedRealtime()
        val total = packetCount.get()
        val elapsed = now - lastRateTime
        if (elapsed >= 500L) {
            hz = (total - lastRateCount) * 1000L / elapsed
            lastRateCount = total
            lastRateTime = now
        }
        return Snapshot(latestState, total, hz, shizukuStatus, usbStatus)
    }

    private fun publish() {
        if (closed || !hasListeners) return
        val value = snapshot()
        listeners.toList().forEach { it(value) }
    }

    override fun onDestroy() {
        closed = true
        stopReader()
        inputInjector.close()
        Shizuku.removeBinderReceivedListener(binderReceived)
        Shizuku.removeBinderDeadListener(binderDead)
        Shizuku.removeRequestPermissionResultListener(permissionResult)
        unregisterReceiver(usbReceiver)
        handler.removeCallbacksAndMessages(null)
        listeners.clear()
        hasListeners = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    private fun UsbDevice.isTarget() = vendorId == 0xE2B7 && productId == 0x122C

    companion object {
        private const val ACTION_USB_PERMISSION = "com.example.stormbridge.USB_PERMISSION"
        private const val ACTION_STOP = "com.example.stormbridge.STOP"
        private const val SHIZUKU_PERMISSION_REQUEST_CODE = 1001
        private const val CHANNEL_ID = "stormbridge_controller"
    }
}
