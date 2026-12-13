package com.wavelink.ui

import android.content.Context
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.wavelink.discovery.DiscoveredPeer
import java.util.concurrent.CopyOnWriteArrayList

/**
 * Holds dashboard state and builds the peer/relay UI.
 *
 * The presenter is UI-agnostic: it owns the data model and exposes [buildView],
 * which inflates an Android [LinearLayout]. The activity owns the lifecycle and
 * wires user actions to the [PulsemeshNode] via [setOnStartCall] and
 * [setOnSendMedia].
 */
class MeshDashboardPresenter(private val context: Context) {

    private val peers = CopyOnWriteArrayList<DiscoveredPeer>()
    private var relayCacheMb = 0.0

    private var onStartCall: ((DiscoveredPeer) -> Unit)? = null
    private var onSendMedia: ((DiscoveredPeer) -> Unit)? = null

    // UI view references, populated by buildView().
    private var cacheLine: TextView? = null
    private var peersLine: TextView? = null
    private var peersContainer: LinearLayout? = null

    private val density: Float
        get() = context.resources.displayMetrics.density

    fun setOnStartCall(callback: (DiscoveredPeer) -> Unit) {
        onStartCall = callback
    }

    fun setOnSendMedia(callback: (DiscoveredPeer) -> Unit) {
        onSendMedia = callback
    }

    fun onPeerDiscovered(peer: DiscoveredPeer) {
        val index = peers.indexOfFirst { it.peerShortId == peer.peerShortId }
        if (index >= 0) {
            peers.set(index, peer)
        } else {
            peers.add(peer)
        }
    }

    fun setRelayCacheMb(mb: Double) {
        relayCacheMb = mb
    }

    fun getPeers(): List<DiscoveredPeer> = peers.toList()

    fun getRelayCacheMb(): Double = relayCacheMb

    /** Re-renders the dashboard from current state. Call after state changes. */
    fun refresh() {
        val pad = (density * 16).toInt()
        cacheLine?.text = "Relay Cache: ${"%.1f".format(relayCacheMb)} / 250.0 MB  •  Live Voice Cap: 3 Hops"
        peersLine?.text = "Peers: ${peers.size}"
        peersContainer?.removeAllViews()
        if (peers.isEmpty()) {
            val empty = TextView(context).apply {
                text = "No nearby peers discovered yet."
                setPadding(0, (density * 8).toInt(), 0, 0)
            }
            peersContainer?.addView(empty)
        } else {
            for (peer in peers) {
                peersContainer?.addView(buildPeerCard(peer))
            }
        }
    }

    fun buildView(): LinearLayout {
        val pad = (density * 16).toInt()

        val layout = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }

        val title = TextView(context).apply {
            text = "Offline Wi-Fi Mesh"
            textSize = 20f
            setPadding(0, 0, 0, (density * 8).toInt())
        }

        val cl = TextView(context).apply { textSize = 14f }
        cacheLine = cl
        val pl = TextView(context).apply { textSize = 14f }
        peersLine = pl

        val pc = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        peersContainer = pc

        layout.addView(title)
        layout.addView(cl)
        layout.addView(pl)
        layout.addView(pc)

        refresh()

        return layout
    }

    private fun buildPeerCard(peer: DiscoveredPeer): LinearLayout {
        val pad = (density * 12).toInt()

        val card = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }

        val name = TextView(context).apply {
            text = "Peer #${peer.peerShortId.toString(16).uppercase()}"
            textSize = 16f
        }

        val details = TextView(context).apply {
            val roleLabel = when {
                peer.batteryPercent < 25 -> "LEAF"
                peer.batteryPercent >= 70 -> "RELAY"
                else -> "STD"
            }
            text = "Battery: ${peer.batteryPercent}% • Role: $roleLabel • Caps: ${peer.capabilities} • ${peer.deviceAddress}"
            textSize = 13f
        }

        val btnRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
        }

        val btnCall = Button(context).apply {
            text = "Wi-Fi Call"
            setOnClickListener {
                onStartCall?.invoke(peer)
            }
        }

        val btnSend = Button(context).apply {
            text = "Send Media"
            setOnClickListener {
                onSendMedia?.invoke(peer)
            }
        }

        btnRow.addView(btnCall)
        btnRow.addView(btnSend)

        card.addView(name)
        card.addView(details)
        card.addView(btnRow)

        return card
    }
}
