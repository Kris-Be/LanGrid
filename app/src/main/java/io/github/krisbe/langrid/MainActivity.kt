package io.github.krisbe.langrid

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import java.util.Locale

class MainActivity : Activity() {
    private val bg = 0xFF0E1114.toInt()
    private val panel = 0xFF090B0D.toInt()
    private val muted = 0xFF8A919A.toInt()

    private val cfg = Config()
    private var engine: Engine? = null
    private var scannedOnce = false
    private var started = false
    private lateinit var prefs: SharedPreferences

    private lateinit var wall: WallView
    private lateinit var infoTv: TextView
    private var subnetText = ""
    private lateinit var msgTv: TextView
    private lateinit var rescanBtn: Button
    private lateinit var portBtn: Button
    private val btnDark = 0xFF1C2229.toInt()
    private val btnOn = 0xFF2F7BF5.toInt()
    private val chips = arrayOfNulls<TextView>(4)

    private val ui = Handler(Looper.getMainLooper())
    private var lastSent = 0L
    private var lastT = 0L
    private var pps = 0L
    private var lastVersion = -1
    private var ticks = 0

    private val tick = object : Runnable {
        override fun run() {
            refresh()
            ui.postDelayed(this, 50) // 20 fps
        }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        prefs = getSharedPreferences("langrid", MODE_PRIVATE)
        cfg.intervalMs = prefs.getInt("interval", 200)
        cfg.slowMs = prefs.getFloat("slow", 20f)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        @Suppress("DEPRECATION")
        window.statusBarColor = panel
        @Suppress("DEPRECATION")
        window.navigationBarColor = bg
        buildUi()
        newEngine()
    }

    override fun onStart() {
        super.onStart()
        started = true
        startEngine()
        ui.post(tick)
    }

    override fun onStop() {
        started = false
        ui.removeCallbacks(tick)
        engine?.stop() // no pinging in the background
        super.onStop()
    }

    override fun onDestroy() {
        engine?.shutdown()
        super.onDestroy()
    }

    private fun startEngine() {
        val e = engine ?: return
        e.start()
        if (!scannedOnce) {
            scannedOnce = true
            e.rescan()
        }
    }

    private fun newEngine() {
        engine?.shutdown()
        engine = null
        lastVersion = -1
        val custom = prefs.getString("subnet", "")!!.trim()
        val sn = if (custom.isNotEmpty()) Subnet.parse(custom) else Subnet.detect(this)
        wall.engine = null
        if (sn == null) {
            subnetText = if (custom.isEmpty()) "no Wi-Fi" else "bad IP range"
            return
        }
        val e = Engine(cfg, sn)
        engine = e
        scannedOnce = false
        wall.engine = e
        subnetText = if (sn.iface.isNotEmpty()) "$sn · ${sn.iface}" else sn.toString()
        e.setPortscan(prefs.getBoolean("portscan", false))
        wall.requestLayout()
    }

    // ------------------------------------------------------------------ UI

