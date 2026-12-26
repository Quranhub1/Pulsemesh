package com.wavelink.pulsemesh

import android.app.Activity
import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import android.widget.TextView
import java.net.InetAddress

/**
 * In-app viewer for the local-only portal. An external browser is a separate process
 * and cannot inherit Pulsemesh's Wi-Fi Direct network binding.
 */
class PortalBrowserActivity : Activity() {
    private var previousBoundNetwork: Network? = null
    private var boundByThisActivity = false
    private lateinit var webView: WebView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val url = intent.getStringExtra(EXTRA_URL).orEmpty()
        if (!isAllowedPortalUrl(url)) {
            finish()
            return
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF081426.toInt())
        }
        val heading = TextView(this).apply {
            text = "PULSEMESH  •  OFFLINE PORTAL"
            textSize = 16f
            setTextColor(0xFF65E7D2.toInt())
            gravity = Gravity.CENTER_VERTICAL
            setPadding(18, 14, 18, 14)
        }
        root.addView(heading, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        webView = WebView(this)
        webView.settings.apply {
            javaScriptEnabled = false
            domStorageEnabled = false
            allowFileAccess = false
            allowContentAccess = false
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(false)
            mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
        }
        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: android.webkit.WebResourceRequest?
            ): Boolean {
                val target = request?.url ?: return true
                val origin = android.net.Uri.parse(url)
                // Keep the bearer-token portal inside its original local origin. Do not let
                // portal links redirect the embedded browser to unrelated hosts or schemes.
                return target.scheme != "http" ||
                    !target.host.equals(origin.host, ignoreCase = true) ||
                    target.port != origin.port
            }

            override fun onPageFinished(view: WebView?, loadedUrl: String?) {
                heading.text = "PULSEMESH  •  ${view?.title?.take(48) ?: "LOCAL PORTAL"}"
            }
        }
        webView.webChromeClient = WebChromeClient()
        root.addView(webView, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        ))
        setContentView(root)

        val network = findWifiDirectNetwork(url)
        if (network != null) {
            previousBoundNetwork = getBoundNetworkForProcessCompat()
            boundByThisActivity = true
            val connectivity = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            if (!connectivity.bindProcessToNetwork(network)) {
                boundByThisActivity = false
                heading.text = "PULSEMESH  •  LOCAL NETWORK"
            }
        } else {
            heading.text = "PULSEMESH  •  CONNECT TO THE HOST WI-FI DIRECT GROUP"
        }
        webView.loadUrl(url)
    }

    private fun findWifiDirectNetwork(url: String): Network? {
        val host = runCatching { InetAddress.getByName(android.net.Uri.parse(url).host) }.getOrNull()
            ?: return null
        val manager = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val networks = runCatching { manager.allNetworks.toList() }.getOrDefault(emptyList())
        return networks.firstOrNull { network ->
            runCatching { manager.getLinkProperties(network)?.interfaceName
                ?.contains("p2p", ignoreCase = true) == true }.getOrDefault(false)
        } ?: networks.firstOrNull { network ->
            runCatching { manager.getLinkProperties(network)?.routes
                ?.any { it.matches(host) } == true }.getOrDefault(false)
        }
    }

    private fun isAllowedPortalUrl(value: String): Boolean {
        val uri = runCatching { android.net.Uri.parse(value) }.getOrNull() ?: return false
        if (uri.scheme != "http" || uri.host.isNullOrBlank() || uri.port !in 1..65535) return false
        val address = runCatching { InetAddress.getByName(uri.host) }.getOrNull() ?: return false
        return address.isSiteLocalAddress || address.isLinkLocalAddress
    }

    private fun getBoundNetworkForProcessCompat(): Network? =
        runCatching {
            ConnectivityManager::class.java.getMethod("getBoundNetworkForProcess")
                .invoke(getSystemService(Context.CONNECTIVITY_SERVICE)) as? Network
        }.getOrNull()

    override fun onBackPressed() {
        if (::webView.isInitialized && webView.canGoBack()) webView.goBack() else super.onBackPressed()
    }

    override fun onDestroy() {
        if (::webView.isInitialized) {
            webView.stopLoading()
            webView.destroy()
        }
        if (boundByThisActivity) {
            val manager = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            manager.bindProcessToNetwork(previousBoundNetwork)
        }
        super.onDestroy()
    }

    companion object {
        const val EXTRA_URL = "com.wavelink.pulsemesh.extra.LOCAL_PORTAL_URL"
    }
}
