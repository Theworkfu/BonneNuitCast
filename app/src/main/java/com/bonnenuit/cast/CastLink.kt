package com.bonnenuit.cast

import android.os.SystemClock
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.SocketTimeoutException
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.Locale
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

/** Une Chromecast (ou enceinte / TV Google Cast) trouvée sur le Wi-Fi. */
data class CastDev(val name: String, val host: String, val port: Int, val id: String)

/**
 * Connexion directe à une Chromecast (protocole Cast, port 8009) pour lire et régler
 * le volume de l'appareil, sans lancer ni interrompre aucune appli sur la Chromecast.
 * Se reconnecte toute seule si la connexion tombe.
 */
class CastLink(@Volatile var host: String, private val port: Int) {

    @Volatile var level = -1.0            // volume de la Chromecast, de 0.0 à 1.0 (-1 = inconnu)
    @Volatile var connected = false
    @Volatile var failures = 0            // échecs de connexion d'affilée
    @Volatile var appRunning = false      // une appli diffuse (hors écran d'accueil / ambiant)
    @Volatile var lastStatusAt = 0L       // dernier état reçu (SystemClock.elapsedRealtime)

    @Volatile private var sessionId: String? = null
    @Volatile private var closed = false
    @Volatile private var socket: SSLSocket? = null
    @Volatile private var out: OutputStream? = null
    private val writeLock = Any()
    private val exec = Executors.newSingleThreadExecutor()
    private val reqId = AtomicInteger(1)

    fun start() {
        Thread({ loop() }, "cast-link").apply { isDaemon = true; start() }
    }

    fun close() {
        closed = true
        try { socket?.close() } catch (_: Exception) {}
        exec.shutdown()
    }

    // ------------------------------------------------------------ Ordres (asynchrones)

    fun setVolume(v: Double) {
        val vol = JSONObject().put("level", String.format(Locale.US, "%.3f", v.coerceIn(0.0, 1.0)).toDouble())
        sendAsync(NS_RECEIVER, JSONObject().put("type", "SET_VOLUME").put("volume", vol))
    }

    fun requestStatus() {
        sendAsync(NS_RECEIVER, JSONObject().put("type", "GET_STATUS"))
    }

    /** Arrête l'appli qui diffuse (la Chromecast revient à son écran d'accueil). */
    fun stopApp() {
        val sid = sessionId ?: return
        sendAsync(NS_RECEIVER, JSONObject().put("type", "STOP").put("sessionId", sid))
    }

    private fun sendAsync(ns: String, json: JSONObject) {
        json.put("requestId", reqId.getAndIncrement())
        try {
            exec.execute {
                try { send(ns, "receiver-0", json.toString()) } catch (_: Exception) {}
            }
        } catch (_: Exception) {}
    }

    // ------------------------------------------------------------ Connexion

    private fun loop() {
        while (!closed) {
            try {
                runOnce()
            } catch (_: Exception) {
            }
            connected = false
            try { socket?.close() } catch (_: Exception) {}
            socket = null
            out = null
            if (closed) break
            failures++
            try { Thread.sleep(3000) } catch (_: InterruptedException) {}
        }
    }

