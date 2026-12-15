package com.example.stormbridge

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.RemoteCallbackList
import android.os.RemoteException
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import rikka.shizuku.Shizuku
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/** Monitor/notification host; the Shizuku daemon owns both the USB and HID sessions. */
class BridgeService : Service() {
    data class Snapshot(val state: GamepadState, val packets: Long, val hz: Long,
        val shizukuStatus: String, val usbStatus: String)

    private lateinit var usbManager: UsbManager
    private val inputInjector = InputInjector()
    private val handler = Handler(Looper.getMainLooper())
    private val listenerCount = AtomicInteger()
    private val callbacks = object : RemoteCallbackList<IBridgeListener>() {
        override fun onCallbackDied(callback: IBridgeListener?) {
            listenerCount.updateAndGet { current -> maxOf(0, current - 1) }
        }
    }

    private val controllerBinder = object : IBridgeController.Stub() {
        override fun addListener(listener: IBridgeListener) {
            handler.post {
                if (closed) return@post
                if (callbacks.register(listener)) {
                    listenerCount.incrementAndGet()
                    sendSnapshotTo(listener, snapshot())
                }
            }
        }

        override fun removeListener(listener: IBridgeListener) {
            handler.post {
                if (callbacks.unregister(listener)) {
                    listenerCount.updateAndGet { current -> maxOf(0, current - 1) }
                }
            }
        }

        override fun connectShizuku() {
            handler.post { if (!closed) this@BridgeService.connectShizuku() }
        }

        override fun connectUsb() {
            handler.post {
                if (!closed) {
                    stoppedByUser = false
                    this@BridgeService.connectUsb()
                }
            }
        }

        override fun stopReadingByUser() {
            handler.post { if (!closed) this@BridgeService.stopReadingByUser() }
        }
    }

    @Volatile private var isShizukuReady = false
    @Volatile private var latestState = GamepadState(0, 0f, 0f, 0f, 0f, 0f, 0f)
    private var stoppedByUser = false
    private var closed = false
    private val packetCount = AtomicLong()
    private var remoteRatePrimed = false
    private val monitorUpdates = object : Runnable {
        override fun run() {
            publish()
            if (!closed) handler.postDelayed(this, 100L)
        }
    }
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
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> if (device?.isTarget() == true) {
                    stoppedByUser = false
                    connectUsb()
                }
                UsbManager.ACTION_USB_DEVICE_DETACHED -> if (device?.isTarget() == true) {
                    try { inputInjector.stopUsb() } catch (_: Exception) {}
                    stopReader()
                    usbStatus = "USB controller removed (waiting for an XInput device)."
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
        handler.post(monitorUpdates)
    }

    override fun onBind(intent: Intent): IBinder = controllerBinder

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
        if (intent?.action == ACTION_RESUSCITATE) {
            if (!isShizukuReady) connectShizuku()
            if (isShizukuReady) connectUsb()
        }
        return START_STICKY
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
                else -> {
                    val componentName = ComponentName(this, BridgeService::class.java).flattenToString()
                    inputInjector.initShizuku(componentName) { ready, message ->
                        handler.post {
                            if (!closed) {
                                isShizukuReady = ready
                                shizukuStatus = message
                                if (ready) connectUsb()
                                publish()
                            }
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
        if (stoppedByUser) return
        val device = XInputDeviceFilter.findTargetDevice(usbManager.deviceList.values)
        if (device == null) {
            usbStatus = "No XInput USB controller/receiver connected. Check the USB OTG connection."
        } else if (!usbManager.hasPermission(device)) {
            val usbId = XInputDeviceFilter.formatUsbId(device.vendorId, device.productId)
            usbStatus = "Requesting USB permission for $usbId..."
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
            usbManager.requestPermission(device, PendingIntent.getBroadcast(this, 0,
                Intent(ACTION_USB_PERMISSION).setPackage(packageName), flags))
        } else if (!isShizukuReady) {
            usbStatus = "Waiting for the Shizuku USB reader..."
        } else {
            try {
                val usbId = XInputDeviceFilter.formatUsbId(device.vendorId, device.productId)
                val error = inputInjector.startUsb()
                usbStatus = if (error.isEmpty()) {
                    "Active via Shizuku ($usbId): ${device.productName ?: device.deviceName}"
                } else error
                if (error.isEmpty()) {
                    ContextCompat.startForegroundService(this, Intent(this, BridgeService::class.java))
                }
            } catch (e: Exception) {
                usbStatus = "Shizuku USB connection failed: ${e.message}"
                Log.e("StormBridge", usbStatus, e)
            }
        }
        publish()
    }

    fun stopReadingByUser() {
        stoppedByUser = true
        try { inputInjector.stopUsb() } catch (_: Exception) {}
        stopReader()
        usbStatus = "USB reading stopped by user."
        publish()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    @Synchronized
    private fun stopReader() {
        remoteRatePrimed = false
        hz = 0L
        latestState = GamepadState(0, 0f, 0f, 0f, 0f, 0f, 0f)
    }

    private fun snapshot(): Snapshot {
        if (isShizukuReady) {
            try {
                inputInjector.usbSnapshot()?.let { encoded ->
                    val data = JSONObject(encoded)
                    if (data.getBoolean("running") || usbStatus.startsWith("Active")) {
                        usbStatus = data.getString("status")
                    }
                    packetCount.set(data.getLong("packets"))
                    latestState = GamepadState(data.getInt("buttons"),
                        data.getDouble("lt").toFloat(), data.getDouble("rt").toFloat(),
                        data.getDouble("lx").toFloat(), data.getDouble("ly").toFloat(),
                        data.getDouble("rx").toFloat(), data.getDouble("ry").toFloat())
                }
            } catch (_: Exception) {
                usbStatus = "Shizuku USB reader disconnected. Use Connect Shizuku to retry."
            }
        }
        val now = SystemClock.elapsedRealtime()
        val total = packetCount.get()
        if (!remoteRatePrimed || total < lastRateCount) {
            hz = 0L
            lastRateCount = total
            lastRateTime = now
            remoteRatePrimed = true
        }
        val elapsed = now - lastRateTime
        if (elapsed >= 500L) {
            hz = (total - lastRateCount) * 1000L / elapsed
            lastRateCount = total
            lastRateTime = now
        }
        return Snapshot(latestState, total, hz, shizukuStatus, usbStatus)
    }

    private fun publish() {
        if (closed || listenerCount.get() <= 0) return
        val value = snapshot()
        val count = callbacks.beginBroadcast()
        try {
            for (i in 0 until count) {
                sendSnapshotTo(callbacks.getBroadcastItem(i), value)
            }
        } finally {
            callbacks.finishBroadcast()
        }
    }

    private fun sendSnapshotTo(listener: IBridgeListener, value: Snapshot) {
        try {
            val state = value.state
            listener.onSnapshot(value.shizukuStatus, value.usbStatus, value.packets, value.hz,
                state.buttons, state.lt, state.rt, state.lx, state.ly, state.rx, state.ry)
        } catch (_: RemoteException) {
        }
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
        callbacks.kill()
        listenerCount.set(0)
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    private fun UsbDevice.isTarget() = XInputDeviceFilter.isXInputDevice(this)

    companion object {
        internal const val ACTION_RESUSCITATE = "com.example.stormbridge.RESUSCITATE"
        private const val ACTION_USB_PERMISSION = "com.example.stormbridge.USB_PERMISSION"
        private const val ACTION_STOP = "com.example.stormbridge.STOP"
        private const val SHIZUKU_PERMISSION_REQUEST_CODE = 1001
        private const val CHANNEL_ID = "stormbridge_controller"
    }
}
