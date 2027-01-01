package com.marvis.bandremote.transport

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.util.Log
import com.marvis.bandremote.protocol.Cmd
import com.marvis.bandremote.protocol.Protocol
import java.nio.charset.StandardCharsets
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger

/**
 * OpenMemeBand Interconnect Bridge transport.
 * Binds to club.touchtech.openmemeband.INTERCONNECT_BRIDGE via Android Messenger IPC.
 */
class OpenMemeBandTransport(private val context: Context) : BaseTransport() {

    companion object {
        private const val TAG = "OpenMemeBandTransport"
        const val ACTION_BRIDGE = "club.touchtech.openmemeband.INTERCONNECT_BRIDGE"
        private const val MSG_REGISTER = 1
        private const val MSG_UNREGISTER = 2
        private const val MSG_SEND = 3
        private const val MSG_STATE = 10
        private const val MSG_MESSAGE = 11
        private const val RETRY_MS = 4_000L
        private const val PING_PROBE_MS = 3_000L
    }

    override val name: String = "OpenMemeBand"

    private val main = Handler(Looper.getMainLooper())
    private val rxExecutor = Executors.newSingleThreadExecutor { r -> Thread(r, "omb-rx") }
    private val ipcSeq = AtomicInteger(1)

    @Volatile private var running = false
    @Volatile private var bound = false
    @Volatile private var bandConnected = false
    @Volatile private var receivedAnyFrame = false
    private var serviceMessenger: Messenger? = null

    private val pingTask = object : Runnable {
        override fun run() {
            if (!running || !bound || !bandConnected || receivedAnyFrame) return
            sendRaw(Protocol.encode(Cmd.PING, 0, ""))
            main.postDelayed(this, PING_PROBE_MS)
        }
    }

    private val incomingHandler = object : Handler(Looper.getMainLooper()) {
        override fun handleMessage(msg: Message) {
            val data = msg.data ?: Bundle.EMPTY
            when (msg.what) {
                MSG_STATE -> {
                    val conn = data.getBoolean("connected", false)
                    val installed = data.getBoolean("installed", false)
                    bandConnected = conn
                    when {
                        conn && installed -> {
                            notifyState(LinkState.CONNECTED, "OpenMemeBand: Band ready")
                            if (!receivedAnyFrame) {
                                main.removeCallbacks(pingTask)
                                main.postDelayed(pingTask, 500L)
                            }
                        }
                        conn -> {
                            notifyState(LinkState.CONNECTING, "OpenMemeBand: Install Band Remote .rpk")
                        }
                        else -> {
                            notifyState(LinkState.CONNECTING, "OpenMemeBand: Waiting for band...")
                        }
                    }
                }
                MSG_MESSAGE -> {
                    val text = data.getByteArray("payload")?.let { String(it, StandardCharsets.UTF_8) }
                        ?: data.getString("text")
                    if (!text.isNullOrEmpty()) {
                        receivedAnyFrame = true
                        main.removeCallbacks(pingTask)
                        if (!bandConnected || currentState != LinkState.CONNECTED) {
                            bandConnected = true
                            notifyState(LinkState.CONNECTED, "OpenMemeBand: Band ready")
                        }
                        val frames = Protocol.decodeBatch(text)
                        if (frames.isNotEmpty()) {
                            rxExecutor.execute { frames.forEach { notifyFrame(it) } }
                        }
                    }
                }
            }
        }
    }

    private val clientMessenger = Messenger(incomingHandler)

    private val conn = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
            serviceMessenger = Messenger(service)
            bound = true
            notifyState(LinkState.CONNECTING, "OpenMemeBand: Bound")
            sendRegister()
        }

        override fun onServiceDisconnected(name: ComponentName?) {
            serviceMessenger = null
            bound = false
            bandConnected = false
            receivedAnyFrame = false
            main.removeCallbacks(pingTask)
            notifyState(LinkState.DISCONNECTED, "OpenMemeBand: Disconnected")
            scheduleReconnect()
        }
    }

    fun isBridgeInstalled(): Boolean = resolveBridgeIntent() != null

    override fun start() {
        if (running) return
        running = true
        receivedAnyFrame = false
        notifyState(LinkState.CONNECTING, "OpenMemeBand: Connecting...")
        bindBridge()
    }

    override fun stop() {
        running = false
        main.removeCallbacksAndMessages(null)
        if (bound) {
            runCatching {
                val msg = Message.obtain(null, MSG_UNREGISTER).apply {
                    data = Bundle().apply { putString("pkg", context.packageName) }
                }
                serviceMessenger?.send(msg)
            }
            runCatching { context.unbindService(conn) }
        }
        bound = false
        bandConnected = false
        receivedAnyFrame = false
        serviceMessenger = null
        notifyState(LinkState.DISCONNECTED, "OpenMemeBand: Stopped")
    }

    override fun sendRaw(frame: String): Boolean {
        val srv = serviceMessenger ?: return false
        if (!bound || !bandConnected) return false
        return runCatching {
            val bytes = frame.toByteArray(StandardCharsets.UTF_8)
            val msg = Message.obtain(null, MSG_SEND).apply {
                replyTo = clientMessenger
                data = Bundle().apply {
                    putString("pkg", context.packageName)
                    putByteArray("payload", bytes)
                    putString("text", frame)
                    putInt("seq", ipcSeq.incrementAndGet())
                }
            }
            srv.send(msg)
            true
        }.getOrElse { e ->
            Log.w(TAG, "sendRaw failed: ${e.message}")
            false
        }
    }

    private fun resolveBridgeIntent(): Intent? {
        val matches = context.packageManager.queryIntentServices(Intent(ACTION_BRIDGE), 0)
        val info = matches.firstOrNull()?.serviceInfo ?: return null
        return Intent(ACTION_BRIDGE).apply {
            setClassName(info.packageName, info.name)
        }
    }

    private fun bindBridge() {
        if (!running || bound) return
        val intent = resolveBridgeIntent()
        if (intent == null) {
            notifyState(LinkState.DISCONNECTED, "OpenMemeBand not installed")
            scheduleReconnect()
            return
        }
        val ok = runCatching {
            context.bindService(intent, conn, Context.BIND_AUTO_CREATE)
        }.getOrElse { e ->
            Log.w(TAG, "bindService failed: ${e.message}")
            false
        }
        if (!ok) {
            notifyState(LinkState.DISCONNECTED, "OpenMemeBand bind failed")
            scheduleReconnect()
        }
    }

    private fun sendRegister() {
        val srv = serviceMessenger ?: return
        runCatching {
            val msg = Message.obtain(null, MSG_REGISTER).apply {
                replyTo = clientMessenger
                data = Bundle().apply { putString("pkg", context.packageName) }
            }
            srv.send(msg)
        }.onFailure { e ->
            Log.w(TAG, "register failed: ${e.message}")
        }
    }

    private fun scheduleReconnect() {
        if (!running) return
        main.postDelayed({ bindBridge() }, RETRY_MS)
    }
}
