package com.example.stormbridge

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.IBinder
import android.widget.Button
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import java.util.Locale
import kotlin.math.roundToInt

/** BridgeService supplies snapshots from the Shizuku USB/HID session. */
class MainActivity : AppCompatActivity() {
    private var bridge: IBridgeController? = null
    private var bound = false
    private var pendingUsbConnect = false
    private lateinit var tvShizukuStatus: TextView
    private lateinit var tvUsbStatus: TextView
    private lateinit var tvPacketStats: TextView
    private lateinit var tvLx: TextView
    private lateinit var tvLy: TextView
    private lateinit var tvRx: TextView
    private lateinit var tvRy: TextView
    private lateinit var tvLt: TextView
    private lateinit var tvRt: TextView
    private lateinit var tvButtons: TextView
    private lateinit var pbLx: ProgressBar
    private lateinit var pbLy: ProgressBar
    private lateinit var pbRx: ProgressBar
    private lateinit var pbRy: ProgressBar
    private lateinit var pbLt: ProgressBar
    private lateinit var pbRt: ProgressBar

    private val buttonLabels = listOf(
        0x0001 to "DPAD_UP", 0x0002 to "DPAD_DOWN", 0x0004 to "DPAD_LEFT", 0x0008 to "DPAD_RIGHT",
        0x0010 to "START", 0x0020 to "BACK", 0x0040 to "LS", 0x0080 to "RS",
        0x0100 to "LB", 0x0200 to "RB", 0x0400 to "GUIDE",
        0x1000 to "A", 0x2000 to "B", 0x4000 to "X", 0x8000 to "Y"
    )
    private val listener = object : IBridgeListener.Stub() {
        override fun onSnapshot(shizukuStatus: String, usbStatus: String, packets: Long, hz: Long,
            buttons: Int, lt: Float, rt: Float, lx: Float, ly: Float, rx: Float, ry: Float) {
            val snapshot = BridgeService.Snapshot(
                GamepadState(buttons, lt, rt, lx, ly, rx, ry),
                packets, hz, shizukuStatus, usbStatus
            )
            runOnUiThread {
                if (!isFinishing && !isDestroyed) render(snapshot)
            }
        }
    }
    private val connection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName, binder: IBinder) {
            val remote = IBridgeController.Stub.asInterface(binder)
            bridge = remote
            try {
                remote.addListener(listener)
                if (pendingUsbConnect) {
                    pendingUsbConnect = false
                    remote.connectUsb()
                }
            } catch (_: Exception) {
            }
        }

        override fun onServiceDisconnected(name: ComponentName) {
            bridge = null
            tvUsbStatus.text = "Controller service reconnecting..."
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        bindViews()
    }

    override fun onStart() {
        super.onStart()
        bound = bindService(Intent(this, BridgeService::class.java), connection, Context.BIND_AUTO_CREATE)
    }

    override fun onStop() {
        try {
            bridge?.removeListener(listener)
        } catch (_: Exception) {
        }
        bridge = null
        if (bound) {
            unbindService(connection)
            bound = false
        }
        super.onStop()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val remote = bridge
        if (remote == null) {
            pendingUsbConnect = true
        } else {
            try {
                remote.connectUsb()
            } catch (_: Exception) {
            }
        }
    }

    private fun bindViews() {
        tvShizukuStatus = findViewById(R.id.tvShizukuStatus)
        tvUsbStatus = findViewById(R.id.tvUsbStatus)
        tvPacketStats = findViewById(R.id.tvPacketStats)
        tvLx = findViewById(R.id.tvLx)
        tvLy = findViewById(R.id.tvLy)
        tvRx = findViewById(R.id.tvRx)
        tvRy = findViewById(R.id.tvRy)
        tvLt = findViewById(R.id.tvLt)
        tvRt = findViewById(R.id.tvRt)
        tvButtons = findViewById(R.id.tvButtons)
        pbLx = findViewById(R.id.pbLx)
        pbLy = findViewById(R.id.pbLy)
        pbRx = findViewById(R.id.pbRx)
        pbRy = findViewById(R.id.pbRy)
        pbLt = findViewById(R.id.pbLt)
        pbRt = findViewById(R.id.pbRt)
        findViewById<Button>(R.id.btnRequestShizuku).setOnClickListener {
            try { bridge?.connectShizuku() } catch (_: Exception) {}
        }
        findViewById<Button>(R.id.btnConnectUsb).setOnClickListener {
            try { bridge?.connectUsb() } catch (_: Exception) {}
        }
        findViewById<Button>(R.id.btnStopUsb).setOnClickListener {
            try { bridge?.stopReadingByUser() } catch (_: Exception) {}
        }
    }

    private fun render(snapshot: BridgeService.Snapshot) {
        val state = snapshot.state
        tvShizukuStatus.text = snapshot.shizukuStatus
        tvUsbStatus.text = snapshot.usbStatus
        tvPacketStats.text = "Packets: ${snapshot.packets}  |  Rate: ${snapshot.hz} Hz"
        tvLx.text = String.format(Locale.US, "LX: %+.3f", state.lx)
        tvLy.text = String.format(Locale.US, "LY: %+.3f", state.ly)
        tvRx.text = String.format(Locale.US, "RX: %+.3f", state.rx)
        tvRy.text = String.format(Locale.US, "RY: %+.3f", state.ry)
        tvLt.text = String.format(Locale.US, "LT: %.3f", state.lt)
        tvRt.text = String.format(Locale.US, "RT: %.3f", state.rt)
        pbLx.progress = ((state.lx + 1f) * 100f).roundToInt().coerceIn(0, 200)
        pbLy.progress = ((state.ly + 1f) * 100f).roundToInt().coerceIn(0, 200)
        pbRx.progress = ((state.rx + 1f) * 100f).roundToInt().coerceIn(0, 200)
        pbRy.progress = ((state.ry + 1f) * 100f).roundToInt().coerceIn(0, 200)
        pbLt.progress = (state.lt * 100f).roundToInt().coerceIn(0, 100)
        pbRt.progress = (state.rt * 100f).roundToInt().coerceIn(0, 100)
        val pressed = buttonLabels.mapNotNull { (mask, label) ->
            if (state.buttons and mask != 0) label else null
        }
        tvButtons.text = String.format(Locale.US, "Buttons (0x%04X): %s", state.buttons,
            if (pressed.isEmpty()) "-" else pressed.joinToString(", "))
    }
}
