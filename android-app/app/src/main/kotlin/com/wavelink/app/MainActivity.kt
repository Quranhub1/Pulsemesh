package com.wavelink.app

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.widget.LinearLayout
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.wavelink.app.mesh.ConnectionStatus
import com.wavelink.app.mesh.PulsemeshNode
import com.wavelink.app.settings.DataStoreSettings
import com.wavelink.discovery.DiscoveredPeer
import com.wavelink.relay.db.PulsemeshDatabase
import com.wavelink.ui.MeshDashboardPresenter
import kotlinx.coroutines.launch
import java.io.File

class MainActivity : AppCompatActivity() {

    private lateinit var node: PulsemeshNode
    private lateinit var presenter: MeshDashboardPresenter
    private lateinit var dashboardView: LinearLayout
    private val settings = DataStoreSettings(this)

    private val REQUEST_PERMISSIONS = 1001

    private val requiredPermissions = arrayOf(
        Manifest.permission.BLUETOOTH_SCAN,
        Manifest.permission.BLUETOOTH_CONNECT,
        Manifest.permission.ACCESS_FINE_LOCATION,
        Manifest.permission.RECORD_AUDIO,
        Manifest.permission.READ_MEDIA_IMAGES,
        Manifest.permission.READ_MEDIA_VIDEO,
        Manifest.permission.READ_MEDIA_AUDIO
    )

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val database = PulsemeshDatabase.getDatabase(applicationContext)
        node = PulsemeshNode(context = applicationContext, database = database)

        presenter = MeshDashboardPresenter(this)
        presenter.setOnStartCall { peer ->
            lifecycleScope.launch { node.startCall(peer) }
        }
        presenter.setOnSendMedia { peer ->
            pendingSendPeer = peer
            pickFileToSend()
        }

        dashboardView = presenter.buildView()
        setContentView(dashboardView)

        // Observe node state and refresh UI
        lifecycleScope.launch {
            node.peers.collect {
                presenter.setRelayCacheMb(node.relayCacheMb.value)
                presenter.refresh()
            }
        }

        // Start node when permissions granted
        if (allPermissionsGranted()) {
            lifecycleScope.launchWhenStarted {
                node.start()
            }
        } else {
            ActivityCompat.requestPermissions(this, requiredPermissions, REQUEST_PERMISSIONS)
        }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQUEST_PERMISSIONS && allPermissionsGranted()) {
            lifecycleScope.launchWhenStarted {
                node.start()
            }
        } else {
            Toast.makeText(
                this,
                "Pulsemesh needs Bluetooth, location, audio, and storage permissions to operate offline.",
                Toast.LENGTH_LONG
            ).show()
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        lifecycleScope.launch { node.stop() }
    }

    private fun allPermissionsGranted(): Boolean =
        requiredPermissions.all {
            ContextCompat.checkSelfPermission(this, it) == PackageManager.PERMISSION_GRANTED
        }

    private var pendingSendPeer: DiscoveredPeer? = null

    private fun pickFileToSend() {
        val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
            type = "*/*"
            addCategory(Intent.CATEGORY_OPENABLE)
        }
        startActivityForResult(Intent.createChooser(intent, "Choose file to send"), 1002)
    }

    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == 1002 && resultCode == Activity.RESULT_OK) {
            data?.data?.let { uri ->
                val file = uriToFile(uri)
                if (file != null) {
                    pendingSendPeer?.let { peer ->
                        lifecycleScope.launch { node.sendFile(peer, file) }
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
