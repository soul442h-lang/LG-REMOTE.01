// Android WebView wrapper: hardware volume keys -> LG TV, plus real SSDP discovery.
// Put LG_TV_Remote_iOS.html in app/src/main/assets/ . Manifest needs:
//   <uses-permission android:name="android.permission.INTERNET"/>
//   <uses-permission android:name="android.permission.ACCESS_WIFI_STATE"/>
//   <uses-permission android:name="android.permission.CHANGE_WIFI_MULTICAST_STATE"/>
//   and android:usesCleartextTraffic="true" on <application> (TV uses ws://3000)
package com.example.lgremote

import android.annotation.SuppressLint
import android.net.wifi.WifiManager
import android.os.Bundle
import android.view.KeyEvent
import android.webkit.JavascriptInterface
import android.webkit.WebView
import androidx.appcompat.app.AppCompatActivity
import org.json.JSONArray
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import kotlin.concurrent.thread

class MainActivity : AppCompatActivity() {
    private lateinit var web: WebView

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        web = WebView(this)
        setContentView(web)
        web.settings.javaScriptEnabled = true
        web.settings.domStorageEnabled = true            // localStorage for saved IP / pairing key
        web.addJavascriptInterface(Bridge(), "AndroidBridge")
        web.loadUrl("file:///android_asset/LG_TV_Remote_iOS.html")
    }

    // Intercept phone volume buttons (also fires repeatedly while held)
    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        val dir = when (keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP -> "up"
            KeyEvent.KEYCODE_VOLUME_DOWN -> "down"
            else -> null
        }
        if (dir != null) {
            web.evaluateJavascript("window.AndroidVolBridge.onHardwareVolume('$dir')", null)
            return true          // consume: phone volume does not change
        }
        return super.onKeyDown(keyCode, event)
    }
    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean =
        if (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN) true
        else super.onKeyUp(keyCode, event)

    inner class Bridge {
        // Wake-on-LAN magic packet (UDP broadcast, port 9) for the TV's MAC address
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

        @JavascriptInterface
        fun discoverTVs() = thread {
            val wifi = applicationContext.getSystemService(WIFI_SERVICE) as WifiManager
            val lock = wifi.createMulticastLock("ssdp").apply { acquire() }
            val found = LinkedHashMap<String, JSONObject>()
            try {
                val msg = ("M-SEARCH * HTTP/1.1\r\nHOST: 239.255.255.250:1900\r\nMAN: \"ssdp:discover\"\r\n" +
                    "MX: 3\r\nST: urn:lge-com:service:webos-second-screen:1\r\n\r\n").toByteArray()
                DatagramSocket().use { s ->
                    s.soTimeout = 3500
                    s.send(DatagramPacket(msg, msg.size, InetAddress.getByName("239.255.255.250"), 1900))
                    val end = System.currentTimeMillis() + 3500
                    while (System.currentTimeMillis() < end) {
                        try {
                            val p = DatagramPacket(ByteArray(2048), 2048); s.receive(p)
                            val ip = p.address.hostAddress ?: continue
                            found[ip] = JSONObject().put("ip", ip).put("name", "LG TV").put("secure", false)
                        } catch (_: Exception) { break }
                    }
                }
            } finally { lock.release() }
            val json = JSONArray(found.values.toList()).toString()
            runOnUiThread { web.evaluateJavascript("window.onNativeTvsFound($json)", null) }
        }
    }
}
