package com.example.lgremote

import android.annotation.SuppressLint
import android.graphics.Color
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Bundle
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.KeyEvent
import android.view.View
import android.webkit.JavascriptInterface
import android.webkit.WebSettings
import android.webkit.WebView
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONArray
import org.json.JSONObject
import androidx.activity.OnBackPressedCallback
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import java.net.Socket
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import kotlin.concurrent.thread

// Sends small button messages immediately instead of waiting to batch them (TCP_NODELAY).
private class NoDelayFactory : SocketFactory() {
    private val d: SocketFactory = SocketFactory.getDefault()
    private fun t(s: Socket): Socket = s.apply { tcpNoDelay = true }
    override fun createSocket(): Socket = t(d.createSocket())
    override fun createSocket(h: String, p: Int): Socket = t(d.createSocket(h, p))
    override fun createSocket(h: String, p: Int, a: InetAddress, lp: Int): Socket = t(d.createSocket(h, p, a, lp))
    override fun createSocket(a: InetAddress, p: Int): Socket = t(d.createSocket(a, p))
    override fun createSocket(a: InetAddress, p: Int, la: InetAddress, lp: Int): Socket = t(d.createSocket(a, p, la, lp))
}

class MainActivity : AppCompatActivity() {
    private lateinit var web: WebView
    private val sockets = ConcurrentHashMap<Int, WebSocket>()

    private val http: OkHttpClient by lazy {
        val tm = object : X509TrustManager {
            override fun checkClientTrusted(c: Array<X509Certificate>, a: String) {}
            override fun checkServerTrusted(c: Array<X509Certificate>, a: String) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
        }
        val ctx = SSLContext.getInstance("TLS").apply { init(null, arrayOf<TrustManager>(tm), SecureRandom()) }
        OkHttpClient.Builder()
            .socketFactory(NoDelayFactory())
            .sslSocketFactory(ctx.socketFactory, tm)
            .hostnameVerifier { _, _ -> true }
            .connectTimeout(4, TimeUnit.SECONDS)
            .pingInterval(15, TimeUnit.SECONDS)
            .build()
    }

    // Samsung TVs do not answer WebSocket pings, so those sockets are opened without the keep-alive ping.
    private val httpNoPing: OkHttpClient by lazy { http.newBuilder().pingInterval(0, TimeUnit.SECONDS).build() }

