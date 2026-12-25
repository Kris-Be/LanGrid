package io.github.krisbe.langrid

import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URL
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.RejectedExecutionException
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509TrustManager

enum class Kind { HTTP, HTTPS, TCP }

/**
 * A port worth checking. [prio] orders the chips (lower = further left in the
 * list, web UIs first). [scheme] lets a non-web service still be handed to an
 * installed app (VLC for rtsp://, a VNC or SSH client).
 */
class ServiceDef(
    val port: Int,
    val label: String,
    val name: String,
    val kind: Kind,
    val prio: Int,
    val scheme: String? = null,
)

/** A port found open on a host. [url] is non-null only when it serves a browser UI. */
class Service(val def: ServiceDef, val url: String?, val note: String) {
    val hasGui get() = url != null
}

val SERVICE_DEFS = listOf(
    // web UIs (clickable when they answer with HTML, a redirect or a login prompt)
    ServiceDef(8123, "HA", "Home Assistant", Kind.HTTP, 0),
    ServiceDef(1880, "Node", "Node-RED", Kind.HTTP, 1),
    ServiceDef(3000, "Graf", "Grafana", Kind.HTTP, 2),
    ServiceDef(80, "HTML", "Web page (Tasmota, ESPHome, router, …)", Kind.HTTP, 3),
    ServiceDef(443, "HTTPS", "Web page over HTTPS", Kind.HTTPS, 4),
    ServiceDef(8080, "8080", "Web UI on 8080 (zigbee2mqtt, …)", Kind.HTTP, 5),
    ServiceDef(8086, "Influx", "InfluxDB", Kind.HTTP, 6),
    ServiceDef(6052, "ESPH", "ESPHome dashboard", Kind.HTTP, 7),
    ServiceDef(4000, "4000", "Web UI on 4000 (TeslaMate, …)", Kind.HTTP, 8),
    ServiceDef(9090, "Prom", "Prometheus", Kind.HTTP, 9),
    ServiceDef(19999, "Netd", "Netdata", Kind.HTTP, 10),
    ServiceDef(3001, "Kuma", "Uptime Kuma", Kind.HTTP, 11),
    ServiceDef(61208, "Glnc", "Glances", Kind.HTTP, 12),
    ServiceDef(8006, "PVE", "Proxmox", Kind.HTTPS, 13),
    ServiceDef(9000, "9000", "Web UI on 9000 (Portainer, …)", Kind.HTTP, 14),
    ServiceDef(9443, "9443", "Web UI on 9443 (Portainer, …)", Kind.HTTPS, 15),
    ServiceDef(8443, "8443", "Web UI on 8443 (UniFi, …)", Kind.HTTPS, 16),
    ServiceDef(5000, "5000", "Web UI on 5000 (Frigate, …)", Kind.HTTP, 17),
    ServiceDef(9100, "9100", "node_exporter (or a printer)", Kind.HTTP, 18),
    // no browser UI
    ServiceDef(1883, "MQTT", "MQTT broker", Kind.TCP, 30),
    ServiceDef(8883, "MQTTS", "MQTT broker (TLS)", Kind.TCP, 31),
    ServiceDef(6053, "ESPapi", "ESPHome native API", Kind.TCP, 32),
    ServiceDef(502, "Modbus", "Modbus TCP (inverter, meter, …)", Kind.TCP, 33),
    ServiceDef(554, "RTSP", "RTSP camera stream", Kind.TCP, 34, "rtsp"),
    ServiceDef(5900, "VNC", "VNC remote desktop", Kind.TCP, 35, "vnc"),
    ServiceDef(3389, "RDP", "Windows Remote Desktop", Kind.TCP, 36),
    ServiceDef(22, "SSH", "SSH", Kind.TCP, 37, "ssh"),
    ServiceDef(445, "SMB", "Windows / Samba file share", Kind.TCP, 38),
)

