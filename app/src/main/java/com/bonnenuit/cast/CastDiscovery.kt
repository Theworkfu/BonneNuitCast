package com.bonnenuit.cast

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.net.Inet4Address
import java.net.InetAddress
import java.util.ArrayDeque

/** Cherche les Chromecast du Wi-Fi (service « _googlecast._tcp »). Rappels sur le thread principal. */
class CastDiscovery(ctx: Context, private val onChange: (List<CastDev>) -> Unit) {

    private val nsd = ctx.applicationContext.getSystemService(Context.NSD_SERVICE) as NsdManager
    private val main = Handler(Looper.getMainLooper())
    private val found = LinkedHashMap<String, CastDev>()
    private val queue = ArrayDeque<NsdServiceInfo>()
    private var resolving = false
    private var listener: NsdManager.DiscoveryListener? = null

    fun start() {
        if (listener != null) return
        val l = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) {}
            override fun onServiceFound(si: NsdServiceInfo) {
                main.post { queue.add(si); next() }
            }
            override fun onServiceLost(si: NsdServiceInfo) {
                main.post { if (found.remove(si.serviceName) != null) publish() }
            }
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) { listener = null }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
        }
        listener = l
        try {
            nsd.discoverServices("_googlecast._tcp", NsdManager.PROTOCOL_DNS_SD, l)
        } catch (_: Exception) {
            listener = null
        }
    }

    fun stop() {
        listener?.let { try { nsd.stopServiceDiscovery(it) } catch (_: Exception) {} }
        listener = null
        queue.clear()
        resolving = false
    }

    private fun next() {
        if (resolving) return
        val si = queue.poll() ?: return
        resolving = true
        try {
            nsd.resolveService(si, object : NsdManager.ResolveListener {
                override fun onResolveFailed(s: NsdServiceInfo, errorCode: Int) {
                    main.post { resolving = false; next() }
                }
                override fun onServiceResolved(s: NsdServiceInfo) {
                    main.post { handle(s); resolving = false; next() }
                }
            })
        } catch (_: Exception) {
            resolving = false
        }
    }

    private fun handle(s: NsdServiceInfo) {
        val addrs: List<InetAddress> =
            if (Build.VERSION.SDK_INT >= 34) s.hostAddresses else listOfNotNull(s.host)
        val a = addrs.firstOrNull { it is Inet4Address } ?: addrs.firstOrNull() ?: return
        val ip = a.hostAddress ?: return
        val attrs = s.attributes
        val name = attrs["fn"]?.let { String(it, Charsets.UTF_8) }?.takeIf { it.isNotBlank() } ?: s.serviceName
        val id = attrs["id"]?.let { String(it, Charsets.UTF_8) }?.takeIf { it.isNotBlank() } ?: s.serviceName
        found[s.serviceName] = CastDev(name, ip, if (s.port > 0) s.port else 8009, id)
        publish()
    }

    private fun publish() {
        onChange(found.values.sortedBy { it.name.lowercase() })
    }
}
