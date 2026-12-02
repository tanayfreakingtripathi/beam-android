package com.linkjuiced.beam

import android.util.Log
import org.webrtc.SdpObserver
import org.webrtc.SessionDescription

/** SDP tweaks, same idea as the laptop version. */
object Sdp {
    private val fmtpRe = Regex("^a=fmtp:(\\d+) (.*)$")

    /** Put H.264 first in the video section so the projector decodes it in hardware. */
    fun preferH264(sdp: String): String {
        val lines = sdp.split("\r\n").toMutableList()
        val m = lines.indexOfFirst { it.startsWith("m=video") }
        if (m < 0) return sdp
        var end = lines.size
        for (i in m + 1 until lines.size) if (lines[i].startsWith("m=")) { end = i; break }
        val section = lines.subList(m + 1, end)

        val fmtp = HashMap<String, String>()
        for (l in section) fmtpRe.find(l)?.let { fmtp[it.groupValues[1]] = it.groupValues[2] }
        val h264Re = Regex("^a=rtpmap:(\\d+) H264/90000", RegexOption.IGNORE_CASE)
        val h264 = section.mapNotNull { h264Re.find(it)?.groupValues?.get(1) }
            .sortedByDescending { pt ->
                val f = (fmtp[pt] ?: "").lowercase()
                (if ("packetization-mode=1" in f) 2 else 0) + (if ("42e01f" in f) 1 else 0)
            }
        if (h264.isEmpty()) {
            Log.w("Beam", "This phone offers no H.264 encoder to WebRTC; using the default codec")
            return sdp
        }
        val aptRe = Regex("apt=(\\d+)")
        val rtx = fmtp.filter { (_, v) -> aptRe.find(v)?.groupValues?.get(1) in h264 }.keys

        val parts = lines[m].split(" ")
        val header = parts.take(3)
        val pts = parts.drop(3)
        val first = pts.filter { it in h264 }.sortedBy { h264.indexOf(it) } + pts.filter { it in rtx }
        lines[m] = (header + first + pts.filter { it !in first }).joinToString(" ")
        return lines.joinToString("\r\n")
    }

    /** WebRTC audio defaults to voice-call quality (mono, ~32 kbps). Ask for stereo music quality. */
    fun tuneOpus(sdp: String): String {
        val m = Regex("a=rtpmap:(\\d+) opus/48000/2", RegexOption.IGNORE_CASE).find(sdp) ?: return sdp
        val pt = m.groupValues[1]
        val extra = listOf("stereo=1", "sprop-stereo=1", "maxaveragebitrate=256000", "maxplaybackrate=48000", "useinbandfec=1", "usedtx=0")
        val keys = extra.map { it.substringBefore('=') }.toSet()
        val lines = sdp.split("\r\n").toMutableList()
        val i = lines.indexOfFirst { it.startsWith("a=fmtp:$pt ") }
        if (i >= 0) {
            val kept = lines[i].substringAfter(' ').split(";").filter { it.isNotBlank() && it.trim().substringBefore('=') !in keys }
            lines[i] = "a=fmtp:$pt " + (kept + extra).joinToString(";")
        } else {
            val r = lines.indexOfFirst { it.startsWith("a=rtpmap:$pt ") }
            lines.add(r + 1, "a=fmtp:$pt " + extra.joinToString(";"))
        }
        return lines.joinToString("\r\n")
    }

    /** Start (and stay) at a bitrate that looks good on a big screen instead of creeping up. */
    fun boostVideo(sdp: String, startKbps: Int = 8000, minKbps: Int = 3000, maxKbps: Int = 10000): String {
        val hint = "x-google-start-bitrate=$startKbps;x-google-min-bitrate=$minKbps;x-google-max-bitrate=$maxKbps"
        val lines = sdp.split("\r\n").toMutableList()
        val videoRe = Regex("^a=rtpmap:(\\d+) (H264|VP8|VP9|AV1)/90000", RegexOption.IGNORE_CASE)
        val pts = lines.mapNotNull { videoRe.find(it)?.groupValues?.get(1) }.toSet()
        val done = HashSet<String>()
        for (i in lines.indices) {
            val f = fmtpRe.find(lines[i]) ?: continue
            val pt = f.groupValues[1]
            if (pt !in pts) continue
            val kept = f.groupValues[2].split(";").filter { it.isNotBlank() && !it.trim().startsWith("x-google-") }
            lines[i] = "a=fmtp:$pt " + (kept + hint).joinToString(";")
            done.add(pt)
        }
        var i = 0
        while (i < lines.size) {
            val r = videoRe.find(lines[i])
            if (r != null && r.groupValues[1] !in done) {
                lines.add(i + 1, "a=fmtp:${r.groupValues[1]} $hint")
                done.add(r.groupValues[1])
                i++
            }
            i++
        }
        return lines.joinToString("\r\n")
    }
}

open class SdpAdapter : SdpObserver {
    override fun onCreateSuccess(desc: SessionDescription?) {}
    override fun onSetSuccess() {}
    override fun onCreateFailure(error: String?) { Log.w("Beam", "SDP create failed: $error") }
    override fun onSetFailure(error: String?) { Log.w("Beam", "SDP set failed: $error") }
}