/**
 * TCP connect scan of SERVICE_DEFS, then an HTTP(S) GET / on each open web
 * port to decide whether there's a page a browser can show.
 *
 * Two pools so a host job never waits on tasks queued behind itself.
 */
class ServiceScanner {
    private val hostPool: ExecutorService = Executors.newFixedThreadPool(4)
    private val portPool: ExecutorService = Executors.newFixedThreadPool(48)

    fun submit(h: Host, onDone: () -> Unit = {}) {
        if (h.svcBusy) return
        h.svcBusy = true
        try {
            hostPool.execute {
                try {
                    h.services = scan(h)
                } catch (_: Exception) {
                } finally {
                    h.svcBusy = false
                    onDone()
                }
            }
        } catch (_: RejectedExecutionException) {
            h.svcBusy = false
        }
    }

    fun shutdown() {
        hostPool.shutdownNow()
        portPool.shutdownNow()
    }

    private fun scan(h: Host): List<Service> {
        val tasks = SERVICE_DEFS.map { def -> Callable { probe(h, def) } }
        return portPool.invokeAll(tasks)
            .mapNotNull { f -> try { f.get() } catch (_: Exception) { null } }
            .sortedWith(compareBy({ !it.hasGui }, { it.def.prio }))
    }

    private fun probe(h: Host, def: ServiceDef): Service? {
        if (!tcpOpen(h, def.port)) return null
        return when (def.kind) {
            Kind.TCP -> Service(def, null, "port open, no web interface")
            Kind.HTTP, Kind.HTTPS -> {
                val scheme = if (def.kind == Kind.HTTPS) "https" else "http"
                val default = (def.kind == Kind.HTTP && def.port == 80) || (def.kind == Kind.HTTPS && def.port == 443)
                val url = "$scheme://${h.ip}" + (if (default) "" else ":${def.port}") + "/"
                val r = httpProbe(url)
                if (r.gui) Service(def, url, r.note) else Service(def, null, r.note)
            }
        }
    }

    private fun tcpOpen(h: Host, port: Int): Boolean = try {
        // On a LAN a closed port answers with RST at once; only firewalled
        // ports wait for the timeout.
        Socket().use { it.connect(InetSocketAddress(h.addr, port), 600); true }
    } catch (_: Exception) {
        false
    }

    private class ProbeResult(val gui: Boolean, val note: String)

    private fun httpProbe(url: String): ProbeResult {
        var c: HttpURLConnection? = null
        return try {
            c = URL(url).openConnection() as HttpURLConnection
            if (c is HttpsURLConnection) {
                // Home devices nearly always use self-signed certificates. This only
                // applies to this one probe connection; the browser does its own checks.
                c.sslSocketFactory = trustAll
                c.hostnameVerifier = HostnameVerifier { _, _ -> true }
            }
            c.instanceFollowRedirects = false
            c.connectTimeout = 1500
            c.readTimeout = 2500
            c.setRequestProperty("User-Agent", "LanGrid")
            c.setRequestProperty("Accept", "text/html,*/*")
            val code = c.responseCode
            val ct = c.contentType ?: ""
            when {
                ct.contains("html", ignoreCase = true) -> ProbeResult(true, "web page (HTTP $code)")
                code in 300..399 -> ProbeResult(true, "redirects to a web page")
                code == 401 -> ProbeResult(true, "web page behind a login")
                else -> ProbeResult(false, "answers HTTP $code ${ct.substringBefore(';')} — API only, no web page".trim())
            }
        } catch (e: Exception) {
            ProbeResult(false, "port open, doesn't answer HTTP")
        } finally {
            try { c?.disconnect() } catch (_: Exception) { }
        }
    }

    private val trustAll: SSLSocketFactory by lazy {
        val tm = object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun checkServerTrusted(chain: Array<out X509Certificate>?, authType: String?) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = arrayOf()
        }
        SSLContext.getInstance("TLS").apply { init(null, arrayOf(tm), SecureRandom()) }.socketFactory
    }
}