    private fun pill(text: String, color: Int, textColor: Int): Button = Button(this).apply {
        this.text = text
        isAllCaps = false
        setTextColor(textColor)
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
        typeface = Typeface.DEFAULT_BOLD
        minHeight = 0; minimumHeight = 0; minWidth = 0; minimumWidth = 0
        setPadding(dp(12), dp(7), dp(12), dp(7))
        stateListAnimator = null
        background = GradientDrawable().apply { cornerRadius = dp(8).toFloat(); setColor(color) }
    }

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
            fitsSystemWindows = true
        }

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(panel)
            setPadding(dp(12), dp(10), dp(12), dp(10))
        }

        // Row 1: title, settings, RESCAN
        val row1 = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        val title = TextView(this).apply {
            val s = SpannableString("LanGrid")
            s.setSpan(ForegroundColorSpan(STATE_COLORS[GREEN]), 3, 7, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            text = s
            setTextColor(Color.WHITE)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f)
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        }
        val gear = pill("⚙", btnDark, Color.WHITE).apply { setOnClickListener { showSettings() } }
        rescanBtn = pill("Rescan subnet", STATE_COLORS[GREEN], Color.BLACK).apply {
            setOnClickListener {
                val e = engine
                if (e == null) {
                    newEngine(); if (started) startEngine()
                } else {
                    e.rescan()
                }
            }
        }
        row1.addView(title, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        row1.addView(gear)
        row1.addView(rescanBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(6) })

        // Row 2: IP range, Portscan toggle, state counts
        val row2 = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, dp(8), 0, 0)
        }
        val ipBtn = pill("IP range", btnDark, Color.WHITE).apply { setOnClickListener { showIpRange() } }
        portBtn = pill("Portscan", btnDark, Color.WHITE).apply {
            setOnClickListener {
                val on = !prefs.getBoolean("portscan", false)
                prefs.edit().putBoolean("portscan", on).apply()
                engine?.setPortscan(on)
                stylePortBtn(on)
                if (on) Toast.makeText(this@MainActivity, "Checking ${SERVICE_DEFS.size} common ports on each device", Toast.LENGTH_SHORT).show()
            }
        }
        stylePortBtn(prefs.getBoolean("portscan", false))
        row2.addView(ipBtn)
        row2.addView(portBtn, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(6) })
        row2.addView(View(this), LinearLayout.LayoutParams(0, 1, 1f))
        for (i in 0 until 4) {
            val chip = TextView(this).apply {
                text = "0"
                gravity = Gravity.CENTER
                minWidth = dp(30)
                setTextColor(if (i == RED || i == GREY) Color.WHITE else Color.BLACK)
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
                typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
                setPadding(dp(5), dp(2), dp(5), dp(2))
                background = GradientDrawable().apply { cornerRadius = dp(10).toFloat(); setColor(STATE_COLORS[i]) }
            }
            chips[i] = chip
            row2.addView(chip, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginStart = dp(4) })
        }

        // Row 3: range · interface · rate
        infoTv = TextView(this).apply {
            setTextColor(muted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
            typeface = Typeface.MONOSPACE
            maxLines = 1
            ellipsize = android.text.TextUtils.TruncateAt.END
            setPadding(0, dp(6), 0, 0)
        }

        header.addView(row1)
        header.addView(row2)
        header.addView(infoTv)

        msgTv = TextView(this).apply {
            setTextColor(muted)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            gravity = Gravity.CENTER
            setPadding(dp(20), dp(40), dp(20), dp(20))
            visibility = View.GONE
        }

        wall = WallView(this)
        wall.onServiceTap = { h, s -> openService(h, s) }
        wall.onHostTap = { h -> showHost(h) }
        val scroll = ScrollView(this).apply { addView(wall) }

        root.addView(header)
        root.addView(msgTv)
        root.addView(scroll, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(root)
    }

    private fun refresh() {
        ticks++
        val e = engine
        if (e == null) {
            rescanBtn.isEnabled = true
            rescanBtn.text = "Rescan subnet"
            infoTv.text = subnetText
            msgTv.visibility = View.VISIBLE
            msgTv.text = if (prefs.getString("subnet", "")!!.isEmpty())
                "No Wi-Fi network found.\nConnect to Wi-Fi, or set one with IP range."
            else "Can't use the IP range that's set. Tap IP range to fix it."
            // Auto-retry detection every 2 s (e.g. Wi-Fi just connected)
            if (ticks % 40 == 0 && prefs.getString("subnet", "")!!.isEmpty()) {
                newEngine(); if (engine != null && started) startEngine()
            }
            return
        }

        val now = System.nanoTime()
        val sent = e.sentCount.get()
        if (lastT == 0L) { lastT = now; lastSent = sent }
        if (now - lastT > 500_000_000L) {
            pps = (sent - lastSent) * 1_000_000_000L / (now - lastT)
            lastSent = sent; lastT = now
        }
        val counts = IntArray(4)
        var count = 0
        var ver = 0
        synchronized(e.lock) {
            for (h in e.hosts) counts[h.state(now, cfg)]++
            count = e.hosts.size
            ver = e.version
        }
        for (i in 0 until 4) {
            val s = counts[i].toString()
            if (chips[i]!!.text != s) chips[i]!!.text = s
        }
        infoTv.text = String.format(Locale.US, "%s · %,d pings/s · %d ms", subnetText, pps, cfg.intervalMs)

        rescanBtn.isEnabled = !e.scanning && e.running
        rescanBtn.text = if (e.scanning) "Scanning…" else "Rescan subnet"
        rescanBtn.alpha = if (rescanBtn.isEnabled) 1f else 0.6f

        val err = e.error
        when {
            err != null -> { msgTv.visibility = View.VISIBLE; msgTv.text = err }
            count == 0 -> {
                msgTv.visibility = View.VISIBLE
                msgTv.text = if (e.scanning) "Scanning ${e.subnet}…" else "No devices answered on ${e.subnet}.\nTap Rescan subnet to try again."
            }
            else -> msgTv.visibility = View.GONE
        }

        if (ver != lastVersion) {
            lastVersion = ver
            wall.requestLayout()
        }
        wall.invalidate()
    }

    /** Web UI -> browser. No GUI -> hand to an app if there's a scheme (VLC, VNC, SSH client), else just say what it is. */
    private fun openService(h: Host, s: Service) {
        val url = s.url
        val def = s.def
        if (url != null) {
            launch(Uri.parse(url), "No browser found to open $url")
            return
        }
        val scheme = def.scheme
        if (scheme != null) {
            val uri = Uri.parse("$scheme://${h.ip}:${def.port}" + if (scheme == "rtsp") "/" else "")
            launch(uri, "${def.name} on port ${def.port}: no app installed that opens $scheme:// links")
            return
        }
        Toast.makeText(this, "${def.name} on port ${def.port}: ${s.note}", Toast.LENGTH_LONG).show()
    }

    private fun launch(uri: Uri, failMsg: String) {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, uri))
        } catch (_: ActivityNotFoundException) {
            Toast.makeText(this, failMsg, Toast.LENGTH_LONG).show()
        }
    }

    /** Tap on a tile (or its "+N" chip): every open port, each one tappable. */
    private fun showHost(h: Host) {
        val e = engine ?: return
        val list = h.services.orEmpty()
        val title = h.name?.let { "${h.ip} · ${it.substringBefore('.')}" } ?: h.ip
        val b = AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert).setTitle(title)
        if (!e.portscan) {
            b.setMessage("Portscan is off.\nTurn on Portscan in the top bar to see which services this device runs.")
        } else if (list.isEmpty()) {
            b.setMessage(
                when {
                    h.svcBusy -> "Checking ports…"
                    h.services == null -> "Ports not checked yet."
                    else -> "None of the ${SERVICE_DEFS.size} known ports are open."
                }
            )
        } else {
            val rows = list.map { s ->
                val mark = if (s.hasGui) "▶" else "·"
                val extra = if (s.hasGui) "" else "\n    ${s.note}"
                "$mark ${s.def.name}  :${s.def.port}$extra"
            }.toTypedArray()
            b.setItems(rows) { _, i -> openService(h, list[i]) }
        }
        if (e.portscan) b.setNeutralButton("Re-check ports") { _, _ -> e.scanServices(h) }
        b.setPositiveButton("Close", null)
        b.show()
    }

    private fun stylePortBtn(on: Boolean) {
        portBtn.background = GradientDrawable().apply {
            cornerRadius = dp(8).toFloat()
            setColor(if (on) btnOn else btnDark)
        }
        portBtn.alpha = if (on) 1f else 0.85f
    }

    private fun dialogBox(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(22), dp(8), dp(22), 0)
    }

    private fun field(box: LinearLayout, label: String, value: String, hint: String, numeric: Boolean): EditText {
        box.addView(TextView(this).apply { text = label; setPadding(0, dp(10), 0, 0) })
        val et = EditText(this).apply {
            setText(value)
            this.hint = hint
            inputType = if (numeric) InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL else InputType.TYPE_CLASS_TEXT
            isSingleLine = true
        }
        box.addView(et)
        return et
    }

    private fun applyRange(newSub: String) {
        if (newSub.isNotEmpty() && Subnet.parse(newSub) == null) {
            Toast.makeText(this, "Can't use \"$newSub\" (e.g. 192.168.1.0/24, at most /20)", Toast.LENGTH_LONG).show()
            return
        }
        if (newSub == prefs.getString("subnet", "")) return
        prefs.edit().putString("subnet", newSub).apply()
        newEngine()
        if (started) startEngine()
    }

    /** IP range to watch. Empty = take it from the Wi-Fi connection. Changing it starts a fresh wall. */
    private fun showIpRange() {
        val box = dialogBox()
        val current = prefs.getString("subnet", "")!!
        val sub = field(box, "IP range (empty = automatic from Wi-Fi)", current, "e.g. 192.168.1.0/24 or 192.168.1.x", false)
        box.addView(TextView(this).apply {
            text = "Now watching: $subnetText"
            setTextColor(muted)
            setPadding(0, dp(6), 0, 0)
        })
        AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("IP range")
            .setView(box)
            .setPositiveButton("Apply") { _, _ -> applyRange(sub.text.toString().trim()) }
            .setNeutralButton("Automatic") { _, _ -> applyRange("") }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun showSettings() {
        val box = dialogBox()
        val iv = field(box, "Ping interval per device (ms)", cfg.intervalMs.toString(), "200", true)
        val sl = field(box, "Orange at or above (ms)", cfg.slowMs.toString().removeSuffix(".0"), "20", true)
        AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("Settings")
            .setView(box)
            .setPositiveButton("Apply") { _, _ ->
                cfg.intervalMs = iv.text.toString().toFloatOrNull()?.toInt()?.coerceIn(20, 10_000) ?: cfg.intervalMs
                cfg.slowMs = sl.text.toString().toFloatOrNull()?.coerceIn(0.1f, 10_000f) ?: cfg.slowMs
                prefs.edit().putInt("interval", cfg.intervalMs).putFloat("slow", cfg.slowMs).apply()
            }
            .setNegativeButton("Cancel", null)
            .show()
    }
}
