package com.marvis.bandremote.transport

import com.marvis.bandremote.protocol.Protocol
import java.util.concurrent.atomic.AtomicInteger

enum class LinkState(val label: String) {
    DISCONNECTED("Disconnected"),
    CONNECTING("Connecting"),
    CONNECTED("Connected"),
    MOCK("Mock Mode")
}

interface BandTransport {
    val name: String
    var listener: Listener?
    fun start()
    fun stop()
    fun send(cmd: String, arg: String? = null): Boolean
    fun state(): LinkState
    fun stateText(): String

    interface Listener {
        fun onStateChanged(state: LinkState, detail: String)
        fun onFrame(frame: Protocol.Frame)
    }
}

abstract class BaseTransport : BandTransport {

    private val seqCounter = AtomicInteger(0)

    @Volatile
    protected var currentState: LinkState = LinkState.DISCONNECTED

    override var listener: BandTransport.Listener? = null

    override fun state(): LinkState = currentState

    override fun stateText(): String = currentState.label

    override fun send(cmd: String, arg: String?): Boolean {
        val seq = seqCounter.incrementAndGet()
        return sendRaw(Protocol.encode(cmd, seq, arg))
    }

    abstract fun sendRaw(frame: String): Boolean

    protected fun notifyState(state: LinkState, detail: String = "") {
        currentState = state
        listener?.onStateChanged(state, detail)
    }

    protected fun notifyFrame(frame: Protocol.Frame) {
        listener?.onFrame(frame)
    }

    fun nextSeq(): Int = seqCounter.incrementAndGet()
}
