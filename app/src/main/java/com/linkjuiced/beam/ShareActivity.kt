package com.linkjuiced.beam

import android.app.Activity
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView
import org.json.JSONObject

/**
 * Share target "Send to projector": hands a link to the Beam page on the projector, which
 * then opens it itself, so the phone is free again. Uses the running Beam server if you're
 * beaming, otherwise starts a short-lived one and waits for the projector page to connect.
 */
class ShareActivity : Activity() {

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var text: TextView
    private var tempServer: MiniServer? = null
    @Volatile private var sent = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val dp = resources.displayMetrics.density
        text = TextView(this).apply {
            textSize = 17f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding((24 * dp).toInt(), (28 * dp).toInt(), (24 * dp).toInt(), (28 * dp).toInt())
        }
        setContentView(LinearLayout(this).apply {
            setBackgroundColor(Color.rgb(26, 26, 28))
            addView(text, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT))
        })

        val shared = intent?.getStringExtra(Intent.EXTRA_TEXT) ?: intent?.dataString ?: ""
        val url = Regex("https?://\\S+").find(shared)?.value
        if (url == null) {
            text.text = "No link found to send."
            handler.postDelayed({ finish() }, 2500)
            return
        }
        val msg = JSONObject().put("type", "open").put("url", url)

        // Already beaming: send through the running server, then stop beaming
        val service = BeamService.current
        if (service != null) {
            val n = service.openOnProjector(msg)
            text.text = if (n > 0) "Sent to the projector ✓" else "The projector isn't connected.\nOpen the Beam page on the projector and try again."
            handler.postDelayed({ finish() }, if (n > 0) 1500 else 4000)
            return
        }

        // Not beaming: start a temporary server and wait for the projector page to (re)connect
        val ip = BeamService.lanIp(this) ?: "?"
        text.text = "Sending to the projector…\n\nThe projector must have the Beam page open:\nhttp://$ip:${BeamService.PORT}"
        val server = MiniServer(applicationContext, BeamService.PORT, object : MiniServer.Listener {
            override fun onViewerJoin(id: String) {
                tempServer?.send(id, msg)
                if (!sent) {
                    sent = true
                    handler.post {
                        text.text = "Sent to the projector ✓"
                        handler.postDelayed({ finish() }, 1500)
                    }
                }
            }
            override fun onViewerLeave(id: String) {}
            override fun onSignal(from: String, data: JSONObject) {}
        })
        tempServer = server
        try {
            server.start()
        } catch (e: Exception) {
            tempServer = null
            text.text = "Couldn't start sending (${e.message})."
            handler.postDelayed({ finish() }, 3000)
            return
        }
        handler.postDelayed({
            if (!sent) {
                text.text = "The projector didn't connect.\nOpen http://$ip:${BeamService.PORT} on the projector and share the link again."
                handler.postDelayed({ finish() }, 4000)
            }
        }, 20000)
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        // Give the message a moment to flush before closing the connection
        val s = tempServer
        tempServer = null
        if (s != null) Thread { Thread.sleep(1500); s.stop() }.start()
        super.onDestroy()
    }
}
