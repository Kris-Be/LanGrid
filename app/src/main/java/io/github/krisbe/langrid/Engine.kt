package io.github.krisbe.langrid

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructTimeval
import java.io.FileDescriptor
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.atomic.AtomicLong
import kotlin.random.Random

const val HIST = 60
const val GREEN = 0
const val ORANGE = 1
const val RED = 2
const val GREY = 3

class Config {
    @Volatile var intervalMs = 200
    @Volatile var timeoutMs = 500
    @Volatile var slowMs = 20f
    @Volatile var goneMs = 15_000
    val window = 25
}

fun ipKey(a: Inet4Address): Int {
    val b = a.address
    return ((b[0].toInt() and 255) shl 24) or ((b[1].toInt() and 255) shl 16) or
        ((b[2].toInt() and 255) shl 8) or (b[3].toInt() and 255)
}

fun keyToAddr(k: Int): Inet4Address = InetAddress.getByAddress(
    byteArrayOf((k ushr 24).toByte(), (k ushr 16).toByte(), (k ushr 8).toByte(), k.toByte())
) as Inet4Address

/** One monitored device. All mutable fields are guarded by Engine.lock. */
class Host(val addr: Inet4Address, window: Int) {
    val key = ipKey(addr)
    val ip: String = addr.hostAddress ?: ""
    @Volatile var name: String? = null
    @Volatile var services: List<Service>? = null // null = not port-scanned yet
    @Volatile var svcBusy = false
    var rtt = 0f
    var lastOk = System.nanoTime()
    private val ring = BooleanArray(window)
    private var pos = 0
    var n = 0
        private set
    var misses = 0
        private set
    var streak = 0
        private set
    var sent = 0L
    var nextDue = 0L
    val hist = FloatArray(HIST) // RTT in ms, -1 = miss
    var hPos = 0
    var hN = 0

    fun record(ok: Boolean, ms: Float) {
        if (n == ring.size) {
            if (!ring[pos]) misses--
        } else {
            n++
        }
        ring[pos] = ok
        if (!ok) misses++
        pos = (pos + 1) % ring.size
        if (ok) {
            rtt = ms
            lastOk = System.nanoTime()
            streak = 0
        } else {
            streak++
        }
        hist[hPos] = if (ok) ms else -1f
        hPos = (hPos + 1) % HIST
        if (hN < HIST) hN++
    }

    fun loss(): Int = if (n == 0) 0 else Math.round(100f * misses / n)

    fun state(now: Long, c: Config): Int {
        if (n == 0) return GREEN // just discovered, it answered the scan
        if (streak == 0) return if (rtt >= c.slowMs || misses > 0) ORANGE else GREEN
        if ((now - lastOk) / 1_000_000 > c.goneMs) return GREY
        return if (streak >= 3) RED else ORANGE
    }
}

class Subnet(val base: Int, val prefix: Int, val iface: String = "") {
    override fun toString() = "${keyToAddr(base).hostAddress}/$prefix"

    fun addresses(): List<Inet4Address> {
        val size = 1L shl (32 - prefix)
        val lo = if (prefix < 31) 1L else 0L
        val hi = if (prefix < 31) size - 2 else size - 1
        return (lo..hi).map { keyToAddr((base.toLong() + it).toInt()) }
    }

    companion object {
        fun of(ip: Int, prefix: Int, iface: String = ""): Subnet {
            val mask = if (prefix == 0) 0 else (-1 shl (32 - prefix))
            return Subnet(ip and mask, prefix, iface)
        }

        private fun octets(s: String): List<Int> =
            s.split('.').mapNotNull { it.trim().toIntOrNull() }.filter { it in 0..255 }

        /** "192.168.0.0/24", "192.168.0.XXX", "192.168.0" ... */
        fun parse(input: String): Subnet? {
            val s = input.trim()
            if (s.contains('/')) {
                val (ip, p) = s.split('/', limit = 2)
                val o = octets(ip)
                val prefix = p.trim().toIntOrNull() ?: return null
                if (o.size != 4 || prefix !in 20..32) return null
                return of((o[0] shl 24) or (o[1] shl 16) or (o[2] shl 8) or o[3], prefix)
            }
            val o = octets(s)
            if (o.size < 3) return null
            return of((o[0] shl 24) or (o[1] shl 16) or (o[2] shl 8), 24)
        }

        /** Subnet of the Wi-Fi (or Ethernet) network, with its real prefix length. */
        @Suppress("DEPRECATION")
        fun detect(ctx: Context): Subnet? {
            val cm = ctx.getSystemService(ConnectivityManager::class.java) ?: return null
            val nets = (listOfNotNull(cm.activeNetwork) + cm.allNetworks.toList()).distinct()
            for (net in nets) {
                val caps = cm.getNetworkCapabilities(net) ?: continue
                if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) &&
                    !caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
                ) continue
                val lp = cm.getLinkProperties(net) ?: continue
                for (la in lp.linkAddresses) {
                    val a = la.address as? Inet4Address ?: continue
                    if (a.isLoopbackAddress || a.isLinkLocalAddress) continue
                    var p = la.prefixLength
                    if (p < 20) p = 24 // huge network: just watch our own /24
                    return of(ipKey(a), p, lp.interfaceName ?: "")
                }
            }
            return null
        }
    }
}

