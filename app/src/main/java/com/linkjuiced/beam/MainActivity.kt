package com.linkjuiced.beam

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.widget.Button
import android.widget.Switch
import android.widget.LinearLayout
import android.widget.TextView

class MainActivity : Activity() {

    private val reqCapture = 42
    private lateinit var addr: TextView
    private lateinit var button: Button
    private lateinit var status: TextView
    private val handler = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() { render(); handler.postDelayed(this, 1000) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val dp = resources.displayMetrics.density
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding((24 * dp).toInt(), (24 * dp).toInt(), (24 * dp).toInt(), (24 * dp).toInt())
            setBackgroundColor(Color.rgb(15, 15, 16))
        }
        fun text(size: Float, color: Int) = TextView(this).apply {
            textSize = size; setTextColor(color); gravity = Gravity.CENTER
            setPadding(0, (8 * dp).toInt(), 0, (8 * dp).toInt())
        }
        root.addView(text(30f, Color.WHITE).apply { text = "Beam"; typeface = Typeface.DEFAULT_BOLD })
        addr = text(16f, Color.rgb(141, 141, 147))
        root.addView(addr)
        button = Button(this).apply {
            textSize = 20f
            setTextColor(Color.rgb(17, 17, 17))
            background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.rgb(255, 213, 74)) }
            setOnClickListener { toggle() }
        }
        root.addView(button, LinearLayout.LayoutParams((170 * dp).toInt(), (170 * dp).toInt()).apply {
            topMargin = (24 * dp).toInt(); bottomMargin = (24 * dp).toInt()
        })
        status = text(15f, Color.rgb(220, 220, 220))
        root.addView(status)
        val prefs = getSharedPreferences(BeamService.PREFS, MODE_PRIVATE)
        root.addView(Switch(this).apply {
            text = "Mute phone while beaming  "
            textSize = 15f
            setTextColor(Color.rgb(220, 220, 220))
            isChecked = prefs.getBoolean(BeamService.PREF_MUTE, true)
            setOnCheckedChangeListener { _, on -> prefs.edit().putBoolean(BeamService.PREF_MUTE, on).apply() }
            setPadding(0, (12 * dp).toInt(), 0, (4 * dp).toInt())
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        root.addView(Switch(this).apply {
            text = "Fill projector screen  "
            textSize = 15f
            setTextColor(Color.rgb(220, 220, 220))
            isChecked = prefs.getBoolean(BeamService.PREF_FILL, true)
            setOnCheckedChangeListener { _, on ->
                prefs.edit().putBoolean(BeamService.PREF_FILL, on).apply()
                BeamService.current?.setFill(on)
            }
            setPadding(0, (12 * dp).toInt(), 0, (4 * dp).toInt())
        }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        root.addView(text(13f, Color.rgb(141, 141, 147)).apply {
            text = "Tip: turn the phone sideways for full-screen video."
        })
        setContentView(root)

        // Microphone permission is how Android gates capturing other apps' sound (the mic itself isn't sent)
        val wanted = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= 33) wanted.add(Manifest.permission.POST_NOTIFICATIONS)
        val missing = wanted.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), 1)
    }

    override fun onResume() { super.onResume(); handler.post(tick) }
    override fun onPause() { super.onPause(); handler.removeCallbacks(tick) }

    private fun toggle() {
        if (BeamService.running) {
            stopService(Intent(this, BeamService::class.java))
        } else {
            val mpm = getSystemService(MediaProjectionManager::class.java)
            @Suppress("DEPRECATION")
            startActivityForResult(mpm.createScreenCaptureIntent(), reqCapture)
        }
        render()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == reqCapture && resultCode == RESULT_OK && data != null) {
            startForegroundService(Intent(this, BeamService::class.java).putExtra(BeamService.EXTRA_DATA, data))
        }
    }

    private fun render() {
        val ip = BeamService.lanIp(this)
        addr.text = if (ip != null) "On the projector, open\nhttp://$ip:${BeamService.PORT}"
                    else "Connect the phone to Wi-Fi"
        button.text = if (BeamService.running) "Stop" else "Start\nbeaming"
        status.text = BeamService.statusText
    }
}
