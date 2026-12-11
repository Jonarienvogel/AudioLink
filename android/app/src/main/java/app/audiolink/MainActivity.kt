package app.audiolink

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.*

class MainActivity : Activity() {
    private val h = Handler(Looper.getMainLooper())
    private lateinit var statusView: TextView
    private lateinit var dot: View

    private val bg = Color.BLACK
    private val card = Color.parseColor("#121212")
    private val line = Color.parseColor("#262626")
    private val textMain = Color.parseColor("#F2F2F2")
    private val textDim = Color.parseColor("#8A8A8A")
    private val accent = Color.parseColor("#3DDC97")

    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    private fun rounded(fill: Int, radius: Int = 18, stroke: Int = line) = GradientDrawable().apply {
        setColor(fill); cornerRadius = dp(radius).toFloat(); setStroke(dp(1), stroke)
    }

    private fun label(t: String, size: Float, color: Int, bold: Boolean = false) = TextView(this).apply {
        text = t; setTextSize(TypedValue.COMPLEX_UNIT_SP, size); setTextColor(color)
        if (bold) typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }

    private fun row(title: String, sub: String, checked: Boolean, onChange: (Boolean) -> Unit): LinearLayout {
        val sw = Switch(this).apply {
            isChecked = checked
            thumbTintList = ColorStateList.valueOf(Color.WHITE)
            trackTintList = ColorStateList(
                arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                intArrayOf(accent, Color.parseColor("#3A3A3A")))
            setOnCheckedChangeListener { _, on -> onChange(on) }
        }
        val texts = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(label(title, 16f, textMain))
            addView(label(sub, 13f, textDim).apply { setPadding(0, dp(2), 0, 0) })
        }
        return LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(18), dp(14), dp(18), dp(14))
            addView(texts, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            addView(sw)
            setOnClickListener { sw.toggle() }
        }
    }

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val p = Prefs.of(this)
        window.statusBarColor = bg
        window.navigationBarColor = bg

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(bg)
            setPadding(dp(22), dp(48), dp(22), dp(24))
        }

        root.addView(label("AudioLink", 30f, textMain, true))
        root.addView(label("PC-Sound auf dein Handy", 14f, textDim).apply { setPadding(0, dp(2), 0, dp(28)) })

        // Status-Karte
        dot = View(this).apply { background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(textDim) } }
        statusView = label("", 17f, textMain, true)
        val statusCard = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            background = rounded(card)
            setPadding(dp(20), dp(22), dp(20), dp(22))
            addView(dot, LinearLayout.LayoutParams(dp(12), dp(12)).apply { rightMargin = dp(14) })
            addView(statusView)
        }
        root.addView(statusCard, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        // Einstellungen
        val settings = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; background = rounded(card) }
        settings.addView(row("Automatisch verbinden", "Läuft im Hintergrund und findet deinen PC selbst", p.getBoolean("auto", true)) { on ->
            p.edit().putBoolean("auto", on).apply()
            if (on) startSvc() else { stopService(Intent(this, StreamService::class.java)) }
        })
        settings.addView(View(this).apply { setBackgroundColor(line) }, LinearLayout.LayoutParams(MATCH_PARENT, dp(1)))
        settings.addView(row("Nur bei eingeschaltetem Display", "Verbindet nur, wenn du am Handy bist", p.getBoolean("screenOnly", false)) { on ->
            p.edit().putBoolean("screenOnly", on).apply()
        })
        root.addView(settings, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply { topMargin = dp(16) })

        // Latenz-Modus
        root.addView(label("Latenz", 13f, textDim).apply { setPadding(dp(4), dp(24), 0, dp(8)) })
        val modes = listOf("Minimal", "Ausgewogen", "Stabil")
        val hints = listOf(
            "So wenig Verzögerung wie möglich – bei WLAN-Hängern kurze Aussetzer",
            "Wenig Verzögerung, merkt sich wiederkehrende WLAN-Hänger",
            "Lieber etwas mehr Verzögerung, dafür nahezu keine Aussetzer")
        val modeHint = label("", 12f, textDim).apply { setPadding(dp(4), dp(8), dp(4), 0) }
        val seg = LinearLayout(this).apply { background = rounded(card, 14); setPadding(dp(4), dp(4), dp(4), dp(4)) }
        val btns = ArrayList<TextView>()
        fun select(m: Int) {
            p.edit().putInt("latencyMode", m).apply()
            btns.forEachIndexed { i, b ->
                b.background = if (i == m) rounded(Color.parseColor("#1F3A2E"), 10, accent) else null
                b.setTextColor(if (i == m) accent else textDim)
            }
            modeHint.text = hints[m]
        }
        modes.forEachIndexed { i, name ->
            val b = label(name, 14f, textDim, true).apply {
                gravity = Gravity.CENTER; setPadding(0, dp(10), 0, dp(10))
                setOnClickListener { select(i) }
            }
            btns += b
            seg.addView(b, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        }
        root.addView(seg, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
        root.addView(modeHint)
        select(p.getInt("latencyMode", 1))

        // Manuelle IP
        root.addView(label("PC-IP manuell", 13f, textDim).apply { setPadding(dp(4), dp(24), 0, dp(8)) })
        root.addView(EditText(this).apply {
            setText(p.getString("ip", ""))
            hint = "leer = automatisch (z. B. 192.168.1.20)"
            setHintTextColor(Color.parseColor("#5A5A5A")); setTextColor(textMain)
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 16f)
            inputType = InputType.TYPE_CLASS_PHONE
            background = rounded(card, 14)
            setPadding(dp(18), dp(14), dp(18), dp(14))
            addTextChangedListener(object : TextWatcher {
                override fun afterTextChanged(s: Editable?) { p.edit().putString("ip", s.toString().trim()).apply() }
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            })
        }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))

        // Akku
        root.addView(Button(this).apply {
            text = "Akku-Optimierung ausschalten"
            isAllCaps = false; setTextColor(accent); setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
            background = rounded(bg, 14, accent)
            stateListAnimator = null
            setOnClickListener { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
        }, LinearLayout.LayoutParams(MATCH_PARENT, dp(52)).apply { topMargin = dp(28) })

        root.addView(label("Tipp: Mit ausgeschalteter Akku-Optimierung bleibt die Verbindung auch bei gesperrtem Display stabil.", 12f, textDim)
            .apply { setPadding(dp(4), dp(12), dp(4), 0) })

        setContentView(ScrollView(this).apply { setBackgroundColor(bg); isFillViewport = true; addView(root) })

        if (Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        if (p.getBoolean("auto", true)) startSvc()
        tick()
    }

    private fun startSvc() {
        try { startForegroundService(Intent(this, StreamService::class.java)) } catch (_: Exception) {}
    }

    private fun tick() {
        val s = StreamService.status
        statusView.text = s
        val c = when {
            s.startsWith("Verbunden") -> accent
            s.startsWith("Suche") || s.startsWith("Verbinde") -> Color.parseColor("#F5B942")
            else -> textDim
        }
        (dot.background as GradientDrawable).setColor(c)
        h.postDelayed(::tick, 1000)
    }

    override fun onDestroy() { h.removeCallbacksAndMessages(null); super.onDestroy() }
}
