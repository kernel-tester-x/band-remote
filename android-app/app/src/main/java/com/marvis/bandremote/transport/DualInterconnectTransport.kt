package com.marvis.bandremote.transport

import android.content.Context
import com.marvis.bandremote.protocol.Protocol

/**
 * Runs both OpenMemeBand Interconnect Bridge and Xiaomi Mi Fitness Wear SDK in parallel.
 * Prefers OpenMemeBand when installed/connected and falls back to Mi Fitness seamlessly.
 */
class DualInterconnectTransport(context: Context) : BaseTransport() {

    override val name: String = "Interconnect (OMB + Mi Fitness)"

    private val omb = OpenMemeBandTransport(context)
    private val xiaomi = InterconnectTransport(context)

    @Volatile private var ombState = LinkState.DISCONNECTED
    @Volatile private var ombDetail = ""
    @Volatile private var xiaomiState = LinkState.DISCONNECTED
    @Volatile private var xiaomiDetail = ""
    @Volatile private var lastDetail = ""

    private fun publishMergedState() {
        val (mergedState, mergedDetail) = when {
            ombState == LinkState.CONNECTED -> LinkState.CONNECTED to ombDetail
            xiaomiState == LinkState.CONNECTED -> LinkState.CONNECTED to xiaomiDetail
            omb.isBridgeInstalled() -> ombState to ombDetail
            else -> xiaomiState to xiaomiDetail
        }
        lastDetail = mergedDetail
        notifyState(mergedState, mergedDetail)
    }

    override fun stateText(): String = lastDetail.ifBlank { currentState.label }

    override fun start() {
        omb.listener = object : BandTransport.Listener {
            override fun onStateChanged(state: LinkState, detail: String) {
                ombState = state
                ombDetail = detail
                publishMergedState()
            }

            override fun onFrame(frame: Protocol.Frame) {
                notifyFrame(frame)
            }
        }
        xiaomi.listener = object : BandTransport.Listener {
            override fun onStateChanged(state: LinkState, detail: String) {
                xiaomiState = state
                xiaomiDetail = detail
                publishMergedState()
            }

            override fun onFrame(frame: Protocol.Frame) {
                notifyFrame(frame)
            }
        }
        omb.start()
        xiaomi.start()
    }

    override fun stop() {
        omb.listener = null
        xiaomi.listener = null
        runCatching { omb.stop() }
        runCatching { xiaomi.stop() }
        ombState = LinkState.DISCONNECTED
        xiaomiState = LinkState.DISCONNECTED
        notifyState(LinkState.DISCONNECTED, "Disconnected")
    }

    override fun sendRaw(frame: String): Boolean {
        if (ombState == LinkState.CONNECTED && omb.sendRaw(frame)) return true
        if (xiaomiState == LinkState.CONNECTED && xiaomi.sendRaw(frame)) return true
        return omb.sendRaw(frame) || xiaomi.sendRaw(frame)
    }
}
