package com.adetkov.droid.adb

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.concurrent.CompletableFuture
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * This phone's own Wireless debugging services, found by mDNS as adb finds them: "_adb-tls-pairing._tcp" while
 * Settings shows a pairing code, "_adb-tls-connect._tcp" while Wireless debugging is on. Other devices on the same
 * Wi-Fi advertise the same names, so only services at one of this phone's own addresses count.
 *
 * Android 14 and later watch each service found, address and port; Android 13 looks each up once, when it appears.
 */
class Discovery(ctx: Context, private val type: String, private val onLost: () -> Unit = {}, private val onPort: (Int) -> Unit) {
    private val nsd = ctx.getSystemService(NsdManager::class.java)
    // NsdManager still delivers callbacks ("unregistered") after stop(), so the executor can never be shut down.
    private val executor = java.util.concurrent.Executor { it.run() }
    /** What ends each service's watch. */
    private val watches = ArrayList<() -> Unit>()
    /** Android 13: this phone's own services, by name. */
    private val mine = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    @Volatile private var stopped = false

    private val listener = object : NsdManager.DiscoveryListener {
        override fun onDiscoveryStarted(serviceType: String) {}
        override fun onDiscoveryStopped(serviceType: String) {}
        override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) { Log.w(TAG, "discovery of $type failed: $errorCode") }
        override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
        override fun onServiceLost(info: NsdServiceInfo) { if (mine.remove(info.serviceName) && !stopped) onLost() }
        override fun onServiceFound(info: NsdServiceInfo) {
            if (stopped) return
            if (Build.VERSION.SDK_INT >= 34) watch(info) else lookups.execute { lookUp(info) }
        }
    }

    @RequiresApi(34)
    private fun watch(info: NsdServiceInfo) {
        val cb = object : NsdManager.ServiceInfoCallback {
            @Volatile var mine = false
            override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {}
            override fun onServiceLost() { if (mine && !stopped) onLost() }  // (Wireless debugging turned off, say)
            override fun onServiceInfoCallbackUnregistered() {}
            override fun onServiceUpdated(s: NsdServiceInfo) { mine = seen(s, s.hostAddresses) }
        }
        synchronized(watches) { watches += { nsd.unregisterServiceInfoCallback(cb) } }
        try { nsd.registerServiceInfoCallback(info, executor, cb) } catch (e: IllegalArgumentException) { Log.w(TAG, "resolve failed", e) }
    }

    /** Android 13's way, on [lookups]: it takes one lookup at a time from an app, and may refuse or never answer. */
    @Suppress("DEPRECATION")
    private fun lookUp(info: NsdServiceInfo) {
        repeat(3) {
            if (stopped) return
            val answer = CompletableFuture<NsdServiceInfo?>()
            nsd.resolveService(info, object : NsdManager.ResolveListener {
                override fun onServiceResolved(s: NsdServiceInfo) { answer.complete(s) }
                override fun onResolveFailed(s: NsdServiceInfo, errorCode: Int) { answer.complete(null) }
            })
            val s = try { answer.get(5, TimeUnit.SECONDS) } catch (_: TimeoutException) { null }
            if (s != null) {
                if (seen(s, listOfNotNull(s.host))) mine += info.serviceName
                return
            }
            Thread.sleep(300)
        }
        Log.w(TAG, "$type ${info.serviceName}: no answer")
    }

    /** Passes on [s]'s port if it's this phone's, by its addresses; whether it is. */
    private fun seen(s: NsdServiceInfo, hosts: List<InetAddress>): Boolean {
        val ours = hosts.any { it in localAddresses() }
        Log.i(TAG, "$type ${s.serviceName} port=${s.port} mine=$ours")
        if (ours && s.port > 0 && !stopped) onPort(s.port)
        return ours
    }

    fun start() = nsd.discoverServices(type, NsdManager.PROTOCOL_DNS_SD, listener)

    fun stop() {
        if (stopped) return
        stopped = true
        try { nsd.stopServiceDiscovery(listener) } catch (_: IllegalArgumentException) {}
        synchronized(watches) {
            watches.forEach { end -> try { end() } catch (_: IllegalArgumentException) {} }
            watches.clear()
        }
    }

    companion object {
        const val PAIRING = "_adb-tls-pairing._tcp"
        const val CONNECT = "_adb-tls-connect._tcp"
        private const val TAG = "DroidAdb"
        private val lookups by lazy { Executors.newSingleThreadExecutor() }

        private fun localAddresses(): Set<InetAddress> =
            NetworkInterface.getNetworkInterfaces()?.toList().orEmpty().flatMap { it.inetAddresses.toList() }.toSet()

        /** The first port of [type] this phone advertises within [timeoutMs], or null. */
        fun find(ctx: Context, type: String, timeoutMs: Long): Int? {
            val found = java.util.concurrent.ArrayBlockingQueue<Int>(4)
            val d = Discovery(ctx, type) { found.offer(it) }
            d.start()
            try {
                return found.poll(timeoutMs, TimeUnit.MILLISECONDS)
            } finally {
                d.stop()
            }
        }
    }
}
