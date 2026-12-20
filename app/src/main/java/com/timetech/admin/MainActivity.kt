package com.timetech.admin

import android.annotation.SuppressLint
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.Uri
import android.net.wifi.WifiManager
import android.os.Bundle
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.util.Collections
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

class MainActivity : AppCompatActivity() {

    private lateinit var webView: WebView
    private var multicastLock: WifiManager.MulticastLock? = null

    private val isScanning = AtomicBoolean(false)
    private val isConnectedToMaster = AtomicBoolean(false)
    private val isActivityAlive = AtomicBoolean(true)
    private var electionSocket: DatagramSocket? = null

    @Volatile
    private var currentLoadedIp: String = ""

    @Volatile
    private var lastElectionTriggerMs: Long = 0L

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val wifi = applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        multicastLock = wifi?.createMulticastLock("timetech_udp_lock")?.apply {
            setReferenceCounted(true)
            acquire()
        }

        webView = WebView(this)
        setContentView(webView)

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            useWideViewPort = true
            loadWithOverviewMode = true
        }

        webView.addJavascriptInterface(object {
            @JavascriptInterface
            fun connectManual(ip: String) {
                val cleanIp = ip.trim()
                if (cleanIp.isNotEmpty()) {
                    getSharedPreferences("tt_prefs", Context.MODE_PRIVATE)
                        .edit().putString("last_ip", cleanIp).apply()
                    isScanning.set(false)
                    loadAdminUrl(cleanIp)
                }
            }

            @JavascriptInterface
            fun rescan() {
                isConnectedToMaster.set(false)
                currentLoadedIp = ""
                getSharedPreferences("tt_prefs", Context.MODE_PRIVATE)
                    .edit().remove("last_ip").apply()
                startContinuousDiscovery("Scanning Wi-Fi for Active Master PC...")
            }
        }, "AndroidBridge")

        webView.webChromeClient = WebChromeClient()
        webView.webViewClient = object : WebViewClient() {
            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (url != null && url.startsWith("http")) {
                    val parsedHost = try { Uri.parse(url).host ?: "" } catch (_: Exception) { "" }
                    if (parsedHost.isNotEmpty()) {
                        currentLoadedIp = parsedHost
                        isConnectedToMaster.set(true)
                        isScanning.set(false)
                        getSharedPreferences("tt_prefs", Context.MODE_PRIVATE)
                            .edit().putString("last_ip", parsedHost).apply()
                    }
                }
            }

            override fun onReceivedHttpError(
                view: WebView?,
                request: WebResourceRequest?,
                errorResponse: WebResourceResponse?
            ) {
                val code = errorResponse?.statusCode ?: 0
                if (code == 403 || code == 503) {
                    handleMasterSwitchover("Master PC changed. Reconnecting...")
                }
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                if (request?.isForMainFrame == true) {
                    handleMasterSwitchover("Connection lost. Searching for Active Master PC...")
                }
            }
        }

        startElectionListener()
        startMasterHealthWatchdog()
        startContinuousDiscovery("Searching for Active Master PC...")
    }

    private fun buildAdminUrl(ip: String): String {
        val scheme = "h" + "ttp://"
        return "$scheme$ip:8888/?mode=admin"
    }

    private fun loadAdminUrl(ip: String) {
        currentLoadedIp = ip
        isConnectedToMaster.set(true)
        isScanning.set(false)
        val targetUrl = buildAdminUrl(ip)
        runOnUiThread {
            webView.loadUrl(targetUrl)
        }
    }

    private fun handleMasterSwitchover(statusText: String, delayMs: Long = 3000L) {
        val now = System.currentTimeMillis()
        if (now - lastElectionTriggerMs < 2500L && isScanning.get()) return
        lastElectionTriggerMs = now

        isConnectedToMaster.set(false)
        currentLoadedIp = ""
        getSharedPreferences("tt_prefs", Context.MODE_PRIVATE)
            .edit().remove("last_ip").apply()

        startContinuousDiscovery(statusText, initialDelayMs = delayMs)
    }

    private fun startMasterHealthWatchdog() {
        thread(start = true, isDaemon = true, name = "TT_Master_Watchdog") {
            var failCount = 0
            while (isActivityAlive.get()) {
                try {
                    Thread.sleep(2500L)
                    val targetIp = currentLoadedIp
                    if (isConnectedToMaster.get() && targetIp.isNotEmpty() && !isScanning.get()) {
                        if (isPort8888Open(targetIp, 800)) {
                            failCount = 0
                        } else {
                            failCount++
                            if (failCount >= 2) {
                                failCount = 0
                                handleMasterSwitchover("Master PC went offline. Finding new Master...", 3000L)
                            }
                        }
                    } else {
                        failCount = 0
                    }
                } catch (_: Exception) {
                }
            }
        }
    }

    private fun startElectionListener() {
        thread(start = true, isDaemon = true, name = "TT_Election_Listener") {
            try {
                val sock = DatagramSocket(null).apply {
                    reuseAddress = true
                    broadcast = true
                    bind(InetSocketAddress(9998))
                    soTimeout = 1500
                }
                electionSocket = sock
                val buf = ByteArray(2048)

                while (isActivityAlive.get() && !sock.isClosed) {
                    try {
                        val packet = DatagramPacket(buf, buf.size)
                        sock.receive(packet)
                        val raw = String(packet.data, 0, packet.length, Charsets.UTF_8).trim()
                        if (!raw.startsWith("{")) continue

                        val json = JSONObject(raw)
                        val msgType = json.optString("type", "")
                        if (
                            msgType == "TIME_TECH_ELECTION_PROBE" ||
                            msgType == "TIME_TECH_ELECTION_REPLY" ||
                            msgType == "TIME_TECH_FIXED_SERVER_TAKEOVER"
                        ) {
                            val senderIp = packet.address?.hostAddress ?: ""
                            if (
                                isConnectedToMaster.get() &&
                                senderIp.isNotEmpty() &&
                                senderIp != currentLoadedIp
                            ) {
                                handleMasterSwitchover("New Master PC elected. Switching...")
                            }
                        }
                    } catch (_: Exception) {
                    }
                }
            } catch (_: Exception) {
            }
        }
    }

    private fun showSearchingPage(statusText: String) {
        val savedIp = getSharedPreferences("tt_prefs", Context.MODE_PRIVATE)
            .getString("last_ip", "") ?: ""
        val html = """
            <!DOCTYPE html>
            <html>
            <head>
              <meta name="viewport" content="width=device-width, initial-scale=1.0">
              <style>
                body { background:#0b111a; color:#f8fafc; font-family:sans-serif;
                       display:flex; flex-direction:column; align-items:center;
                       justify-content:center; height:100vh; margin:0; text-align:center; padding:24px; box-sizing:border-box; }
                .spinner { width:48px; height:48px; border:4px solid #1e293b;
                           border-top-color:#38bdf8; border-radius:50%;
                           animation:spin 0.85s linear infinite; margin-bottom:18px; }
                @keyframes spin { to { transform:rotate(360deg); } }
                h2 { margin:0 0 8px 0; font-size:20px; letter-spacing:1px; color:#38bdf8; }
                p { margin:0 0 24px 0; font-size:14px; color:#94a3b8; }
                .toggle-link { font-size:12px; color:#64748b; text-decoration:underline; cursor:pointer; background:none; border:none; }
                .manual-box { width:100%; max-width:290px; display:none; flex-direction:column; gap:10px; margin-top:14px; }
                input { padding:12px; border-radius:8px; border:1px solid #334155; background:#1e293b;
                        color:#fff; font-size:15px; text-align:center; outline:none; }
                button.connect-btn { padding:12px; border-radius:8px; border:none; background:#0284c7;
                         color:#fff; font-weight:bold; font-size:14px; cursor:pointer; }
              </style>
            </head>
            <body>
              <div class="spinner"></div>
              <h2>TIME_TECH ADMIN</h2>
              <p>$statusText</p>
              <button class="toggle-link" onclick="var b=document.getElementById('manualBox'); b.style.display=(b.style.display==='flex'?'none':'flex');">Manual IP Entry</button>
              <div id="manualBox" class="manual-box">
                <input id="ipInput" type="text" placeholder="Master IP (e.g. 10.0.0.1)" value="$savedIp" />
                <button class="connect-btn" onclick="AndroidBridge.connectManual(document.getElementById('ipInput').value)">Connect Now</button>
              </div>
            </body>
            </html>
        """.trimIndent()
        runOnUiThread {
            webView.loadDataWithBaseURL(null, html, "text/html", "UTF-8", null)
        }
    }

    private fun getWifiIpv4Address(): Inet4Address? {
        try {
            val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            if (cm != null) {
                @Suppress("DEPRECATION")
                for (net in cm.allNetworks) {
                    val caps = cm.getNetworkCapabilities(net) ?: continue
                    if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) {
                        val lp = cm.getLinkProperties(net) ?: continue
                        for (la in lp.linkAddresses) {
                            val addr = la.address
                            if (addr is Inet4Address && !addr.isLoopbackAddress) {
                                return addr
                            }
                        }
                    }
                }
            }
            val interfaces = Collections.list(NetworkInterface.getNetworkInterfaces())
            for (intf in interfaces) {
                if (!intf.isUp || intf.isLoopback) continue
                if (!intf.name.lowercase().startsWith("wlan")) continue
                for (addr in Collections.list(intf.inetAddresses)) {
                    if (!addr.isLoopbackAddress && addr is Inet4Address) {
                        return addr
                    }
                }
            }
        } catch (_: Exception) { }
        return null
    }

    private fun isPort8888Open(ip: String, timeoutMs: Int): Boolean {
        return try {
            Socket().use { s ->
                s.connect(InetSocketAddress(ip, 8888), timeoutMs)
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun startContinuousDiscovery(statusText: String, initialDelayMs: Long = 0L) {
        if (!isScanning.compareAndSet(false, true)) return
        showSearchingPage(statusText)

        thread(start = true, isDaemon = true, name = "TT_Auto_Discovery") {
            try {
                if (initialDelayMs > 0L) {
                    Thread.sleep(initialDelayMs)
                }

                val prefs = getSharedPreferences("tt_prefs", Context.MODE_PRIVATE)

                while (isActivityAlive.get() && isScanning.get() && !isConnectedToMaster.get()) {
                    // 0. Fast-path check on cached IP
                    val lastIp = prefs.getString("last_ip", "") ?: ""
                    if (lastIp.isNotEmpty() && isPort8888Open(lastIp, 400)) {
                        loadAdminUrl(lastIp)
                        return@thread
                    }

                    val wifiAddr = getWifiIpv4Address()
                    val prefix = wifiAddr?.hostAddress?.split(".")?.take(3)?.joinToString(".") ?: ""

                    // Phase 1: UDP 9999 Discovery (bound to Wi-Fi NIC when available)
                    var foundIp = ""
                    var socket: DatagramSocket? = null
                    try {
                        socket = if (wifiAddr != null) DatagramSocket(0, wifiAddr) else DatagramSocket()
                        socket.broadcast = true
                        socket.soTimeout = 900
                        val payload = "TIME_TECH_DISCOVER".toByteArray(Charsets.UTF_8)
                        val targets = mutableSetOf("255.255.255.255")
                        if (prefix.isNotEmpty()) targets.add("$prefix.255")

                        for (host in targets) {
                            try {
                                socket.send(DatagramPacket(payload, payload.size, InetAddress.getByName(host), 9999))
                            } catch (_: Exception) { }
                        }

                        val buf = ByteArray(2048)
                        val resp = DatagramPacket(buf, buf.size)
                        socket.receive(resp)
                        val text = String(resp.data, 0, resp.length, Charsets.UTF_8)
                        val json = JSONObject(text)
                        if (json.optString("type") == "TIME_TECH_SERVER") {
                            foundIp = json.optString("server_ip", "").ifEmpty { resp.address.hostAddress ?: "" }
                        }
                    } catch (_: Exception) {
                    } finally {
                        try { socket?.close() } catch (_: Exception) { }
                    }

                    if (foundIp.isNotEmpty() && isPort8888Open(foundIp, 500)) {
                        prefs.edit().putString("last_ip", foundIp).apply()
                        loadAdminUrl(foundIp)
                        return@thread
                    }

                    // Phase 2: Parallel TCP :8888 Subnet Scan
                    if (prefix.isNotEmpty() && isScanning.get()) {
                        val pool = Executors.newFixedThreadPool(32)
                        val detected = AtomicBoolean(false)
                        for (i in 1..254) {
                            val candIp = "$prefix.$i"
                            pool.submit {
                                if (!detected.get() && isScanning.get() && isPort8888Open(candIp, 300)) {
                                    if (detected.compareAndSet(false, true)) {
                                        prefs.edit().putString("last_ip", candIp).apply()
                                        loadAdminUrl(candIp)
                                    }
                                }
                            }
                        }
                        pool.shutdown()
                        var waited = 0
                        while (!pool.isTerminated && waited < 2500 && !detected.get() && isScanning.get()) {
                            Thread.sleep(100)
                            waited += 100
                        }
                        pool.shutdownNow()
                        if (detected.get()) return@thread
                    }

                    // Keep retrying automatically every 1.8s until a Master PC responds
                    if (isScanning.get() && !isConnectedToMaster.get()) {
                        Thread.sleep(1800)
                    }
                }
            } finally {
                isScanning.set(false)
            }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (this::webView.isInitialized && webView.canGoBack()) {
            webView.goBack()
        } else {
            super.onBackPressed()
        }
    }

    override fun onDestroy() {
        isActivityAlive.set(false)
        isScanning.set(false)
        try { electionSocket?.close() } catch (_: Exception) { }
        try { multicastLock?.release() } catch (_: Exception) { }
        super.onDestroy()
    }
}
