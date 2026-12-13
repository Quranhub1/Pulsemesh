package com.wavelink.app

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import com.wavelink.app.mesh.PulsemeshNode
import com.wavelink.discovery.DiscoveredPeer
import com.wavelink.ui.MeshDashboardPresenter
import java.io.File
import java.util.Locale

class MainActivity : AppCompatActivity(), PulsemeshNode.NodeListener {

    private lateinit var node: PulsemeshNode
    private lateinit var presenter: MeshDashboardPresenter
    private var dashboardRefresh: (() -> Unit)? = null

    // Permissions required for offline mesh operation.
    private val REQUIRED_PERMISSIONS = arrayOf(
        Manifest.permission.BLUETOOTH_SCAN,
        Manifest.permission.BLUETOOTH_CONNECT,
        Manifest.permission.ACCESS_FINE_LOCATION,
        Manifest.permission.RECORD_AUDIO,
        Manifest.permission.READ_MEDIA_IMAGES,
        Manifest.permission.READ_MEDIA_VIDEO,
        Manifest.permission.READ_MEDIA_AUDIO
    )

    private val REQUEST_CODE_PERMISSIONS = 1001

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        presenter = MeshDashboardPresenter(this)
        presenter.setOnStartCall { peer ->
            node.startCall(peer)
        }
        presenter.setOnSendMedia { peer ->
            pickFileToSend(peer)
        }

        val view = presenter.buildView()
        dashboardRefresh = presenter::refresh
        setContentView(view)

        node = PulsemeshNode(context = applicationContext, listener = this)

        if (allPermissionsGranted()) {
            node.start()
        } else {
            ActivityCompat.requestPermissions(this, REQUIRED_PERMISSIONS, REQUEST_CODE_PERMISSIONS)
        }
    }

    override fun onStart() {
        super.onStart()
        // Refresh dashboard in case state changed while paused.
        dashboardRefresh?.invoke()
    }

    override fun onStop() {
        super.onStop()
    }

    override fun onDestroy() {
        super.onDestroy()
        node.stop()
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_CODE_PERMISSIONS) {
            if (allPermissionsGranted()) {
                node.start()
            } else {
                Toast.makeText(
                    this,
                    "Pulsemesh requires location, Bluetooth, audio, and storage permissions to operate offline.",
                    Toast.LENGTH_LONG
                ).show()
            }
        }
    }

    // PulsemeshNode.NodeListener

    override fun onNodeStarted() {
        runOnUiThread {
            dashboardRefresh?.invoke()
        }
    }

    override fun onNodeStopped() {
        // No UI action needed.
    }

    override fun onPeerDiscovered(peer: DiscoveredPeer) {
        runOnUiThread {
            presenter.onPeerDiscovered(peer)
            dashboardRefresh?.invoke()
        }
    }

    override fun onError(message: String) {
        runOnUiThread {
            Toast.makeText(this, message, Toast.LENGTH_LONG).show()
        }
    }

    override fun onVoiceCallStarted(peer: DiscoveredPeer) {
        runOnUiThread {
            Toast.makeText(this, "Voice call started with #${peer.peerShortId.toString(16).uppercase()}", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onVoiceCallStopped() {
        runOnUiThread {
            Toast.makeText(this, "Voice call stopped", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onFileReceived(file: File) {
        runOnUiThread {
            Toast.makeText(this, "File received: ${file.name}", Toast.LENGTH_LONG).show()
        }
    }

    override fun onFileSent(peer: DiscoveredPeer, file: File) {
        runOnUiThread {
            Toast.makeText(this, "Sent ${file.name} to #${peer.peerShortId.toString(16).uppercase()}", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onFileProgress(peerShortId: Int, sent: Long, total: Long) {
        // Progress updates are frequent; skip UI toast, could update a progress bar.
    }

    override fun onRelayEnvelopeReceived(fromShortId: Int, size: Int) {
        runOnUiThread {
            presenter.setRelayCacheMb(node.getRelayCacheMb())
            dashboardRefresh?.invoke()
        }
    }

    private fun allPermissionsGranted(): Boolean {
        return REQUIRED_PERMISSIONS.all {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }
    }

    private fun pickFileToSend(peer: DiscoveredPeer) {
        // Open a document picker so the user can choose a file to share.
        val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
            type = "*/*"
            addCategory(Intent.CATEGORY_OPENABLE)
        }
        startActivityForResult(Intent.createChooser(intent, "Choose file to send"), REQUEST_CODE_PICK_FILE)
        // Store the peer so we can send after selection.
        pendingSendPeer = peer
    }

    private var pendingSendPeer: DiscoveredPeer? = null

    private companion object {
        private const val REQUEST_CODE_PICK_FILE = 1002
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: android.content.Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == REQUEST_CODE_PICK_FILE && resultCode == Activity.RESULT_OK) {
            data?.data?.let { uri ->
                val file = uriToFile(uri)
                if (file != null) {
                    pendingSendPeer?.let { peer ->
                        node.sendFile(peer, file)
                    }
                }
            }
            pendingSendPeer = null
        }
    }

    private fun uriToFile(uri: Uri): File? {
        return try {
            File(uri.path ?: return null)
        } catch (_: Exception) {
            null
        }
    }
}