/**
 * Pings every known host on a fixed schedule over one unprivileged ICMP
 * "ping socket" (SOCK_DGRAM / IPPROTO_ICMP, the same mechanism Android's own
 * InetAddress.isReachable uses, so no root is needed).
 *
 * Threads: a sender (schedules pings, expires timeouts) and a receiver (matches
 * replies by source IP + sequence number). Timestamps are taken right after
 * send/receive, outside the lock, so UI drawing never distorts RTTs.
 */
class Engine(val cfg: Config, val subnet: Subnet) {
    val lock = Any()
    val hosts = ArrayList<Host>() // sorted by IP
    private val byKey = HashMap<Int, Host>()

    private class Pending(val host: Host?, val t: Long, val mapKey: Long)

    private val pending = HashMap<Long, Pending>()
    private val fifo = ArrayDeque<Pending>()
    private var seq = 0

    @Volatile private var fd: FileDescriptor? = null
    @Volatile var running = false
        private set
    @Volatile var scanning = false
        private set
    @Volatile var error: String? = null
    /** Port checks are opt-in: on shared/office networks a port scan can trip security monitoring. */
    @Volatile var portscan = false
        private set
    var version = 0 // bumped (under lock) whenever a host is added
        private set
    val sentCount = AtomicLong()

    private val dns = Executors.newFixedThreadPool(4)
    private val scanner = ServiceScanner()
    private var threads = listOf<Thread>()

    fun start() {
        if (running) return
        try {
            val s = Os.socket(OsConstants.AF_INET, OsConstants.SOCK_DGRAM, OsConstants.IPPROTO_ICMP)
            try {
                Os.setsockoptInt(s, OsConstants.SOL_SOCKET, OsConstants.SO_RCVBUF, 1 shl 20)
            } catch (_: Exception) {
            }
            Os.setsockoptTimeval(s, OsConstants.SOL_SOCKET, OsConstants.SO_RCVTIMEO, StructTimeval.fromMillis(200))
            fd = s
            error = null
        } catch (e: Exception) {
            error = "Can't open ICMP socket: ${e.message}"
            return
        }
        running = true
        val now = System.nanoTime()
        synchronized(lock) {
            pending.clear()
            fifo.clear()
            for (h in hosts) h.nextDue = now + Random.nextLong(cfg.intervalMs * 1_000_000L + 1)
        }
        threads = listOf(Thread({ recvLoop() }, "lg-recv"), Thread({ sendLoop() }, "lg-send"))
        threads.forEach { it.isDaemon = true; it.start() }
    }

    fun stop() {
        running = false
        threads.forEach { it.join(600) }
        threads = emptyList()
        fd?.let { try { Os.close(it) } catch (_: Exception) { } }
        fd = null
    }

    fun shutdown() {
        stop()
        dns.shutdownNow()
        scanner.shutdown()
    }

    /** Port-scan one host again (e.g. from its detail dialog). */
    fun scanServices(h: Host) {
        if (portscan) scanner.submit(h)
    }

    /** Turning it on checks every device that currently answers; new devices get checked when found. */
    fun setPortscan(on: Boolean) {
        portscan = on
        if (on) answeringHosts().forEach { scanner.submit(it) }
    }

    private fun answeringHosts(): List<Host> =
        synchronized(lock) { hosts.filter { it.n > 0 && it.streak == 0 } }

    /** Probe every address not yet known. Known hosts (including grey ones) are kept. */
    fun rescan() {
        if (scanning || !running) return
        scanning = true
        // With Portscan on: re-check ports on every host that currently answers;
        // offline hosts keep what was found earlier. New hosts get checked when added.
        if (portscan) answeringHosts().forEach { scanner.submit(it) }
        Thread({ scanLoop() }, "lg-scan").apply { isDaemon = true; start() }
    }

    private fun scanLoop() {
        try {
            val addrs = subnet.addresses()
            for (round in 0 until 2) {
                for (a in addrs) {
                    if (!running) return
                    val known = synchronized(lock) { byKey.containsKey(ipKey(a)) }
                    if (!known) send(a, null)
                    Thread.sleep(2) // pace: ~500 probes/s
                }
                Thread.sleep(300)
            }
            Thread.sleep(1000) // let late replies arrive
        } catch (_: InterruptedException) {
        } finally {
            scanning = false
        }
    }

