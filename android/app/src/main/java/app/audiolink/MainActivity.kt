package app.audiolink

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.widget.*

class MainActivity : Activity() {
    private val h = Handler(Looper.getMainLooper())
    private lateinit var statusView: TextView

    override fun onCreate(b: Bundle?) {
        super.onCreate(b)
        val p = Prefs.of(this)
        val pad = (20 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(pad, pad * 2, pad, pad) }

        root.addView(TextView(this).apply { text = "AudioLink"; textSize = 28f })
        statusView = TextView(this).apply { textSize = 18f; setPadding(0, pad, 0, pad) }
        root.addView(statusView)

        root.addView(Switch(this).apply {
            text = "Automatisch verbinden (läuft im Hintergrund)"
            isChecked = p.getBoolean("auto", true)
            setOnCheckedChangeListener { _, on ->
                p.edit().putBoolean("auto", on).apply()
                if (on) startSvc() else stopService(Intent(this@MainActivity, StreamService::class.java))
            }
        })
        root.addView(Switch(this).apply {
            text = "Nur bei eingeschaltetem Display"
            isChecked = p.getBoolean("screenOnly", false)
            setOnCheckedChangeListener { _, on -> p.edit().putBoolean("screenOnly", on).apply() }
        })
        root.addView(TextView(this).apply { text = "PC-IP manuell (leer = automatisch finden)"; setPadding(0, pad, 0, 0) })
        root.addView(EditText(this).apply {
            setText(p.getString("ip", ""))
            hint = "z. B. 192.168.1.20"
            addTextChangedListener(object : TextWatcher {
                override fun afterTextChanged(s: Editable?) { p.edit().putString("ip", s.toString().trim()).apply() }
                override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
                override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            })
        })
        root.addView(Button(this).apply {
            text = "Akku-Optimierung für AudioLink ausschalten"
            setOnClickListener { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
        })
        setContentView(ScrollView(this).apply { addView(root) })

        if (Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        if (p.getBoolean("auto", true)) startSvc()
        tick()
    }

    private fun startSvc() {
        try { startForegroundService(Intent(this, StreamService::class.java)) } catch (_: Exception) {}
    }

    private fun tick() {
        statusView.text = StreamService.status
        h.postDelayed(::tick, 1000)
    }

    override fun onDestroy() { h.removeCallbacksAndMessages(null); super.onDestroy() }
}
