package com.wavelink.app

import android.os.Bundle
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.wavelink.ui.MeshDashboardState
import com.wavelink.ui.PeerUiItem

class MainActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val state = MeshDashboardState(
            peers = emptyList(),
            relayCacheMb = 0.0
        )

        val layout = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            val pad = (resources.displayMetrics.density * 16).toInt()
            setPadding(pad, pad, pad, pad)
        }

        val title = TextView(this).apply {
            text = "Offline Wi-Fi Mesh"
            textSize = 20f
            setPadding(0, 0, 0, resources.displayMetrics.density.toInt() * 8)
        }

        val cacheLine = TextView(this).apply {
            text = "Relay Cache: ${"%.1f".format(state.relayCacheMb)} / 250.0 MB"
            textSize = 14f
        }

        val peersLine = TextView(this).apply {
            text = "Peers: ${state.peers.size}"
            textSize = 14f
        }

        layout.addView(title)
        layout.addView(cacheLine)
        layout.addView(peersLine)

        for (peer in state.peers) {
            val peerLine = TextView(this).apply {
                text = "${peer.name} (#${peer.shortIdHex}) - Battery: ${peer.batteryPercent}% - ${peer.roleLabel}"
                textSize = 14f
                setPadding(0, resources.displayMetrics.density.toInt() * 4, 0, 0)
            }
            layout.addView(peerLine)
        }

        setContentView(layout)
    }
}