    private fun runOnce() {
        val trustAll = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<X509Certificate>?, authType: String?) {}
            override fun checkServerTrusted(chain: Array<X509Certificate>?, authType: String?) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
        }
        val ctx = SSLContext.getInstance("TLS")
        ctx.init(null, arrayOf<TrustManager>(trustAll), SecureRandom())
        val plain = Socket()
        plain.connect(InetSocketAddress(host, port), 5000)
        val s = ctx.socketFactory.createSocket(plain, host, port, true) as SSLSocket
        s.soTimeout = 5000
        s.startHandshake()
        socket = s
        out = BufferedOutputStream(s.outputStream)
        val input = DataInputStream(s.inputStream.buffered())

        var lastRx = SystemClock.elapsedRealtime()
        send(NS_CONNECTION, "receiver-0", """{"type":"CONNECT"}""")
        send(NS_RECEIVER, "receiver-0", """{"type":"GET_STATUS","requestId":${reqId.getAndIncrement()}}""")
        connected = true
        failures = 0

        while (!closed) {
            val b0 = try { input.read() } catch (_: SocketTimeoutException) { -2 }
            if (b0 == -2) {
                send(NS_HEARTBEAT, "receiver-0", """{"type":"PING"}""")
                if (SystemClock.elapsedRealtime() - lastRx > 20000) throw IOException("silence")
                continue
            }
            if (b0 < 0) throw IOException("connexion fermée")
            val b1 = input.read()
            val b2 = input.read()
            val b3 = input.read()
            if (b3 < 0) throw IOException("connexion fermée")
            val len = (b0 shl 24) or (b1 shl 16) or (b2 shl 8) or b3
            if (len <= 0 || len > 2_000_000) throw IOException("message invalide")
            val buf = ByteArray(len)
            input.readFully(buf)
            lastRx = SystemClock.elapsedRealtime()
            handle(buf)
        }
    }

    private fun handle(buf: ByteArray) {
        val m = decode(buf) ?: return
        val json = try { JSONObject(m.payload) } catch (_: Exception) { return }
        val type = json.optString("type")
        when (m.ns) {
            NS_HEARTBEAT -> if (type == "PING") send(NS_HEARTBEAT, m.src, """{"type":"PONG"}""")
            NS_CONNECTION -> if (type == "CLOSE") throw IOException("fermé par la Chromecast")
            NS_RECEIVER -> if (type == "RECEIVER_STATUS") {
                val st = json.optJSONObject("status") ?: return
                val vol = st.optJSONObject("volume")
                if (vol != null && vol.has("level")) level = vol.optDouble("level", level)
                val apps = st.optJSONArray("applications")
                var sid: String? = null
                if (apps != null) {
                    for (i in 0 until apps.length()) {
                        val a = apps.optJSONObject(i) ?: continue
                        val idle = a.optBoolean("isIdleScreen", false) || a.optString("appId") == "E8C28D3C"
                        if (!idle) { sid = a.optString("sessionId"); break }
                    }
                }
                sessionId = sid
                appRunning = sid != null
                lastStatusAt = SystemClock.elapsedRealtime()
            }
        }
    }

    // ------------------------------------------------------------ Messages (protobuf Cast v2)

    private class Msg(val src: String, val dst: String, val ns: String, val payload: String)

    private fun send(ns: String, dst: String, payload: String) {
        val data = encode("sender-0", dst, ns, payload)
        synchronized(writeLock) {
            val o = out ?: throw IOException("pas connecté")
            val n = data.size
            o.write(byteArrayOf((n ushr 24).toByte(), (n ushr 16).toByte(), (n ushr 8).toByte(), n.toByte()))
            o.write(data)
            o.flush()
        }
    }

    private fun varint(o: ByteArrayOutputStream, value: Int) {
        var v = value
        while (v >= 0x80) {
            o.write((v and 0x7F) or 0x80)
            v = v ushr 7
        }
        o.write(v)
    }

    private fun strField(o: ByteArrayOutputStream, field: Int, s: String) {
        val b = s.toByteArray(Charsets.UTF_8)
        varint(o, (field shl 3) or 2)
        varint(o, b.size)
        o.write(b)
    }

    private fun encode(src: String, dst: String, ns: String, payload: String): ByteArray {
        val o = ByteArrayOutputStream()
        varint(o, (1 shl 3) or 0); varint(o, 0)      // protocol_version = CASTV2_1_0
        strField(o, 2, src)
        strField(o, 3, dst)
        strField(o, 4, ns)
        varint(o, (5 shl 3) or 0); varint(o, 0)      // payload_type = STRING
        strField(o, 6, payload)
        return o.toByteArray()
    }

    private fun decode(b: ByteArray): Msg? {
        var i = 0
        fun readVarint(): Long {
            var r = 0L
            var shift = 0
            while (i < b.size) {
                val x = b[i++].toInt()
                r = r or ((x and 0x7F).toLong() shl shift)
                if (x and 0x80 == 0) return r
                shift += 7
            }
            return r
        }
        var src = ""; var dst = ""; var ns = ""; var payload = ""
        while (i < b.size) {
            val tag = readVarint().toInt()
            val field = tag ushr 3
            when (tag and 7) {
                0 -> readVarint()
                2 -> {
                    val n = readVarint().toInt()
                    if (n < 0 || i + n > b.size) return null
                    val s = String(b, i, n, Charsets.UTF_8)
                    i += n
                    when (field) { 2 -> src = s; 3 -> dst = s; 4 -> ns = s; 6 -> payload = s }
                }
                else -> return null
            }
        }
        return Msg(src, dst, ns, payload)
    }

    companion object {
        const val NS_CONNECTION = "urn:x-cast:com.google.cast.tp.connection"
        const val NS_HEARTBEAT = "urn:x-cast:com.google.cast.tp.heartbeat"
        const val NS_RECEIVER = "urn:x-cast:com.google.cast.receiver"
    }
}
