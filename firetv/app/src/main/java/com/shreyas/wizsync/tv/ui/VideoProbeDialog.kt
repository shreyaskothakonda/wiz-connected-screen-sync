package com.shreyas.wizsync.tv.ui

import android.app.Activity
import android.app.Dialog
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.VideoView
import com.shreyas.wizsync.tv.R
import com.shreyas.wizsync.tv.sync.ColorMath
import com.shreyas.wizsync.tv.sync.Frame
import com.shreyas.wizsync.tv.sync.VideoProbe
import com.shreyas.wizsync.tv.sync.decide

/**
 * The video-capture self-test: plays a short red clip full screen while sync captures, then reads what came
 * through. Some Fire TV models hand capture the video layer with red and blue swapped ([VideoProbe]).
 * [onResult] gets true / false, or null when the capture was unclear (the test runs again next time).
 */
object VideoProbeDialog {
    fun run(activity: Activity, latestRaw: () -> Frame?, onResult: (Boolean?) -> Unit) {
        val main = Handler(Looper.getMainLooper())
        val video = VideoView(activity)
        val label = TextView(activity).apply {
            setText(R.string.probe_title); setTextColor(0xFFFFFFFF.toInt()); textSize = 18f
            setBackgroundColor(0x99000000.toInt()); setPadding(24, 12, 24, 12)
        }
        val root = FrameLayout(activity).apply {
            setBackgroundColor(0xFF000000.toInt())
            addView(video, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER))
            addView(label, FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).apply { bottomMargin = 48 })
        }
        val dialog = Dialog(activity, android.R.style.Theme_Black_NoTitleBar_Fullscreen).apply { setContentView(root); setCancelable(false) }
        var done = false
        fun finish(result: Boolean?) {
            if (done) return
            done = true
            try { video.stopPlayback() } catch (_: Exception) { }
            try { dialog.dismiss() } catch (_: Exception) { }
            onResult(result)
        }
        video.setOnErrorListener { _, _, _ -> finish(null); true }
        video.setOnPreparedListener { mp ->
            mp.setVolume(0f, 0f)
            mp.isLooping = true
            // sample the centre of the picture once the clip has been on screen for a moment, three times
            val votes = mutableListOf<Boolean?>()
            fun sample(left: Int) {
                main.postDelayed({
                    val f = latestRaw()
                    votes += f?.let { VideoProbe.decide(ColorMath.average(ColorMath.zoneCrop(it, com.shreyas.wizsync.tv.sync.Zone.CENTER))) }
                    if (left > 1) sample(left - 1) else finish(votes.distinct().singleOrNull())
                }, 400)
            }
            main.postDelayed({ sample(3) }, 600)
        }
        video.setVideoURI(Uri.parse("android.resource://${activity.packageName}/${R.raw.probe_red}"))
        dialog.show()
        video.start()
        main.postDelayed({ finish(null) }, 6000) // never leave the screen covered
    }
}
