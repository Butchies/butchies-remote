package de.butchies.remote

import android.app.Activity
import android.content.Context
import android.content.DialogInterface
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.hardware.biometrics.BiometricPrompt
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.*
import org.json.JSONArray
import org.json.JSONObject
import java.net.URL
import java.security.MessageDigest
import java.util.UUID
import kotlin.math.PI
import kotlin.math.sin

/** Butchies Remote – komplett ohne WebView, ohne Fremdbibliotheken. Alles wird hier gezeichnet. */
class MainActivity : Activity() {
    private val BG = 0xFFF8FBFF.toInt(); private val INK = 0xFF0F2547.toInt(); private val MUT = 0xFF6B7F9E.toInt()
    private val BLUE = 0xFF1D4ED8.toInt(); private val SKY = 0xFF0EA5E9.toInt(); private val LINE = 0xFFDBE7F7.toInt()
    private val OK = 0xFF16A34A.toInt(); private val BAD = 0xFFDC2626.toInt()

    private val ui = Handler(Looper.getMainLooper())
    private val prefs get() = getSharedPreferences("butchies", Context.MODE_PRIVATE)
    private var hub = ""; private var token = ""; private var user = ""; private var dev = ""
    private var tab = "home"
    private var data: JSONObject? = null
    private var err = ""
    private var visible = false
    private var content: LinearLayout? = null
    private var titleView: TextView? = null
    private var tabBar: LinearLayout? = null
    private var screen = "none"   // login | main | chat | lock

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()
    private fun rect(color: Int, r: Int = 16, stroke: Int = 0) = GradientDrawable().apply {
        setColor(color); cornerRadius = dp(r).toFloat(); if (stroke != 0) setStroke(dp(1), stroke)
    }
    private fun tv(text: String, size: Float = 15f, color: Int = INK, bold: Boolean = false) = TextView(this).apply {
        this.text = text; textSize = size; setTextColor(color); if (bold) typeface = Typeface.DEFAULT_BOLD
    }
    private fun lp(w: Int = ViewGroup.LayoutParams.MATCH_PARENT, h: Int = ViewGroup.LayoutParams.WRAP_CONTENT, m: Int = 0) =
        LinearLayout.LayoutParams(w, h).apply { setMargins(dp(m), dp(m), dp(m), dp(m)) }
    private fun btn(text: String, primary: Boolean = true, bad: Boolean = false, on: () -> Unit) = Button(this).apply {
        this.text = text; isAllCaps = false; textSize = 14f
        setTextColor(if (primary || bad) Color.WHITE else INK)
        background = rect(if (bad) BAD else if (primary) BLUE else LINE, 12)
        setPadding(dp(14), 0, dp(14), 0); minHeight = dp(44); minimumHeight = dp(44)
        setOnClickListener { on() }
    }
    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        window.statusBarColor = BLUE
        hub = prefs.getString("hub", "") ?: ""; token = prefs.getString("token", "") ?: ""
        user = prefs.getString("user", "") ?: ""
        dev = prefs.getString("dev", "") ?: ""
        if (dev.isEmpty()) { dev = UUID.randomUUID().toString(); prefs.edit().putString("dev", dev).apply() }
        window.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        splash()
    }

    override fun onResume() { super.onResume(); visible = true; if (screen == "main") poll() }
    override fun onPause() { visible = false; ui.removeCallbacksAndMessages(null); super.onPause() }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        when (screen) { "chat" -> showMain(); "main" -> if (tab != "home") { tab = "home"; draw() } else finish(); else -> finish() }
    }

    // ---------- Start ----------
    private fun splash() {
        screen = "splash"
        val root = FrameLayout(this).apply { setBackgroundColor(BG) }
        root.addView(RingsView(this))
        root.addView(tv("Butchies Remote", 24f, BLUE, true).apply { gravity = Gravity.CENTER }, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply { bottomMargin = dp(120) })
        setContentView(root)
        Thread { chime() }.start()
        ui.postDelayed({ unlock() }, 2400)
    }

    /** Dreiklang (C-E-G) selbst erzeugt – keine Tondatei nötig. */
    private fun chime() {
        try {
            val sr = 22050; val n = sr * 2; val pcm = ShortArray(n)
            val notes = doubleArrayOf(523.25, 659.25, 783.99)
            for (k in notes.indices) {
                val st = (k * 0.16 * sr).toInt()
                for (i in 0 until n - st) {
                    val e = Math.exp(-i / (sr * 0.45)); val v = sin(2 * PI * notes[k] * i / sr) * e * 0.22
                    pcm[st + i] = (pcm[st + i] + (v * 32767).toInt()).coerceIn(-32767, 32767).toShort()
                }
            }
            val t = AudioTrack(AudioManager.STREAM_MUSIC, sr, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT, n * 2, AudioTrack.MODE_STATIC)
            t.write(pcm, 0, n); t.play(); Thread.sleep(2200); t.release()
        } catch (e: Exception) { }
    }

    private fun bioAvailable() = Build.VERSION.SDK_INT >= 28 && (packageManager.hasSystemFeature("android.hardware.fingerprint") ||
        packageManager.hasSystemFeature("android.hardware.biometrics.face"))

    private fun unlock() {
        if (prefs.getBoolean("bio", false) && bioAvailable()) {
            screen = "lock"
            setContentView(FrameLayout(this).apply { setBackgroundColor(BG) })
            val p = BiometricPrompt.Builder(this).setTitle("Butchies Remote").setSubtitle("Mit Fingerabdruck oder Gesicht öffnen")
                .setNegativeButton("Abbrechen", mainExecutor, DialogInterface.OnClickListener { _, _ -> finish() }).build()
            p.authenticate(CancellationSignal(), mainExecutor, object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(r: BiometricPrompt.AuthenticationResult) { afterLock() }
                override fun onAuthenticationError(c: Int, s: CharSequence) { finish() }
            })
        } else afterLock()
    }

    private fun sha(s: String) = MessageDigest.getInstance("SHA-256").digest(("butchies$s").toByteArray()).joinToString("") { "%02x".format(it) }

    private fun afterLock() {
        val pin = prefs.getString("pin", "") ?: ""
        if (pin.isNotEmpty()) pinScreen(pin) else if (token.isEmpty()) loginScreen("") else showMain()
    }

    private fun page(): LinearLayout {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(22), dp(60), dp(22), dp(22)) }
        setContentView(ScrollView(this).apply { setBackgroundColor(BG); isFillViewport = true; addView(col) })
        return col
    }

    private fun input(hint: String, pw: Boolean = false, num: Boolean = false, text: String = "") = EditText(this).apply {
        this.hint = hint; setText(text); setSingleLine(); textSize = 16f; setTextColor(INK)
        background = rect(Color.WHITE, 12, LINE); setPadding(dp(14), dp(12), dp(14), dp(12))
        inputType = if (pw) InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
        else if (num) InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD else InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_URI
    }

    private fun pinScreen(pin: String) {
        screen = "lock"
        val col = page()
        col.addView(tv("PIN eingeben", 22f, BLUE, true)); val e = input("PIN", num = true)
        col.addView(e, lp(m = 8)); val m = tv("", 14f, BAD); col.addView(m)
        col.addView(btn("Öffnen") { if (sha(e.text.toString()) == pin) { if (token.isEmpty()) loginScreen("") else showMain() } else m.text = "Falsche PIN" }, lp(m = 8))
    }

    // ---------- Anmelden ----------
    private fun loginScreen(msg: String, needCode: Boolean = false) {
        screen = "login"; ui.removeCallbacksAndMessages(null)
        val col = page()
        col.addView(tv("Butchies Remote", 26f, BLUE, true))
        col.addView(tv("Anmelden beim Hub auf deinem NAS", 14f, MUT), lp(m = 4))
        val h = input("Hub-Adresse (z. B. 192.168.178.20:8099)", text = hub); val u = input("Benutzername", text = user)
        val p = input("Passwort", pw = true); val c = input("2-Schritt-Code", num = true)
        col.addView(h, lp(m = 6)); col.addView(u, lp(m = 6)); col.addView(p, lp(m = 6))
        if (needCode) col.addView(c, lp(m = 6))
        val e = tv(msg, 14f, BAD); col.addView(e, lp(m = 6))
        col.addView(btn("Anmelden") {
            var a = h.text.toString().trim(); if (a.isNotEmpty() && !a.startsWith("http")) a = "http://$a"
            hub = a; e.setTextColor(MUT); e.text = "Melde an …"
            Thread {
                val body = JSONObject().put("user", u.text.toString().trim()).put("password", p.text.toString())
                    .put("device", dev).put("devname", Build.MODEL ?: "Handy")
                if (needCode) body.put("code", c.text.toString())
                try {
                    val r = Net.hub(hub, "/api/login", body, "")
                    token = r.getString("token"); user = r.getString("user")
                    prefs.edit().putString("hub", hub).putString("token", token).putString("user", user).apply()
                    ui.post { showMain() }
                } catch (x: Net.Err) {
                    ui.post { if (x.code == "code") loginScreen("Bitte den 2-Schritt-Code eingeben.", true) else { e.setTextColor(BAD); e.text = x.message } }
                }
            }.start()
        }, lp(m = 6))
        col.addView(tv("Von unterwegs: erst VPN (Tailscale / FRITZ!Box) einschalten, dann anmelden.", 12f, MUT), lp(m = 6))
    }

    // ---------- Hauptbild ----------
    private fun showMain() {
        screen = "main"
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(BG) }
        val head = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; setPadding(dp(18), dp(40), dp(18), dp(14))
            background = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, intArrayOf(BLUE, SKY))
        }
        titleView = tv("Butchies Remote", 20f, Color.WHITE, true); head.addView(titleView)
        val live = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        val dot = View(this).apply { background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(0xFF4ADE80.toInt()) } }
        live.addView(dot, LinearLayout.LayoutParams(dp(9), dp(9)))
        live.addView(tv("  verbunden · alle 3 s aktualisiert", 12f, 0xCCFFFFFF.toInt()))
        head.addView(live)
        dot.animate().alpha(0.25f).setDuration(900).withEndAction(object : Runnable {   // sanftes Pulsieren, fast gratis
            var up = false
            override fun run() { up = !up; dot.animate().alpha(if (up) 1f else 0.25f).setDuration(900).withEndAction(this).start() }
        }).start()
        root.addView(head)
        val sv = ScrollView(this); content = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), dp(12), dp(12), dp(12)) }
        sv.addView(content); root.addView(sv, LinearLayout.LayoutParams(-1, 0, 1f))
        tabBar = LinearLayout(this).apply { setBackgroundColor(Color.WHITE) }
        root.addView(tabBar)
        setContentView(root)
        draw()
        if (visible || true) poll()
    }

    private val TABS = listOf("home" to "Übersicht", "vc" to "Converter", "es" to "Encode", "ki" to "KI", "set" to "Mehr")

    private fun poll() {
        ui.removeCallbacksAndMessages(null)
        Thread {
            try { data = Net.hub(hub, "/api/overview", null, token); err = "" }
            catch (x: Net.Err) { if (x.code == "login") { ui.post { token = ""; prefs.edit().remove("token").apply(); loginScreen("Bitte neu anmelden.") }; return@Thread }; err = x.message ?: "Fehler" }
            ui.post { if (screen == "main") { draw(); if (visible) ui.postDelayed({ poll() }, 3000) } }
        }.start()
    }

    private fun draw() {
        val c = content ?: return
        titleView?.text = TABS.first { it.first == tab }.second.let { if (tab == "home") "Butchies Remote" else it }
        tabBar?.removeAllViews()
        for ((k, n) in TABS) tabBar?.addView(tv(n, 12f, if (k == tab) BLUE else MUT, k == tab).apply {
            gravity = Gravity.CENTER; setPadding(0, dp(12), 0, dp(12)); setOnClickListener { tab = k; draw() }
        }, LinearLayout.LayoutParams(0, -2, 1f))
        c.removeAllViews()
        if (err.isNotEmpty()) c.addView(card().apply { addView(tv(err, 14f, BAD)) })
        if (tab == "set") { settings(c); return }
        val d = data ?: return
        val pend = d.optJSONArray("pending") ?: JSONArray()
        for (i in 0 until pend.length()) {
            val p = pend.getJSONObject(i)
            c.addView(card().apply {
                addView(tv("Neues Programm gefunden", 15f, INK, true)); addView(tv(p.optString("name"), 13f, MUT))
                addView(btn("Freigeben") { post("/api/approve", JSONObject().put("id", p.getString("id")).put("on", true)) }, lp(m = 4))
            })
        }
        val progs = d.optJSONArray("programs") ?: JSONArray()
        val kinds = if (tab == "home") listOf("vc", "es", "ki") else listOf(tab)
        for (k in kinds) {
            var p: JSONObject? = null
            for (i in 0 until progs.length()) if (progs.getJSONObject(i).optString("kind") == k) p = progs.getJSONObject(i)
            c.addView(programCard(k, p, tab != "home"), lp(m = 4))
        }
    }

    private fun card() = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = rect(Color.WHITE, 16, LINE); setPadding(dp(14), dp(12), dp(14), dp(12)) }
    private fun chip(text: String, good: Boolean) = tv(text, 12f, if (good) OK else MUT, true).apply { background = rect(if (good) 0x1A16A34A else LINE, 99); setPadding(dp(10), dp(3), dp(10), dp(3)) }
    private fun bar(pct: Double) = object : View(this) {
        val tr = rect(LINE, 99); val fi = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, intArrayOf(BLUE, 0xFF38BDF8.toInt())).apply { cornerRadius = dp(99).toFloat() }
        override fun onDraw(cv: android.graphics.Canvas) {
            tr.setBounds(0, 0, width, height); tr.draw(cv)
            fi.setBounds(0, 0, (width * pct.coerceIn(0.0, 100.0) / 100).toInt().coerceAtLeast(height), height); fi.draw(cv)
        }
    }

    private fun names() = mapOf("vc" to "🎞️ Video Converter AI", "es" to "🎵 Encode Studio AI", "ki" to "🧠 KI Studio")
    private fun eta(s: Double): String { val m = (s / 60).toInt(); return if (m < 1) "unter 1 Min" else if (m < 60) "$m Min" else "${m / 60} Std ${m % 60} Min" }
    private fun gb(b: Double) = "%.1f GB".format(b / 1e9)

    private fun programCard(k: String, p: JSONObject?, detail: Boolean): View {
        val c = card()
        val head = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        head.addView(tv(names()[k] ?: k, 16f, INK, true), LinearLayout.LayoutParams(0, -2, 1f))
        if (p == null) { head.addView(chip("nicht verbunden", false)); c.addView(head)
            c.addView(tv("Im Programm unter Einstellungen „Handy-Fernzugriff“ einschalten, dann hier freigeben.", 13f, MUT)); return c }
        val online = p.optBoolean("online"); val st = p.optJSONObject("status") ?: JSONObject(); val id = p.getString("id")
        head.addView(chip(if (online) "Online" else "Aus / schläft", online)); c.addView(head)
        if (!online) {
            c.addView(tv("Das Programm meldet sich gerade nicht.", 13f, MUT))
            if (p.optBoolean("mac")) c.addView(btn("PC aufwecken") { post("/api/wake", JSONObject().put("id", id)); toast("Weck-Signal gesendet") }, lp(m = 4))
            if (k == "ki") c.addView(btn("💬 KI-Chat", false) { chatScreen() }, lp(m = 4))
            return c
        }
        when (k) {
            "vc" -> {
                val run = st.optJSONArray("running") ?: JSONArray()
                c.addView(tv(if (run.length() > 0) "WIRD UMGEWANDELT" else "NICHTS ZU TUN", 12f, BLUE, true))
                for (i in 0 until run.length()) { val j = run.getJSONObject(i)
                    c.addView(tv("${j.optString("name")}  ${j.optDouble("pct").toInt()} %", 14f)); c.addView(bar(j.optDouble("pct")), lp(h = dp(8), m = 3))
                    if (!j.isNull("eta")) c.addView(tv("noch ca. " + eta(j.optDouble("eta")), 12f, MUT)) }
                if (detail) {
                    val paused = st.optBoolean("paused")
                    val row = LinearLayout(this); c.addView(row, lp(m = 4))
                    row.addView(btn(if (paused) "Weiter" else "Pausieren") { cmd(id, if (paused) "resume" else "pause") }, lp(0, -2, 3).also { it.weight = 1f })
                    row.addView(btn("Abbrechen", bad = true) { ask("Alles abbrechen?") { cmd(id, "cancel") } }, lp(0, -2, 3).also { it.weight = 1f })
                    val w = st.optJSONArray("waiting") ?: JSONArray()
                    c.addView(tv("WARTESCHLANGE · ${w.length()}", 12f, BLUE, true).apply { setPadding(0, dp(8), 0, 0) })
                    for (i in 0 until minOf(w.length(), 12)) c.addView(tv(w.getJSONObject(i).optString("name"), 13f))
                    c.addView(tv("Fertig: ${st.optInt("done")} · Fehler: ${st.optInt("errors")}", 12f, MUT))
                    c.addView(btn("Fertige aufräumen", false) { cmd(id, "clear") }, lp(m = 4))
                }
            }
            "es" -> {
                val run = st.optString("state") == "läuft"
                c.addView(tv(if (run) "WIRD ERSTELLT" else "NICHTS ZU TUN", 12f, BLUE, true))
                if (run) { c.addView(tv("${st.optString("title")}  ${st.optDouble("pct").toInt()} %", 14f)); c.addView(bar(st.optDouble("pct")), lp(h = dp(8), m = 3))
                    c.addView(tv(st.optString("phase") + (if (st.isNull("eta")) "" else " · noch ca. " + eta(st.optDouble("eta"))), 12f, MUT)) }
                if (detail) {
                    c.addView(btn("Abbrechen", bad = true) { ask("Abbrechen?") { cmd(id, "cancel") } }, lp(m = 4))
                    val dn = st.optJSONArray("done") ?: JSONArray()
                    c.addView(tv("ZULETZT FERTIG", 12f, BLUE, true))
                    for (i in 0 until minOf(dn.length(), 10)) c.addView(tv("✅ " + dn.getJSONObject(i).optString("out"), 13f))
                    c.addView(btn("Liste aufräumen", false) { cmd(id, "clear") }, lp(m = 4))
                }
            }
            else -> {
                val tot = st.optDouble("mem_total"); val m = if (tot > 0) st.optDouble("mem_used") / tot * 100 else 0.0
                c.addView(tv("Prozessor ${st.optDouble("cpu").toInt()} %", 13f)); c.addView(bar(st.optDouble("cpu")), lp(h = dp(8), m = 3))
                c.addView(tv("Speicher ${gb(st.optDouble("mem_used"))} von ${gb(tot)}", 13f)); c.addView(bar(m), lp(h = dp(8), m = 3))
                c.addView(tv("Modell: ${st.optString("model", "–")}", 12f, MUT))
                val row = LinearLayout(this); c.addView(row, lp(m = 4))
                row.addView(btn("💬 KI-Chat") { chatScreen() }, lp(0, -2, 3).also { it.weight = 1f })
                if (detail) row.addView(btn("Schlafen", false) { ask("Mini-PC schlafen legen?") { cmd(id, "sleep") } }, lp(0, -2, 3).also { it.weight = 1f })
            }
        }
        return c
    }

    private fun ask(q: String, yes: () -> Unit) = android.app.AlertDialog.Builder(this).setMessage(q).setPositiveButton("Ja") { _, _ -> yes() }.setNegativeButton("Nein", null).show()
    private fun post(path: String, body: JSONObject) = Thread {
        try { Net.hub(hub, path, body, token); ui.post { poll() } } catch (x: Net.Err) { ui.post { toast(x.message ?: "Fehler") } }
    }.start()
    private fun cmd(id: String, c: String) = post("/api/cmd", JSONObject().put("id", id).put("cmd", c))

    // ---------- Mehr / Einstellungen ----------
    private fun settings(c: LinearLayout) {
        c.addView(card().apply {
            addView(tv("Verbindung", 16f, INK, true)); addView(tv("Hub: $hub\nBenutzer: $user\nHandy-ID: ${dev.take(8)}", 13f, MUT))
        }, lp(m = 4))
        c.addView(card().apply {
            addView(tv("Sicherheit", 16f, INK, true))
            if (bioAvailable()) addView(Switch(this@MainActivity).apply {
                text = "Fingerabdruck / Gesicht beim Start"; isChecked = prefs.getBoolean("bio", false)
                setOnCheckedChangeListener { _, on -> prefs.edit().putBoolean("bio", on).apply() }
            })
            val has = (prefs.getString("pin", "") ?: "").isNotEmpty()
            addView(btn(if (has) "PIN entfernen" else "PIN festlegen", false) {
                if (has) { prefs.edit().remove("pin").apply(); draw() } else {
                    val e = input("Neue PIN (mind. 4 Ziffern)", num = true)
                    android.app.AlertDialog.Builder(this@MainActivity).setView(e).setPositiveButton("Speichern") { _, _ ->
                        if (e.text.length >= 4) { prefs.edit().putString("pin", sha(e.text.toString())).apply(); draw() } else toast("Zu kurz")
                    }.setNegativeButton("Abbrechen", null).show()
                }
            }, lp(m = 4))
        }, lp(m = 4))
        c.addView(btn("Abmelden", bad = true) {
            Thread { try { Net.hub(hub, "/api/logout", JSONObject(), token) } catch (e: Exception) { } }.start()
            token = ""; prefs.edit().remove("token").remove("ki").apply(); loginScreen("")
        }, lp(m = 4))
        c.addView(tv("Butchies Remote ${packageManager.getPackageInfo(packageName, 0).versionName}", 12f, MUT).apply { gravity = Gravity.CENTER }, lp(m = 8))
    }

    // ---------- KI-Chat (eigene Oberfläche, über den Hub-Durchgang Port 8098) ----------
    private val history = JSONArray()
    private var kiCookie = ""

    private fun kiBase(): String { val u = URL(hub); return "http://${u.host}:8098" }
    private fun kiHeaders() = mapOf("Cookie" to ("hubk=$token" + if (kiCookie.isNotEmpty()) "; bki=$kiCookie" else ""))

    private fun chatScreen() {
        screen = "chat"; ui.removeCallbacksAndMessages(null)
        kiCookie = prefs.getString("ki", "") ?: ""
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setBackgroundColor(BG) }
        root.addView(tv("  🧠 KI Studio", 18f, Color.WHITE, true).apply { background = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, intArrayOf(BLUE, SKY)); setPadding(dp(14), dp(40), dp(14), dp(14)) })
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(10), dp(10), dp(10), dp(10)) }
        val sv = ScrollView(this).apply { addView(list) }; root.addView(sv, LinearLayout.LayoutParams(-1, 0, 1f))
        fun bubble(t: String, mine: Boolean): TextView {
            val b = tv(t, 15f, if (mine) Color.WHITE else INK).apply {
                background = rect(if (mine) BLUE else Color.WHITE, 16, if (mine) BLUE else LINE); setPadding(dp(12), dp(8), dp(12), dp(8)); setTextIsSelectable(true)
            }
            list.addView(b, LinearLayout.LayoutParams(-2, -2).apply { gravity = if (mine) Gravity.END else Gravity.START; setMargins(dp(if (mine) 40 else 0), dp(4), dp(if (mine) 0 else 40), dp(4)) })
            sv.post { sv.fullScroll(View.FOCUS_DOWN) }; return b
        }
        for (i in 0 until history.length()) { val m = history.getJSONObject(i); bubble(m.getString("content"), m.getString("role") == "user") }
        val row = LinearLayout(this).apply { setPadding(dp(8), dp(6), dp(8), dp(8)); setBackgroundColor(Color.WHITE); gravity = Gravity.CENTER_VERTICAL }
        val et = EditText(this).apply { hint = "Nachricht …"; textSize = 15f; setTextColor(INK); maxLines = 4; background = rect(BG, 18, LINE); setPadding(dp(14), dp(10), dp(14), dp(10)) }
        var busy = false
        val send = btn("Senden") {}
        fun go(text: String) {
            busy = true; bubble(text, true); history.put(JSONObject().put("role", "user").put("content", text))
            val out = bubble("…", false); val sb = StringBuilder()
            Thread {
                try {
                    val c = java.net.URL(kiBase() + "/api/chat").openConnection() as java.net.HttpURLConnection
                    c.connectTimeout = 8000; c.readTimeout = 600000; c.requestMethod = "POST"; c.doOutput = true
                    c.setRequestProperty("Content-Type", "application/json"); kiHeaders().forEach { (k, v) -> c.setRequestProperty(k, v) }
                    c.outputStream.use { it.write(JSONObject().put("messages", history).toString().toByteArray()) }
                    if (c.responseCode == 401) { ui.post { out.text = "Bitte anmelden (KI-Passwort)."; busy = false; kiLogin { } } ; return@Thread }
                    if (c.responseCode != 200) { val m = c.errorStream?.bufferedReader()?.readText() ?: ""; throw Exception("Fehler ${c.responseCode}: ${m.take(160)}") }
                    c.inputStream.bufferedReader().useLines { ls -> for (l in ls) {
                        if (!l.startsWith("data:")) continue; val p = l.substring(5).trim(); if (p == "[DONE]") break
                        try { val t = JSONObject(p).getJSONArray("choices").getJSONObject(0).optJSONObject("delta")?.optString("content", "") ?: ""
                            if (t.isNotEmpty()) { sb.append(t); ui.post { out.text = sb.toString(); sv.fullScroll(View.FOCUS_DOWN) } } } catch (e: Exception) { }
                    } }
                    history.put(JSONObject().put("role", "assistant").put("content", sb.toString()))
                } catch (e: Exception) { ui.post { out.text = "Die KI ist nicht erreichbar (schläft der Mini-PC?). " + (e.message ?: "") } }
                ui.post { busy = false }
            }.start()
        }
        send.setOnClickListener { val t = et.text.toString().trim(); if (t.isNotEmpty() && !busy) { et.setText(""); go(t) } }
        row.addView(et, LinearLayout.LayoutParams(0, -2, 1f)); row.addView(send)
        root.addView(row); setContentView(root)
        if (kiCookie.isEmpty()) kiLogin { }
    }

    /** Einmalige Anmeldung am KI Studio; es wird nur die Sitzung gemerkt, nie das Passwort. */
    private fun kiLogin(done: () -> Unit) {
        val e = input("KI-Passwort", pw = true)
        android.app.AlertDialog.Builder(this).setTitle("KI Studio anmelden").setView(e).setPositiveButton("Anmelden") { _, _ ->
            Thread {
                try {
                    val r = Net.call(kiBase() + "/api/login", JSONObject().put("password", e.text.toString()), mapOf("Cookie" to "hubk=$token"))
                    val ck = r.cookies.firstOrNull { it.startsWith("bki=") }?.substringAfter("bki=")?.substringBefore(";") ?: ""
                    if (r.status == 200 && ck.isNotEmpty()) { kiCookie = ck; prefs.edit().putString("ki", ck).apply(); ui.post { toast("Angemeldet"); done() } }
                    else ui.post { toast("Passwort falsch oder KI nicht erreichbar") }
                } catch (x: Exception) { ui.post { toast("KI nicht erreichbar") } }
            }.start()
        }.setNegativeButton("Abbrechen", null).show()
    }
}