    private fun send(a: Inet4Address, h: Host?) {
        val f = fd ?: return
        val k = ipKey(a)
        val s = synchronized(lock) {
            seq = (seq + 1) and 0xffff
            val mk = ((k.toLong() and 0xffffffffL) shl 16) or seq.toLong()
            val p = Pending(h, System.nanoTime(), mk)
            pending[mk] = p
            fifo.addLast(p)
            if (h != null) h.sent++
            seq
        }
        val pkt = echo(s)
        try {
            Os.sendto(f, pkt, 0, pkt.size, 0, a, 0)
        } catch (_: Exception) {
            // e.g. no route: leave it pending, it will time out as a miss
        }
        sentCount.incrementAndGet()
    }

    private fun sendLoop() {
        val batch = ArrayList<Host>()
        while (running) {
            val now = System.nanoTime()
            val iv = cfg.intervalMs * 1_000_000L
            val to = cfg.timeoutMs * 1_000_000L
            batch.clear()
            synchronized(lock) {
                for (h in hosts) {
                    if (now >= h.nextDue) {
                        batch.add(h)
                        h.nextDue = if (h.nextDue + iv < now) now + iv else h.nextDue + iv
                    }
                }
                while (true) {
                    val p = fifo.firstOrNull() ?: break
                    val limit = if (p.host == null) maxOf(to, 1_000_000_000L) else to
                    if (now - p.t <= limit) break
                    fifo.removeFirst()
                    if (pending[p.mapKey] === p) {
                        pending.remove(p.mapKey)
                        p.host?.record(false, 0f)
                    }
                }
            }
            for (h in batch) send(h.addr, h)
            try {
                Thread.sleep(2)
            } catch (_: InterruptedException) {
                return
            }
        }
    }

    private fun recvLoop() {
        val buf = ByteArray(1500)
        val src = InetSocketAddress(0)
        while (running) {
            val f = fd ?: break
            val n = try {
                Os.recvfrom(f, buf, 0, buf.size, 0, src)
            } catch (_: ErrnoException) {
                continue // receive timeout (lets us notice stop())
            } catch (_: Exception) {
                continue
            }
            val t = System.nanoTime()
            var off = 0
            if (n >= 20 && ((buf[0].toInt() ushr 4) and 0xf) == 4) off = (buf[0].toInt() and 0x0f) * 4
            if (n - off < 8 || buf[off].toInt() != 0) continue // 0 = echo reply
            val s = ((buf[off + 6].toInt() and 255) shl 8) or (buf[off + 7].toInt() and 255)
            val a = src.address as? Inet4Address ?: continue
            val k = ipKey(a)
            val mk = ((k.toLong() and 0xffffffffL) shl 16) or s.toLong()
            var added: Host? = null
            synchronized(lock) {
                val p = pending.remove(mk)
                if (p != null) {
                    val h = p.host
                    if (h != null) h.record(true, (t - p.t) / 1_000_000f)
                    else if (!byKey.containsKey(k)) added = addLocked(a)
                }
            }
            added?.let {
                resolve(it)
                if (portscan) scanner.submit(it)
            }
        }
    }

    private fun addLocked(a: Inet4Address): Host {
        val h = Host(a, cfg.window)
        h.nextDue = System.nanoTime() + Random.nextLong(cfg.intervalMs * 1_000_000L + 1)
        byKey[h.key] = h
        var i = hosts.binarySearch { Integer.compareUnsigned(it.key, h.key) }
        if (i < 0) i = -i - 1
        hosts.add(i, h)
        version++
        return h
    }

    private fun resolve(h: Host) {
        try {
            dns.execute {
                try {
                    val nm = InetAddress.getByAddress(h.addr.address).canonicalHostName
                    if (nm != null && nm != h.ip) h.name = nm
                } catch (_: Exception) {
                }
            }
        } catch (_: RejectedExecutionException) {
        }
    }

    private fun echo(s: Int): ByteArray {
        val b = ByteArray(24)
        b[0] = 8 // echo request (kernel sets the ID for ping sockets)
        b[6] = (s ushr 8).toByte()
        b[7] = s.toByte()
        val tag = "LanGrid echo pkt".toByteArray()
        System.arraycopy(tag, 0, b, 8, 16)
        var sum = 0
        var i = 0
        while (i < b.size) {
            sum += ((b[i].toInt() and 255) shl 8) or (b[i + 1].toInt() and 255)
            i += 2
        }
        while (sum ushr 16 != 0) sum = (sum and 0xffff) + (sum ushr 16)
        val c = sum.inv() and 0xffff
        b[2] = (c ushr 8).toByte()
        b[3] = c.toByte()
        return b
    }
}
