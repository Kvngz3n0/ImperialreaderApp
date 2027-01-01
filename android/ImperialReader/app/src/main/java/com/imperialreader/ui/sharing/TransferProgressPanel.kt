package com.imperialreader.ui.sharing

import android.content.Context
import android.os.SystemClock
import android.view.Gravity
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.text.format.Formatter
import com.imperialreader.ui.common.ShootingStarView
import com.imperialreader.util.dp
import java.util.Locale

internal class TransferProgressPanel(
    context: Context,
    initialStatus: String
) {
    val view = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(context.dp(20), context.dp(12), context.dp(20), context.dp(8))
    }

    private val status = TextView(context).apply {
        text = initialStatus
        gravity = Gravity.CENTER
        textSize = 16f
    }
    private val progress = ProgressBar(context, null, android.R.attr.progressBarStyleHorizontal).apply {
        max = PROGRESS_SCALE
        isIndeterminate = true
    }
    private val shootingStar = ShootingStarView(context).apply {
        visibility = android.view.View.GONE
        contentDescription = "Receiving device connected"
    }
    private val transferred = TextView(context).apply { gravity = Gravity.CENTER }
    private val speedAndEta = TextView(context).apply { gravity = Gravity.CENTER }
    private val startedAt = SystemClock.elapsedRealtime()
    var onConnected: (() -> Unit)? = null
        set(value) {
            field = value
            if (connected) value?.invoke()
        }
    var onComplete: (() -> Unit)? = null
        set(value) {
            field = value
            if (complete) value?.invoke()
        }
    private var connected = false
    private var complete = false

    init {
        view.addView(status, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        view.addView(shootingStar, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            context.dp(64)
        ))
        view.addView(progress, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            context.dp(32)
        ).apply {
            topMargin = context.dp(12)
            bottomMargin = context.dp(4)
        })
        view.addView(transferred, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        view.addView(speedAndEta, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = context.dp(4) })
    }

    fun setStatus(message: String) {
        status.text = message
    }

    fun setConnected() {
        if (connected) return
        connected = true
        status.text = "Device connected. Transfer in progress…"
        shootingStar.visibility = android.view.View.VISIBLE
        shootingStar.play()
        onConnected?.invoke()
    }

    fun setProgress(done: Long, total: Long) {
        progress.isIndeterminate = false
        val fraction = if (total > 0) (done.toDouble() / total).coerceIn(0.0, 1.0) else 0.0
        progress.progress = (fraction * PROGRESS_SCALE).toInt()
        transferred.text = String.format(
            Locale.getDefault(),
            "%s of %s  •  %d%%",
            Formatter.formatFileSize(view.context, done),
            Formatter.formatFileSize(view.context, total),
            (fraction * 100).toInt()
        )
        if (done >= total && total > 0L && !complete) {
            complete = true
            status.text = "Transfer complete"
            onComplete?.invoke()
        }
        val elapsedSeconds = ((SystemClock.elapsedRealtime() - startedAt) / 1_000L).coerceAtLeast(1L)
        val bytesPerSecond = done / elapsedSeconds
        val remainingSeconds = if (bytesPerSecond > 0L) ((total - done).coerceAtLeast(0L) / bytesPerSecond) else 0L
        speedAndEta.text = if (complete) {
            "Transfer complete"
        } else if (bytesPerSecond > 0L) {
            "${Formatter.formatFileSize(view.context, bytesPerSecond)}/s  •  ${formatTime(remainingSeconds)} remaining"
        } else {
            "Calculating transfer speed…"
        }
    }

    private fun formatTime(seconds: Long): String {
        val minutes = seconds / 60
        val remainder = seconds % 60
        return if (minutes > 0) "${minutes}m ${remainder}s" else "${remainder}s"
    }

    private companion object {
        const val PROGRESS_SCALE = 1_000
    }
}