    private fun jsWs(id: Int, type: String, data: String = "") = runOnUiThread {
        web.evaluateJavascript("window.__ws($id,'$type',${JSONObject.quote(data)})", null)
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        web = WebView(this).apply {
            setBackgroundColor(Color.BLACK)
            setLayerType(View.LAYER_TYPE_HARDWARE, null)
            overScrollMode = View.OVER_SCROLL_NEVER
            isVerticalScrollBarEnabled = false
            isHorizontalScrollBarEnabled = false
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                cacheMode = WebSettings.LOAD_NO_CACHE
                setSupportZoom(false)
                builtInZoomControls = false
                displayZoomControls = false
            }
        }
        setContentView(web)
        web.addJavascriptInterface(Bridge(), "AndroidBridge")
        web.loadUrl("file:///android_asset/LG_TV_Remote_iOS.html")
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                web.evaluateJavascript("(window.__back&&window.__back())||false") { r ->
                    if (r != "true") { isEnabled = false; onBackPressedDispatcher.onBackPressed() }
                }
            }
        })
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        val dir = when (keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP -> "up"
            KeyEvent.KEYCODE_VOLUME_DOWN -> "down"
            else -> null
        }
        if (dir != null) {
            web.evaluateJavascript("window.AndroidVolBridge&&window.AndroidVolBridge.onHardwareVolume('$dir')", null)
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean =
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) true
        else super.onKeyUp(keyCode, event)

    override fun onDestroy() {
        sockets.values.forEach { try { it.close(1000, null) } catch (_: Exception) {} }
        sockets.clear()
        super.onDestroy()
    }

    inner class Bridge {
        // Short tap vibration for button presses (needs the VIBRATE permission in the manifest).
        @JavascriptInterface
        fun vibrate(ms: Int) {
            try {
                val v: Vibrator = if (Build.VERSION.SDK_INT >= 31)
                    (this@MainActivity.getSystemService(VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
                else
                    @Suppress("DEPRECATION") (this@MainActivity.getSystemService(VIBRATOR_SERVICE) as Vibrator)
                v.vibrate(VibrationEffect.createOneShot(ms.toLong(), VibrationEffect.DEFAULT_AMPLITUDE))
            } catch (_: Exception) {}
        }

        @JavascriptInterface
        fun wsOpen(id: Int, url: String) {
            try {
                val client = if (url.contains(":8001") || url.contains(":8002")) httpNoPing else http
                val ws = client.newWebSocket(Request.Builder().url(url).build(), object : WebSocketListener() {
                    override fun onOpen(w: WebSocket, r: Response) = jsWs(id, "open")
                    override fun onMessage(w: WebSocket, text: String) = jsWs(id, "msg", text)
                    override fun onClosing(w: WebSocket, code: Int, reason: String) { w.close(1000, null) }
                    override fun onClosed(w: WebSocket, code: Int, reason: String) { sockets.remove(id); jsWs(id, "close") }
                    override fun onFailure(w: WebSocket, t: Throwable, r: Response?) {
                        sockets.remove(id)
                        jsWs(id, "error", (t.message ?: t.javaClass.simpleName) + (if (r != null) " (HTTP ${r.code})" else ""))
                        jsWs(id, "close")
                    }
                })
                sockets[id] = ws
            } catch (e: Exception) {
                jsWs(id, "error")
                jsWs(id, "close")
            }
        }

        @JavascriptInterface
        fun wsSend(id: Int, msg: String) {
            sockets[id]?.send(msg)
        }

        @JavascriptInterface
        fun wsClose(id: Int) {
            sockets.remove(id)?.close(1000, null)
        }

        @JavascriptInterface
        fun wakeOnLan(mac: String) = thread {
            try {
                val b = mac.split(":", "-").map { it.toInt(16).toByte() }.toByteArray()
                val pkt = ByteArray(6) { 0xFF.toByte() } + (1..16).flatMap { b.toList() }.toByteArray()
                DatagramSocket().use { s ->
                    s.broadcast = true
                    s.send(DatagramPacket(pkt, pkt.size, InetAddress.getByName("255.255.255.255"), 9))
                }
            } catch (_: Exception) {}
        }

        // Plain HTTP GET for the page (used to recognise Samsung TVs and read their info; avoids browser CORS limits).
        @JavascriptInterface
        fun httpGet(id: Int, url: String) {
            val c = http.newBuilder().callTimeout(3, TimeUnit.SECONDS).build()
            try {
                c.newCall(Request.Builder().url(url).build()).enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) { runOnUiThread { web.evaluateJavascript("window.__http($id,0,\"\")", null) } }
                    override fun onResponse(call: Call, response: Response) {
                        val body = try { response.body?.string() ?: "" } catch (_: Exception) { "" }
                        val code = response.code
                        response.close()
                        runOnUiThread { web.evaluateJavascript("window.__http($id,$code,${JSONObject.quote(body)})", null) }
                    }
                })
            } catch (_: Exception) {
                runOnUiThread { web.evaluateJavascript("window.__http($id,0,\"\")", null) }
            }
        }

        // Finds LG webOS and Samsung Tizen TVs on the Wi-Fi network (SSDP) and reports which brand each one is.
        @JavascriptInterface
        fun discoverTVs() = thread {
            val wifi = applicationContext.getSystemService(WIFI_SERVICE) as WifiManager
            val lock = wifi.createMulticastLock("ssdp").apply { acquire() }
            val found = LinkedHashMap<String, JSONObject>()
            try {
                fun search(st: String) = ("M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\n" +
                    "MX: 3\r\nST: $st\r\n\r\n").toByteArray()
                DatagramSocket().use { s ->
                    s.soTimeout = 3500
                    for (st in listOf("urn:lge-com:service:webos-second-screen:1", "urn:samsung.com:device:RemoteControlReceiver:1")) {
                        val m = search(st)
                        s.send(DatagramPacket(m, m.size, InetAddress.getByName("239.255.255.250"), 1900))
                    }
                    val end = System.currentTimeMillis() + 3500
                    while (System.currentTimeMillis() < end) {
                        try {
                            val p = DatagramPacket(ByteArray(2048), 2048)
                            s.receive(p)
                            val ip = p.address.hostAddress ?: continue
                            val text = String(p.data, 0, p.length).lowercase()
                            val brand = when {
                                text.contains("samsung") -> "samsung"
                                text.contains("lge") || text.contains("webos") -> "lg"
                                else -> continue
                            }
                            found[ip] = JSONObject().put("ip", ip)
                                .put("name", if (brand == "samsung") "Samsung Smart TV" else "LG webOS TV")
                                .put("brand", brand).put("secure", brand == "samsung")
                        } catch (_: Exception) {
                            break
                        }
                    }
                }
            } finally {
                lock.release()
            }
            val json = JSONArray(found.values.toList()).toString()
            runOnUiThread { web.evaluateJavascript("window.onNativeTvsFound($json)", null) }
        }
    }
}
