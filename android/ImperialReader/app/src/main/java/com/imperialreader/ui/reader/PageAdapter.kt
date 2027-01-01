package com.imperialreader.ui.reader

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.drawable.GradientDrawable
import android.media.MediaFormat
import android.media.MediaPlayer
import android.net.Uri
import android.util.Log
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.SurfaceHolder
import android.view.View
import android.view.ViewGroup
import android.view.Gravity
import android.view.ViewConfiguration
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.MediaController
import android.widget.ProgressBar
import android.widget.SeekBar
import android.widget.TextView
import android.widget.VideoView
import androidx.recyclerview.widget.RecyclerView
import androidx.core.content.ContextCompat
import androidx.core.graphics.drawable.DrawableCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.appcompat.widget.AppCompatImageView
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.PlayerView
import coil.load
import coil.size.Size
import coil.transform.Transformation
import com.imperialreader.R
import com.imperialreader.data.source.MangaFirePageTransform
import com.imperialreader.util.dp
import com.imperialreader.util.app
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

internal fun missingVideoTrack(trackTypes: List<Int>): Boolean =
    MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_AUDIO in trackTypes &&
        MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_VIDEO !in trackTypes &&
        MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_UNKNOWN !in trackTypes

internal fun hasPlayableVideoTrack(tracks: List<Pair<Int, Boolean>>): Boolean =
    tracks.any { (type, supported) -> type == C.TRACK_TYPE_VIDEO && supported }

class ZoomablePageImageView(context: Context, private val webtoonMode: Boolean) : AppCompatImageView(context) {
    private val pageMatrix = Matrix()
    private val imageBounds = RectF()
    private val doubleTapDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDoubleTap(event: MotionEvent): Boolean {
            if (drawable == null) return false
            if (userScale > MIN_SCALE) {
                fitPage()
            } else {
                applyScale(2f, event.x, event.y)
            }
            return true
        }
    })

    private var userScale = MIN_SCALE
    private var lastX = 0f
    private var lastY = 0f
    var onZoomChanged: ((Boolean) -> Unit)? = null

    init {
        scaleType = if (webtoonMode) ImageView.ScaleType.FIT_CENTER else ImageView.ScaleType.MATRIX
    }

    fun fitPage() {
        val page = drawable ?: return
        val pageWidth = page.intrinsicWidth.toFloat()
        val pageHeight = page.intrinsicHeight.toFloat()
        if (width <= 0 || height <= 0 || pageWidth <= 0 || pageHeight <= 0) return
        userScale = MIN_SCALE
        if (webtoonMode) {
            scaleX = MIN_SCALE
            scaleY = MIN_SCALE
            translationX = 0f
            translationY = 0f
            onZoomChanged?.invoke(false)
            return
        }
        val fit = min(width / pageWidth, height / pageHeight)
        val x = (width - pageWidth * fit) / 2f
        val y = (height - pageHeight * fit) / 2f
        pageMatrix.setScale(fit, fit)
        pageMatrix.postTranslate(x, y)
        setImageMatrix(pageMatrix)
        onZoomChanged?.invoke(false)
    }

    fun resetZoom() {
        if (userScale > MIN_SCALE) fitPage()
    }

    override fun onSizeChanged(width: Int, height: Int, oldWidth: Int, oldHeight: Int) {
        super.onSizeChanged(width, height, oldWidth, oldHeight)
        fitPage()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        val gestureHandled = doubleTapDetector.onTouchEvent(event)
        val zoomed = userScale > MIN_SCALE
        if (event.actionMasked == MotionEvent.ACTION_DOWN) {
            lastX = event.x
            lastY = event.y
        } else if (event.actionMasked == MotionEvent.ACTION_MOVE && zoomed && event.pointerCount == 1) {
            if (webtoonMode) {
                translationX += event.x - lastX
                translationY += event.y - lastY
                clampViewTransform()
            } else {
                pageMatrix.postTranslate(event.x - lastX, event.y - lastY)
                clampImage()
                setImageMatrix(pageMatrix)
            }
            lastX = event.x
            lastY = event.y
        }

        if (zoomed) {
            parent?.requestDisallowInterceptTouchEvent(true)
        } else if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
            parent?.requestDisallowInterceptTouchEvent(false)
        }

        val handled = super.onTouchEvent(event)
        return handled || gestureHandled || zoomed
    }

    private fun applyScale(nextScale: Float, focusX: Float, focusY: Float) {
        val boundedScale = nextScale.coerceIn(MIN_SCALE, MAX_SCALE)
        val factor = boundedScale / userScale
        if (factor == 1f) return
        if (webtoonMode) {
            translationX += (userScale - boundedScale) * (focusX - width / 2f)
            translationY += (userScale - boundedScale) * (focusY - height / 2f)
            scaleX = boundedScale
            scaleY = boundedScale
        } else {
            pageMatrix.postScale(factor, factor, focusX, focusY)
        }
        userScale = boundedScale
        if (webtoonMode) clampViewTransform() else {
            clampImage()
            setImageMatrix(pageMatrix)
        }
        onZoomChanged?.invoke(userScale > MIN_SCALE)
    }

    private fun clampImage() {
        val page = drawable ?: return
        imageBounds.set(0f, 0f, page.intrinsicWidth.toFloat(), page.intrinsicHeight.toFloat())
        pageMatrix.mapRect(imageBounds)
        val dx = when {
            imageBounds.width() <= width -> width / 2f - imageBounds.centerX()
            imageBounds.left > 0f -> -imageBounds.left
            imageBounds.right < width -> width - imageBounds.right
            else -> 0f
        }
        val dy = when {
            imageBounds.height() <= height -> height / 2f - imageBounds.centerY()
            imageBounds.top > 0f -> -imageBounds.top
            imageBounds.bottom < height -> height - imageBounds.bottom
            else -> 0f
        }
        pageMatrix.postTranslate(dx, dy)
    }

    private fun clampViewTransform() {
        val page = drawable ?: return
        val pageWidth = page.intrinsicWidth.toFloat()
        val pageHeight = page.intrinsicHeight.toFloat()
        if (pageWidth <= 0f || pageHeight <= 0f || width <= 0 || height <= 0) return
        val fit = min(width / pageWidth, height / pageHeight)
        val left = (width - pageWidth * fit) / 2f
        val top = (height - pageHeight * fit) / 2f
        val pivotX = width / 2f
        val pivotY = height / 2f
        imageBounds.set(
            pivotX + (left - pivotX) * userScale + translationX,
            pivotY + (top - pivotY) * userScale + translationY,
            pivotX + (left + pageWidth * fit - pivotX) * userScale + translationX,
            pivotY + (top + pageHeight * fit - pivotY) * userScale + translationY
        )
        translationX += when {
            imageBounds.width() <= width -> pivotX - imageBounds.centerX()
            imageBounds.left > 0f -> -imageBounds.left
            imageBounds.right < width -> width - imageBounds.right
            else -> 0f
        }
        translationY += when {
            imageBounds.height() <= height -> pivotY - imageBounds.centerY()
            imageBounds.top > 0f -> -imageBounds.top
            imageBounds.bottom < height -> height - imageBounds.bottom
            else -> 0f
        }
    }

    private companion object {
        const val MIN_SCALE = 1f
        const val MAX_SCALE = 4f
    }
}

/**
 * One adapter for both reader styles.
 * - paged modes (LTR/RTL): each page fills the ViewPager2
 * - webtoon mode: full-width images stacked vertically
 */
class PageAdapter(
    private val headers: Map<String, String>,
    private val webtoon: Boolean,
    private val sourceId: String = "",
    private val onSavePage: (ImageView, String) -> Unit,
    private val onZoomChanged: (Int, Boolean) -> Unit
) : RecyclerView.Adapter<PageAdapter.VH>() {

    private val enhancedVideoControls = sourceId in setOf("sfmcompile_club", "rule34_world", "pawchive_pw", "rule34video", "rule34_tube", "miohentai_com")
    private val floatingVideoControls = sourceId in setOf("sfmcompile_club", "rule34_world", "pawchive_pw", "rule34_tube")
    private val boundImages = mutableMapOf<Int, ZoomablePageImageView>()
    private val boundHolders = mutableMapOf<Int, VH>()
    private var activePage = 0

    var pages: List<String> = emptyList()
        set(value) {
            field = value
            notifyDataSetChanged()
        }

    class VH(
        val root: FrameLayout,
        val image: ZoomablePageImageView,
        val video: VideoView,
        val pawchivePlayerView: PlayerView?,
        val mediaController: MediaController,
        val videoControlsButton: TextView,
        val videoControlBar: LinearLayout,
        val rewindButton: TextView,
        val playPauseButton: TextView,
        val forwardButton: TextView,
        val speedButton: TextView,
        val seekBar: SeekBar,
        val timeLabel: TextView,
        val fullScreenButton: TextView,
        val progress: ProgressBar,
        val error: TextView
    ) : RecyclerView.ViewHolder(root) {
        var fullScreen = false
        var controlUpdate: Runnable? = null
        var playbackSpeed = 1f
        var mediaPlayer: android.media.MediaPlayer? = null
        var exoPlayer: ExoPlayer? = null
        var pawchiveVideoTrackUnavailable = false
        var firstFrameTimeout: Runnable? = null
        var resumeAfterPause = false
        var topBarVisibility = View.GONE
        var bottomBarVisibility = View.GONE
        var nextChapterPromptVisibility = View.GONE
        var systemBarsVisible = false
        var floatingHideRunnable: Runnable? = null
        var floatingLayoutListener: View.OnLayoutChangeListener? = null
        var floatingLastTapAt = 0L
        var floatingAnimationGeneration = 0
        var floatingDragging = false
        var floatingTouchDownX = 0f
        var floatingTouchDownY = 0f
        var floatingTouchStartX = 0f
        var floatingTouchStartY = 0f
    }

    override fun getItemCount() = pages.size

    fun isFloatingControlAt(rawX: Float, rawY: Float): Boolean {
        if (!floatingVideoControls) return false
        return boundHolders.values.any { holder ->
            listOf(holder.videoControlsButton, holder.videoControlBar).any viewLoop@{ view ->
                if (view.visibility != View.VISIBLE) return@viewLoop false
                val bounds = Rect()
                view.getGlobalVisibleRect(bounds) && bounds.contains(rawX.toInt(), rawY.toInt())
            }
        }
    }

    fun refreshFloatingControlPosition() {
        if (!floatingVideoControls) return
        boundHolders[activePage]?.let { holder ->
            if (holder.videoControlsButton.visibility == View.VISIBLE && !holder.floatingDragging) {
                restoreFloatingControlPosition(holder)
            }
        }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val ctx = parent.context
        val match = ViewGroup.LayoutParams.MATCH_PARENT
        val wrap = ViewGroup.LayoutParams.WRAP_CONTENT

        val root = FrameLayout(ctx).apply {
            layoutParams = RecyclerView.LayoutParams(match, if (webtoon) wrap else match)
            if (webtoon) minimumHeight = ctx.dp(320)
        }
        val image = ZoomablePageImageView(ctx, webtoon).apply {
            layoutParams = FrameLayout.LayoutParams(match, if (webtoon) wrap else match)
            if (webtoon) adjustViewBounds = true
        }
        val video = VideoView(ctx).apply {
            layoutParams = FrameLayout.LayoutParams(match, match, Gravity.CENTER)
            visibility = View.GONE
        }
        val pawchivePlayerView = if (sourceId == "pawchive_pw") {
            PlayerView(ctx).apply {
                layoutParams = FrameLayout.LayoutParams(match, match, Gravity.CENTER)
                useController = false
                visibility = View.GONE
            }
        } else null
        if (sourceId == "pawchive_pw") {
            video.holder.addCallback(object : SurfaceHolder.Callback {
                override fun surfaceCreated(holder: SurfaceHolder) {
                    Log.d("PawchiveVideo", "Video surface created")
                }

                override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {
                    Log.d("PawchiveVideo", "Video surface changed: ${width}x$height")
                }

                override fun surfaceDestroyed(holder: SurfaceHolder) {
                    Log.d("PawchiveVideo", "Video surface destroyed")
                }
            })
        }
        val mediaController = MediaController(ctx).apply { setAnchorView(root) }
        video.setMediaController(mediaController)
        fun videoButton(label: String, description: String): TextView = TextView(ctx).apply {
            setTextColor(android.graphics.Color.WHITE)
            textSize = 14f
            gravity = Gravity.CENTER
            minWidth = ctx.dp(48)
            setPadding(ctx.dp(8), ctx.dp(10), ctx.dp(8), ctx.dp(10))
            background = GradientDrawable().apply {
                setColor(0xCC202020.toInt())
                cornerRadius = ctx.dp(12).toFloat()
            }
            text = label
            contentDescription = description
            isClickable = true
            isFocusable = true
        }
        val rewindButton = videoButton("-10", "Rewind 10 seconds")
        val playPauseButton = videoButton("Play", "Play video")
        val forwardButton = videoButton("+10", "Forward 10 seconds")
        val speedButton = videoButton("1x", "Playback speed")
        val seekBar = SeekBar(ctx).apply {
            max = 1000
            layoutParams = LinearLayout.LayoutParams(0, wrap, 1f).apply {
                marginStart = ctx.dp(8)
                marginEnd = ctx.dp(8)
            }
            contentDescription = "Video position"
        }
        val timeLabel = TextView(ctx).apply {
            setTextColor(android.graphics.Color.WHITE)
            textSize = 11f
            minWidth = ctx.dp(76)
            gravity = Gravity.CENTER
            text = "0:00 / 0:00"
        }
        val videoControlBar = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(ctx.dp(8), ctx.dp(6), ctx.dp(8), ctx.dp(6))
            background = GradientDrawable().apply {
                setColor(0xDD151515.toInt())
                cornerRadius = ctx.dp(14).toFloat()
            }
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            ).apply {
                setMargins(ctx.dp(12), 0, ctx.dp(12), ctx.dp(12))
            }
            visibility = View.GONE
            addView(LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(seekBar)
                addView(timeLabel)
            })
            addView(LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER
                setPadding(0, ctx.dp(6), 0, 0)
                listOf(rewindButton, playPauseButton, forwardButton, speedButton).forEachIndexed { index, button ->
                    addView(button, LinearLayout.LayoutParams(0, wrap, 1f).apply {
                        if (index > 0) marginStart = ctx.dp(8)
                    })
                }
            })
        }
        val videoControlsButton = TextView(ctx).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                android.view.Gravity.TOP or android.view.Gravity.CENTER_HORIZONTAL
            ).apply {
                topMargin = ctx.dp(16)
            }
            setTextColor(android.graphics.Color.WHITE)
            textSize = 12f
            setPadding(ctx.dp(12), ctx.dp(8), ctx.dp(12), ctx.dp(8))
            background = GradientDrawable().apply {
                setColor(0xCC202020.toInt())
                cornerRadius = ctx.dp(20).toFloat()
            }
            text = "VIDEO  |  TAP FOR CONTROLS"
            contentDescription = "Video. Tap to show playback controls"
            isClickable = true
            isFocusable = true
            visibility = View.GONE
        }
        val fullScreenButton = TextView(ctx).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END
            ).apply {
                topMargin = ctx.dp(16)
                marginEnd = ctx.dp(16)
            }
            setTextColor(android.graphics.Color.WHITE)
            textSize = 12f
            setPadding(ctx.dp(12), ctx.dp(8), ctx.dp(12), ctx.dp(8))
            background = GradientDrawable().apply {
                setColor(0xCC202020.toInt())
                cornerRadius = ctx.dp(20).toFloat()
            }
            text = "FULL SCREEN"
            contentDescription = "Enter full screen video"
            isClickable = true
            isFocusable = true
            visibility = View.GONE
        }
        val progress = ProgressBar(ctx).apply {
            isIndeterminate = true
            layoutParams = FrameLayout.LayoutParams(ctx.dp(36), ctx.dp(36), android.view.Gravity.CENTER)
        }
        val error = TextView(ctx).apply {
            layoutParams = FrameLayout.LayoutParams(wrap, wrap, android.view.Gravity.CENTER)
            setTextColor(0xFFA0A0A0.toInt())
            gravity = android.view.Gravity.CENTER
            setPadding(ctx.dp(24), ctx.dp(24), ctx.dp(24), ctx.dp(24))
            visibility = View.GONE
        }
        root.addView(image)
        root.addView(video)
        pawchivePlayerView?.let(root::addView)
        root.addView(videoControlsButton)
        root.addView(videoControlBar)
        root.addView(fullScreenButton)
        root.addView(progress)
        root.addView(error)
        return VH(
            root, image, video, pawchivePlayerView, mediaController, videoControlsButton, videoControlBar, rewindButton,
            playPauseButton, forwardButton, speedButton, seekBar, timeLabel, fullScreenButton, progress, error
        )
    }

    @UnstableApi
    override fun onBindViewHolder(h: VH, position: Int) {
        h.image.resetZoom()
        boundHolders[position] = h
        load(h, position)
    }

    fun setActivePage(position: Int) {
        if (position == activePage) return
        val previous = activePage
        activePage = position
        if (previous in pages.indices && isVideoUrl(pages[previous])) {
            boundHolders[previous]?.let { holder ->
                exitFullScreen(holder)
                setVideoPageLayout(holder, false)
                if (floatingVideoControls) clearFloatingControls(holder)
                holder.video.stopPlayback()
                releasePawchivePlayer(holder)
                holder.video.visibility = View.GONE
                holder.mediaController.hide()
                stopControlUpdates(holder)
                holder.videoControlsButton.visibility = View.GONE
                holder.videoControlBar.visibility = View.GONE
                holder.fullScreenButton.visibility = View.GONE
                holder.videoControlsButton.setOnClickListener(null)
                holder.fullScreenButton.setOnClickListener(null)
                holder.video.setOnClickListener(null)
                holder.progress.visibility = View.GONE
            }
        }
        listOf(previous, position)
            .filter { it in pages.indices && isVideoUrl(pages[it]) }
            .distinct()
            .forEach(::notifyItemChanged)
    }

    fun pauseVideo() {
        boundHolders[activePage]?.takeIf { holder ->
            pages.getOrNull(activePage)?.let { isVideoPage(holder.root.context, it) } == true &&
                (holder.video.visibility == View.VISIBLE || holder.pawchivePlayerView?.visibility == View.VISIBLE)
        }?.let { holder ->
            val player = holder.exoPlayer
            holder.resumeAfterPause = player?.isPlaying ?: holder.video.isPlaying
            player?.pause() ?: holder.video.pause()
        }
    }

    fun resumeVideo() {
        boundHolders[activePage]?.takeIf { holder ->
            pages.getOrNull(activePage)?.let { isVideoPage(holder.root.context, it) } == true &&
                (holder.video.visibility == View.VISIBLE || holder.pawchivePlayerView?.visibility == View.VISIBLE)
        }?.let { holder ->
            if (!enhancedVideoControls || holder.resumeAfterPause) {
                holder.exoPlayer?.play() ?: holder.video.start()
            }
        }
    }

    @UnstableApi
    private fun load(h: VH, position: Int) {
        val url = pages[position]
        boundImages.entries.removeAll { it.value === h.image }
        boundImages[position] = h.image
        h.image.onZoomChanged = { zoomed -> onZoomChanged(position, zoomed) }
        h.error.visibility = View.GONE
        if (isVideoPage(h.root.context, url) && position != activePage) {
            exitFullScreen(h)
            setVideoPageLayout(h, false)
            if (floatingVideoControls) clearFloatingControls(h)
            h.video.stopPlayback()
            releasePawchivePlayer(h)
            h.video.setOnPreparedListener(null)
            h.video.setOnErrorListener(null)
            h.mediaController.hide()
            stopControlUpdates(h)
            h.video.visibility = View.GONE
            h.videoControlsButton.visibility = View.GONE
            h.videoControlBar.visibility = View.GONE
            h.fullScreenButton.visibility = View.GONE
            h.videoControlsButton.setOnClickListener(null)
            h.fullScreenButton.setOnClickListener(null)
            h.video.setOnClickListener(null)
            h.image.load(null)
            h.image.visibility = View.GONE
            h.image.setOnLongClickListener(null)
            h.progress.visibility = View.GONE
            return
        }
        h.progress.visibility = View.VISIBLE
        if (isVideoPage(h.root.context, url)) {
            if (sourceId == "pawchive_pw") {
                loadPawchiveVideo(h, position, url)
                return
            }
            h.video.stopPlayback()
            setVideoPageLayout(h, true)
            h.image.load(null)
            h.image.visibility = View.GONE
            h.image.setImageDrawable(null)
            h.image.setOnLongClickListener(null)
            h.video.visibility = View.VISIBLE
            h.video.setMediaController(if (enhancedVideoControls) null else h.mediaController)
            h.videoControlsButton.visibility = if (enhancedVideoControls) View.GONE else View.VISIBLE
            h.videoControlBar.visibility =
                if (enhancedVideoControls && !floatingVideoControls) View.VISIBLE else View.GONE
            h.fullScreenButton.visibility = View.VISIBLE
            setFullscreenButtonState(h, false)
            h.fullScreenButton.setOnClickListener { toggleFullScreen(h) }
            h.videoControlsButton.text = "VIDEO  |  TAP FOR CONTROLS"
            h.videoControlsButton.contentDescription = "Video. Tap to show playback controls"
            h.videoControlsButton.setOnClickListener {
                if (h.mediaController.isShowing) {
                    h.mediaController.hide()
                    h.videoControlsButton.text = "VIDEO  |  TAP FOR CONTROLS"
                    h.videoControlsButton.contentDescription = "Video. Tap to show playback controls"
                } else {
                    h.mediaController.show(0)
                    h.videoControlsButton.text = "VIDEO  |  HIDE CONTROLS"
                    h.videoControlsButton.contentDescription = "Video. Tap to hide playback controls"
                }
            }
            if (floatingVideoControls) setupFloatingControls(h)
            h.video.setOnClickListener {
                if (enhancedVideoControls) {
                    if (floatingVideoControls) {
                        setFloatingControlsExpanded(h, h.videoControlBar.visibility != View.VISIBLE)
                    } else {
                        h.videoControlBar.visibility =
                            if (h.videoControlBar.visibility == View.VISIBLE) View.GONE else View.VISIBLE
                    }
                    return@setOnClickListener
                }
                if (!h.mediaController.isShowing) {
                    h.mediaController.show(0)
                    h.videoControlsButton.text = "VIDEO  |  HIDE CONTROLS"
                    h.videoControlsButton.contentDescription = "Video. Tap to hide playback controls"
                }
            }
            h.video.setOnPreparedListener { player ->
                if (h.bindingAdapterPosition != position) return@setOnPreparedListener
                if (position != activePage) {
                    h.video.stopPlayback()
                    h.video.visibility = View.GONE
                    h.progress.visibility = View.GONE
                    return@setOnPreparedListener
                }
                h.progress.visibility = View.GONE
                h.root.minimumHeight = 0
                player.isLooping = !isStreamUrl(url)
                if (enhancedVideoControls) {
                    h.playbackSpeed = 1f
                    setSpeedButtonState(h)
                    setPlayPauseButtonState(h, isPlaying = true)
                    updateControlPosition(h)
                    startControlUpdates(h, position)
                    h.mediaPlayer = player
                }
                if (sourceId == "pawchive_pw") {
                    val tracks = try {
                        player.trackInfo.toList()
                    } catch (e: IllegalStateException) {
                        Log.w("PawchiveVideo", "Could not inspect media tracks", e)
                        emptyList()
                    }
                    tracks.forEachIndexed { index, track ->
                        val format = track.format
                        val mime = if (format?.containsKey(MediaFormat.KEY_MIME) == true) {
                            format.getString(MediaFormat.KEY_MIME)
                        } else null
                        Log.d("PawchiveVideo", "Track $index type=${track.trackType} mime=${mime ?: "unknown"}")
                    }
                    if (tracks.isNotEmpty()) {
                        try {
                            Log.d(
                                "PawchiveVideo",
                                "Selected tracks: video=${player.getSelectedTrack(MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_VIDEO)} " +
                                    "audio=${player.getSelectedTrack(MediaPlayer.TrackInfo.MEDIA_TRACK_TYPE_AUDIO)}"
                            )
                        } catch (e: IllegalStateException) {
                            Log.w("PawchiveVideo", "Could not inspect selected tracks", e)
                        }
                    }
                    Log.d("PawchiveVideo", "Prepared video size=${player.videoWidth}x${player.videoHeight}")
                    if (missingVideoTrack(tracks.map { it.trackType })) {
                        Log.w("PawchiveVideo", "No video track reported by the platform player")
                        h.video.pause()
                        setPlayPauseButtonState(h, isPlaying = false)
                        h.error.text = "No video track was detected.\nTap to retry"
                        h.error.visibility = View.VISIBLE
                        h.error.setOnClickListener { load(h, position) }
                    }
                }
            }
            if (enhancedVideoControls) configureVideoControls(h)
            if (sourceId == "pawchive_pw") {
                h.video.setOnInfoListener { _, what, extra ->
                    if (what == MediaPlayer.MEDIA_INFO_VIDEO_RENDERING_START ||
                        what == MediaPlayer.MEDIA_INFO_VIDEO_TRACK_LAGGING
                    ) Log.d("PawchiveVideo", "Video info=$what extra=$extra")
                    false
                }
            }
            h.video.setOnErrorListener { _, what, extra ->
                if (sourceId == "pawchive_pw") Log.w("PawchiveVideo", "Playback error: what=$what extra=$extra")
                if (h.bindingAdapterPosition == position) {
                    h.progress.visibility = View.GONE
                    h.error.text = "Video failed to load\nTap to retry"
                    h.error.visibility = View.VISIBLE
                    h.error.setOnClickListener { load(h, position) }
                }
                true
            }
            if (sourceId == "pawchive_pw") {
                val uri = Uri.parse(url)
                Log.d("PawchiveVideo", "Preparing media: host=${uri.host ?: "local"}")
            }
            h.video.setVideoURI(Uri.parse(url), headers)
            if (enhancedVideoControls) h.video.start()
            return
        }
        releasePawchivePlayer(h)
        exitFullScreen(h)
        setVideoPageLayout(h, false)
        if (floatingVideoControls) clearFloatingControls(h)
        h.video.stopPlayback()
        h.video.setOnPreparedListener(null)
        h.video.setOnErrorListener(null)
        h.mediaController.hide()
        stopControlUpdates(h)
        h.video.visibility = View.GONE
        h.videoControlsButton.visibility = View.GONE
        h.videoControlBar.visibility = View.GONE
        h.fullScreenButton.visibility = View.GONE
        h.videoControlsButton.setOnClickListener(null)
        h.fullScreenButton.setOnClickListener(null)
        h.video.setOnClickListener(null)
        h.image.visibility = View.VISIBLE
        h.image.setOnLongClickListener {
            onSavePage(h.image, url)
            true
        }
        h.image.load(url) {
            headers.forEach { (k, v) -> addHeader(k, v) }
            MangaFirePageTransform.offset(url)?.let { transformations(MangaFireImageTransformation(it)) }
            listener(
                onSuccess = { _, _ ->
                    h.progress.visibility = View.GONE
                    h.root.minimumHeight = 0
                    h.image.fitPage()
                },
                onError = { _, _ ->
                    h.progress.visibility = View.GONE
                    h.error.text = "Page ${position + 1} failed to load\nTap to retry"
                    h.error.visibility = View.VISIBLE
                    h.error.setOnClickListener { load(h, position) }
                }
            )
        }
    }

    private class MangaFireImageTransformation(private val offset: Int) : Transformation {
        override val cacheKey = "mangafire-scramble-$offset"

        override suspend fun transform(input: Bitmap, size: Size): Bitmap =
            MangaFirePageTransform.unscramble(input, offset)
    }

    private fun isVideoPage(context: Context, url: String): Boolean {
        val uri = Uri.parse(url)
        if (isVideoUrl(url)) return true
        return uri.scheme == "content" &&
            context.contentResolver.getType(uri)?.substringBefore(';')
                ?.equals("video/mp4", ignoreCase = true) == true
    }

    private fun setVideoPageLayout(holder: VH, isVideo: Boolean) {
        val params = holder.root.layoutParams as? RecyclerView.LayoutParams ?: return
        val height = if (webtoon && isVideo) ViewGroup.LayoutParams.MATCH_PARENT
        else if (webtoon) ViewGroup.LayoutParams.WRAP_CONTENT
        else ViewGroup.LayoutParams.MATCH_PARENT
        if (params.height != height) {
            params.height = height
            holder.root.layoutParams = params
        }
        holder.video.layoutParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT,
            Gravity.CENTER
        )
    }

    private fun configureVideoControls(holder: VH) {
        holder.rewindButton.setOnClickListener {
            seekVideo(holder, (currentVideoPosition(holder) - 10_000).coerceAtLeast(0))
        }
        holder.forwardButton.setOnClickListener {
            val duration = videoDuration(holder)
            if (duration > 0) seekVideo(holder, (currentVideoPosition(holder) + 10_000).coerceAtMost(duration))
        }
        holder.playPauseButton.setOnClickListener {
            val exo = holder.exoPlayer
            if (exo?.isPlaying ?: holder.video.isPlaying) {
                holder.exoPlayer?.pause() ?: holder.video.pause()
                setPlayPauseButtonState(holder, isPlaying = false)
            } else {
                if (exo?.playbackState == Player.STATE_ENDED) exo.seekTo(0L)
                holder.exoPlayer?.play() ?: holder.video.start()
                setPlayPauseButtonState(holder, isPlaying = true)
            }
        }
        holder.speedButton.setOnClickListener {
            val speeds = listOf(0.5f, 1f, 1.25f, 1.5f, 2f)
            val next = speeds[(speeds.indexOf(holder.playbackSpeed) + 1) % speeds.size]
            val exoPlayer = holder.exoPlayer
            val player = holder.mediaPlayer
            if (exoPlayer == null && player == null) return@setOnClickListener
            try {
                val playing = exoPlayer?.isPlaying ?: holder.video.isPlaying
                if (exoPlayer != null) {
                    exoPlayer.setPlaybackSpeed(next)
                } else {
                    player!!.playbackParams = player.playbackParams.setSpeed(next)
                }
                if (!playing) {
                    exoPlayer?.pause() ?: holder.video.pause()
                }
                holder.playbackSpeed = next
                setSpeedButtonState(holder, "${next}x")
            } catch (e: IllegalArgumentException) {
                android.widget.Toast.makeText(holder.root.context, "Playback speed is not supported", android.widget.Toast.LENGTH_SHORT).show()
            }
        }
        holder.seekBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar, progress: Int, fromUser: Boolean) {
                if (fromUser && videoDuration(holder) > 0) {
                    seekVideo(holder, (videoDuration(holder).toLong() * progress / seekBar.max).toInt())
                    updateControlPosition(holder)
                }
            }

            override fun onStartTrackingTouch(seekBar: SeekBar) {
                if (floatingVideoControls) cancelFloatingAutoHide(holder)
            }

            override fun onStopTrackingTouch(seekBar: SeekBar) {
                if (floatingVideoControls) scheduleFloatingAutoHide(holder)
            }
        })
    }

    private fun startControlUpdates(holder: VH, position: Int) {
        stopControlUpdates(holder)
        val update = object : Runnable {
            override fun run() {
                if (holder.bindingAdapterPosition != position || position != activePage ||
                    (holder.video.visibility != View.VISIBLE && holder.pawchivePlayerView?.visibility != View.VISIBLE)
                ) return
                updateControlPosition(holder)
                holder.root.postDelayed(this, 500L)
            }
        }
        holder.controlUpdate = update
        holder.root.post(update)
    }

    private fun updateControlPosition(holder: VH) {
        val duration = videoDuration(holder)
        val current = currentVideoPosition(holder).coerceAtLeast(0)
        if (duration > 0 && !holder.seekBar.isPressed) {
            holder.seekBar.progress = (current.toLong() * holder.seekBar.max / duration).toInt()
        }
        holder.timeLabel.text = "${formatVideoTime(current)} / ${formatVideoTime(duration.coerceAtLeast(0))}"
    }

    private fun formatVideoTime(milliseconds: Int): String {
        val totalSeconds = milliseconds / 1000
        return "${totalSeconds / 60}:${(totalSeconds % 60).toString().padStart(2, '0')}"
    }

    private fun videoDuration(holder: VH): Int =
        holder.exoPlayer?.duration?.takeIf { it > 0L && it <= Int.MAX_VALUE }?.toInt()
            ?: holder.video.duration.coerceAtLeast(0)

    private fun currentVideoPosition(holder: VH): Int =
        holder.exoPlayer?.currentPosition?.coerceIn(0L, Int.MAX_VALUE.toLong())?.toInt()
            ?: holder.video.currentPosition.coerceAtLeast(0)

    private fun seekVideo(holder: VH, position: Int) {
        holder.exoPlayer?.seekTo(position.toLong()) ?: holder.video.seekTo(position)
    }

    private fun releasePawchivePlayer(holder: VH) {
        holder.firstFrameTimeout?.let(holder.root::removeCallbacks)
        holder.firstFrameTimeout = null
        holder.exoPlayer?.release()
        holder.exoPlayer = null
        holder.pawchiveVideoTrackUnavailable = false
        holder.pawchivePlayerView?.player = null
        holder.pawchivePlayerView?.visibility = View.GONE
    }

    @UnstableApi
    private fun loadPawchiveVideo(holder: VH, position: Int, url: String) {
        releasePawchivePlayer(holder)
        holder.video.stopPlayback()
        holder.video.setOnPreparedListener(null)
        holder.video.setOnErrorListener(null)
        holder.video.visibility = View.GONE
        setVideoPageLayout(holder, true)
        holder.image.load(null)
        holder.image.visibility = View.GONE
        holder.videoControlsButton.visibility = View.GONE
        holder.videoControlBar.visibility = if (floatingVideoControls) View.GONE else View.VISIBLE
        holder.fullScreenButton.visibility = View.VISIBLE
        setFullscreenButtonState(holder, false)
        holder.fullScreenButton.setOnClickListener { toggleFullScreen(holder) }
        holder.pawchivePlayerView?.visibility = View.VISIBLE
        if (floatingVideoControls) setupFloatingControls(holder)
        holder.pawchivePlayerView?.setOnClickListener {
            if (floatingVideoControls) {
                setFloatingControlsExpanded(holder, holder.videoControlBar.visibility != View.VISIBLE)
            } else {
                holder.videoControlBar.visibility =
                    if (holder.videoControlBar.visibility == View.VISIBLE) View.GONE else View.VISIBLE
            }
        }
        holder.playbackSpeed = 1f
        holder.pawchiveVideoTrackUnavailable = false
        setSpeedButtonState(holder)
        setPlayPauseButtonState(holder, isPlaying = true)
        holder.playPauseButton.isEnabled = true
        configureVideoControls(holder)

        val context = holder.root.context
        val dataSource = DefaultDataSource.Factory(
            context,
            OkHttpDataSource.Factory(context.app.network.client).setDefaultRequestProperties(headers)
        )
        val renderersFactory = DefaultRenderersFactory(context)
            .setEnableDecoderFallback(true)
        val player = ExoPlayer.Builder(context)
            .setRenderersFactory(renderersFactory)
            .setMediaSourceFactory(DefaultMediaSourceFactory(dataSource))
            .build()
        player.repeatMode = if (isStreamUrl(url)) Player.REPEAT_MODE_OFF else Player.REPEAT_MODE_ONE
        holder.exoPlayer = player
        holder.pawchivePlayerView?.player = player
        var renderedFirstFrame = false
        player.addListener(object : Player.Listener {
            override fun onRenderedFirstFrame() {
                renderedFirstFrame = true
                holder.firstFrameTimeout?.let(holder.root::removeCallbacks)
                holder.firstFrameTimeout = null
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (holder.bindingAdapterPosition != position || position != activePage) return
                when (playbackState) {
                    Player.STATE_BUFFERING -> holder.progress.visibility = View.VISIBLE
                    Player.STATE_READY -> {
                        holder.progress.visibility = View.GONE
                        holder.root.minimumHeight = 0
                        if (!hasSupportedVideoTrack(player)) {
                            holder.pawchiveVideoTrackUnavailable = true
                            player.pause()
                            setPlayPauseButtonState(holder, isPlaying = false, description = "No supported video track")
                            holder.playPauseButton.isEnabled = false
                            holder.error.text = "This Pawchive file has no supported video track."
                            holder.error.visibility = View.VISIBLE
                        }
                        updateControlPosition(holder)
                        startControlUpdates(holder, position)
                        if (!renderedFirstFrame && holder.firstFrameTimeout == null) {
                            val timeout = Runnable {
                                holder.firstFrameTimeout = null
                                if (holder.exoPlayer === player && !renderedFirstFrame && player.isPlaying &&
                                    holder.bindingAdapterPosition == position && position == activePage
                                ) {
                                    player.pause()
                                    holder.error.text =
                                        "This device could not render the video track. Try another available video version."
                                    holder.error.visibility = View.VISIBLE
                                }
                            }
                            holder.firstFrameTimeout = timeout
                            holder.root.postDelayed(timeout, PAWCHIVE_FIRST_FRAME_TIMEOUT_MS)
                        }
                    }
                    Player.STATE_ENDED -> setPlayPauseButtonState(
                        holder,
                        isPlaying = false,
                        label = "Replay",
                        description = "Replay video"
                    )
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (holder.bindingAdapterPosition != position) return
                if (holder.pawchiveVideoTrackUnavailable) return
                setPlayPauseButtonState(holder, isPlaying)
            }

            override fun onPlayerError(error: PlaybackException) {
                if (holder.bindingAdapterPosition != position) return
                holder.progress.visibility = View.GONE
                holder.error.text = "Video failed to load: ${error.errorCodeName}\nTap to retry"
                holder.error.visibility = View.VISIBLE
                holder.error.setOnClickListener { load(holder, position) }
            }
        })
        player.setMediaItem(MediaItem.fromUri(url))
        player.prepare()
        player.playWhenReady = true
    }

    private fun setupFloatingControls(holder: VH) {
        val context = holder.root.context
        val buttonSize = context.dp(FLOATING_CONTROL_SIZE_DP)
        val controlButtonSize = context.dp(FLOATING_PANEL_BUTTON_DP)
        val row = holder.videoControlBar.getChildAt(1) as? LinearLayout ?: return
        if (holder.fullScreenButton.parent !== row) {
            (holder.fullScreenButton.parent as? ViewGroup)?.removeView(holder.fullScreenButton)
            row.addView(holder.fullScreenButton, LinearLayout.LayoutParams(controlButtonSize, controlButtonSize))
        }

        holder.videoControlsButton.layoutParams = FrameLayout.LayoutParams(
            buttonSize, buttonSize, Gravity.TOP or Gravity.LEFT
        )
        holder.videoControlBar.layoutParams = FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.LEFT
        )
        holder.videoControlBar.background = roundedControlBackground(context, isCircle = false)
        holder.videoControlBar.setPadding(context.dp(8), context.dp(6), context.dp(8), context.dp(6))
        holder.videoControlBar.isClickable = true
        holder.videoControlBar.setOnTouchListener { _, event ->
            observeFloatingPanelTouch(holder, event)
            false
        }

        val infoRow = holder.videoControlBar.getChildAt(0) as? LinearLayout
        infoRow?.gravity = Gravity.CENTER_VERTICAL
        infoRow?.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
        )
        holder.seekBar.layoutParams = LinearLayout.LayoutParams(context.dp(112), context.dp(32))
        holder.seekBar.setPadding(0, 0, 0, 0)
        holder.seekBar.progressTintList = ColorStateList.valueOf(Color.WHITE)
        holder.seekBar.thumbTintList = ColorStateList.valueOf(Color.WHITE)
        holder.seekBar.progressBackgroundTintList = ColorStateList.valueOf(0x88FFFFFF.toInt())
        holder.timeLabel.minWidth = context.dp(72)
        holder.timeLabel.setTextColor(Color.WHITE)
        holder.timeLabel.textSize = 11f
        holder.timeLabel.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, context.dp(32)
        )

        row.gravity = Gravity.CENTER
        row.setPadding(0, context.dp(4), 0, 0)
        listOf(
            holder.rewindButton to R.drawable.ic_skip_previous,
            holder.playPauseButton to R.drawable.ic_video_pause,
            holder.forwardButton to R.drawable.ic_skip_next,
            holder.speedButton to R.drawable.ic_video_speed,
            holder.fullScreenButton to R.drawable.ic_video_fullscreen
        ).forEachIndexed { index, (button, icon) ->
            styleFloatingButton(button, controlButtonSize, icon)
            button.layoutParams = LinearLayout.LayoutParams(controlButtonSize, controlButtonSize).apply {
                if (index > 0) marginStart = context.dp(2)
            }
            button.setOnTouchListener { _, event ->
                observeFloatingPanelTouch(holder, event)
                false
            }
        }

        holder.videoControlsButton.apply {
            text = ""
            minWidth = buttonSize
            minHeight = buttonSize
            setPadding(0, 0, 0, 0)
            gravity = Gravity.CENTER
            background = roundedControlBackground(context, isCircle = true)
            layoutParams = FrameLayout.LayoutParams(buttonSize, buttonSize, Gravity.TOP or Gravity.LEFT)
        }
        setFloatingIcon(holder.videoControlsButton, R.drawable.ic_video_controls, "Show playback controls")
        holder.videoControlsButton.setOnClickListener {
            setFloatingControlsExpanded(holder, holder.videoControlBar.visibility != View.VISIBLE)
        }
        holder.videoControlsButton.setOnTouchListener { view, event ->
            val slop = ViewConfiguration.get(context).scaledTouchSlop
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    holder.floatingAnimationGeneration++
                    view.animate().cancel()
                    cancelFloatingAutoHide(holder)
                    holder.floatingDragging = false
                    holder.floatingTouchDownX = event.rawX
                    holder.floatingTouchDownY = event.rawY
                    holder.floatingTouchStartX = view.x
                    holder.floatingTouchStartY = view.y
                    view.parent?.requestDisallowInterceptTouchEvent(true)
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - holder.floatingTouchDownX
                    val dy = event.rawY - holder.floatingTouchDownY
                    if (!holder.floatingDragging && (abs(dx) > slop || abs(dy) > slop)) {
                        holder.floatingDragging = true
                        holder.floatingLastTapAt = 0L
                    }
                    if (holder.floatingDragging) {
                        val bounds = floatingBounds(holder, buttonSize, buttonSize)
                        val point = clampFloatingControlPoint(
                            FloatingControlPoint(
                                (holder.floatingTouchStartX + dx).toInt(),
                                (holder.floatingTouchStartY + dy).toInt()
                            ),
                            bounds
                        )
                        view.x = point.x.toFloat()
                        view.y = point.y.toFloat()
                        positionFloatingPanel(holder)
                    }
                }
                MotionEvent.ACTION_UP -> {
                    view.parent?.requestDisallowInterceptTouchEvent(false)
                    if (holder.floatingDragging) {
                        finishFloatingDrag(holder)
                    } else {
                        val now = android.os.SystemClock.uptimeMillis()
                        if (now - holder.floatingLastTapAt <= ViewConfiguration.getDoubleTapTimeout()) {
                            holder.floatingLastTapAt = 0L
                            resetFloatingControlPosition(holder)
                        } else {
                            holder.floatingLastTapAt = now
                            view.performClick()
                        }
                        if (holder.videoControlBar.visibility == View.VISIBLE) scheduleFloatingAutoHide(holder)
                    }
                    holder.floatingDragging = false
                }
                MotionEvent.ACTION_CANCEL -> {
                    view.parent?.requestDisallowInterceptTouchEvent(false)
                    if (holder.floatingDragging) finishFloatingDrag(holder)
                    holder.floatingDragging = false
                }
            }
            true
        }
        holder.floatingLayoutListener?.let(holder.root::removeOnLayoutChangeListener)
        val layoutListener = View.OnLayoutChangeListener { _, _, _, _, _, oldLeft, oldTop, oldRight, oldBottom ->
            if ((holder.root.width != oldRight - oldLeft || holder.root.height != oldBottom - oldTop) &&
                holder.videoControlsButton.visibility == View.VISIBLE && !holder.floatingDragging
            ) {
                holder.root.post { restoreFloatingControlPosition(holder) }
            }
        }
        holder.floatingLayoutListener = layoutListener
        holder.root.addOnLayoutChangeListener(layoutListener)
        ViewCompat.setOnApplyWindowInsetsListener(holder.root) { _, insets ->
            holder.root.post {
                if (holder.videoControlsButton.visibility == View.VISIBLE && !holder.floatingDragging) {
                    restoreFloatingControlPosition(holder)
                }
            }
            insets
        }
        ViewCompat.requestApplyInsets(holder.root)
        setFloatingControlsExpanded(holder, false)
        holder.root.post {
            if (holder.videoControlsButton.visibility == View.VISIBLE) restoreFloatingControlPosition(holder)
        }
    }

    private fun setFloatingControlsExpanded(holder: VH, expanded: Boolean) {
        holder.videoControlBar.visibility = if (expanded) View.VISIBLE else View.GONE
        holder.videoControlsButton.visibility = View.VISIBLE
        setFloatingIcon(
            holder.videoControlsButton,
            if (expanded) R.drawable.ic_close else R.drawable.ic_video_controls,
            if (expanded) "Hide playback controls" else "Show playback controls"
        )
        holder.videoControlsButton.bringToFront()
        if (expanded) {
            holder.root.post {
                if (holder.videoControlBar.visibility == View.VISIBLE) {
                    positionFloatingPanel(holder)
                    scheduleFloatingAutoHide(holder)
                }
            }
        } else {
            cancelFloatingAutoHide(holder)
        }
    }

    private fun styleFloatingButton(button: TextView, size: Int, icon: Int) {
        button.text = ""
        button.minWidth = size
        button.minHeight = size
        button.gravity = Gravity.CENTER
        button.setPadding(0, 0, 0, 0)
        button.background = roundedControlBackground(button.context, isCircle = true)
        button.isAllCaps = false
        setFloatingIcon(button, icon, button.contentDescription?.toString().orEmpty())
    }

    private fun setFloatingIcon(button: TextView, icon: Int, description: String) {
        val drawable = ContextCompat.getDrawable(button.context, icon)?.mutate()
        drawable?.let { DrawableCompat.setTint(it, Color.WHITE) }
        button.text = ""
        button.setCompoundDrawablesWithIntrinsicBounds(drawable, null, null, null)
        button.compoundDrawablePadding = 0
        button.contentDescription = description
    }

    private fun setPlayPauseButtonState(
        holder: VH,
        isPlaying: Boolean,
        label: String = if (isPlaying) "Pause" else "Play",
        description: String = if (isPlaying) "Pause video" else "Play video"
    ) {
        if (floatingVideoControls) {
            setFloatingIcon(holder.playPauseButton, if (isPlaying) R.drawable.ic_video_pause else R.drawable.ic_video_play, description)
        } else {
            holder.playPauseButton.text = label
            holder.playPauseButton.contentDescription = description
        }
    }

    private fun setSpeedButtonState(holder: VH, label: String = "1x") {
        if (floatingVideoControls) {
            setFloatingIcon(holder.speedButton, R.drawable.ic_video_speed, "Playback speed: $label")
        } else {
            holder.speedButton.text = label
        }
    }

    private fun setFullscreenButtonState(holder: VH, isFullscreen: Boolean) {
        if (floatingVideoControls) {
            setFloatingIcon(
                holder.fullScreenButton,
                if (isFullscreen) R.drawable.ic_video_fullscreen_exit else R.drawable.ic_video_fullscreen,
                if (isFullscreen) "Exit full screen video" else "Enter full screen video"
            )
        } else {
            holder.fullScreenButton.text = if (isFullscreen) "EXIT FULL SCREEN" else "FULL SCREEN"
            holder.fullScreenButton.contentDescription =
                if (isFullscreen) "Exit full screen video" else "Enter full screen video"
        }
    }

    private fun roundedControlBackground(context: Context, isCircle: Boolean): GradientDrawable =
        GradientDrawable().apply {
            shape = if (isCircle) GradientDrawable.OVAL else GradientDrawable.RECTANGLE
            setColor(if (isCircle) 0xCC101010.toInt() else 0xDD101010.toInt())
            cornerRadius = context.dp(16).toFloat()
            setStroke(context.dp(1), 0x99FFFFFF.toInt())
        }

    private fun floatingBounds(holder: VH, width: Int, height: Int): FloatingControlBounds {
        val root = holder.root
        val insets = ViewCompat.getRootWindowInsets(root)?.let { windowInsets ->
            val bars = windowInsets.getInsetsIgnoringVisibility(WindowInsetsCompat.Type.systemBars())
            val cutout = windowInsets.getInsets(WindowInsetsCompat.Type.displayCutout())
            FloatingControlInsets(
                left = max(bars.left, cutout.left),
                top = max(bars.top, cutout.top),
                right = max(bars.right, cutout.right),
                bottom = max(bars.bottom, cutout.bottom)
            )
        } ?: FloatingControlInsets()
        val activity = root.context.findActivity()
        val topBar = activity?.findViewById<View>(R.id.readerTop)
        val bottomBar = activity?.findViewById<View>(R.id.readerBottom)
        return floatingControlBounds(
            root.width, root.height, width, height, insets,
            topBar?.takeIf { it.visibility == View.VISIBLE }?.height ?: 0,
            bottomBar?.takeIf { it.visibility == View.VISIBLE }?.height ?: 0,
            root.context.dp(FLOATING_CONTROL_MARGIN_DP)
        )
    }

    private fun floatingPreferenceKeys(holder: VH): Pair<String, String> {
        val orientation = if (
            holder.root.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        ) "landscape" else "portrait"
        return "floating_video_controls_${orientation}_x" to "floating_video_controls_${orientation}_y"
    }

    private fun restoreFloatingControlPosition(holder: VH) {
        val root = holder.root
        if (root.width <= 0 || root.height <= 0) return
        val button = holder.videoControlsButton
        val bounds = floatingBounds(holder, button.width.takeIf { it > 0 } ?: root.context.dp(FLOATING_CONTROL_SIZE_DP),
            button.height.takeIf { it > 0 } ?: root.context.dp(FLOATING_CONTROL_SIZE_DP))
        val (xKey, yKey) = floatingPreferenceKeys(holder)
        val prefs = root.context.app.prefs.sp
        val point = if (prefs.contains(xKey) && prefs.contains(yKey)) {
            floatingControlPoint(
                FloatingControlFractions(prefs.getFloat(xKey, 1f), prefs.getFloat(yKey, 0.5f)),
                root.width, root.height, bounds
            )
        } else {
            FloatingControlPoint(bounds.maxX, (bounds.minY + bounds.maxY) / 2)
        }
        holder.floatingAnimationGeneration++
        button.animate().cancel()
        button.x = point.x.toFloat()
        button.y = point.y.toFloat()
        positionFloatingPanel(holder)
    }

    private fun saveFloatingControlPosition(holder: VH) {
        if (holder.root.width <= 0 || holder.root.height <= 0) return
        val button = holder.videoControlsButton
        val fractions = floatingControlFractions(
            FloatingControlPoint(button.x.toInt(), button.y.toInt()),
            holder.root.width, holder.root.height
        )
        val (xKey, yKey) = floatingPreferenceKeys(holder)
        holder.root.context.app.prefs.sp.edit()
            .putFloat(xKey, fractions.x)
            .putFloat(yKey, fractions.y)
            .apply()
    }

    private fun resetFloatingControlPosition(holder: VH) {
        val prefs = holder.root.context.app.prefs.sp
        prefs.edit()
            .remove("floating_video_controls_portrait_x")
            .remove("floating_video_controls_portrait_y")
            .remove("floating_video_controls_landscape_x")
            .remove("floating_video_controls_landscape_y")
            .apply()
        setFloatingControlsExpanded(holder, false)
        restoreFloatingControlPosition(holder)
    }

    private fun finishFloatingDrag(holder: VH) {
        val button = holder.videoControlsButton
        val bounds = floatingBounds(holder, button.width, button.height)
        val snapped = snapFloatingControlToEdge(
            FloatingControlPoint(button.x.toInt(), button.y.toInt()), bounds
        )
        val generation = ++holder.floatingAnimationGeneration
        button.animate().cancel()
        button.animate()
            .x(snapped.x.toFloat())
            .y(snapped.y.toFloat())
            .setDuration(FLOATING_SNAP_DURATION_MS)
            .setUpdateListener { positionFloatingPanel(holder) }
            .withEndAction {
                button.animate().setUpdateListener(null)
                if (generation == holder.floatingAnimationGeneration &&
                    holder.bindingAdapterPosition != RecyclerView.NO_POSITION
                ) {
                    positionFloatingPanel(holder)
                    saveFloatingControlPosition(holder)
                }
            }
            .start()
    }

    private fun positionFloatingPanel(holder: VH) {
        val root = holder.root
        val panel = holder.videoControlBar
        val button = holder.videoControlsButton
        if (panel.visibility != View.VISIBLE || root.width <= 0 || root.height <= 0) return
        val margin = root.context.dp(FLOATING_CONTROL_MARGIN_DP)
        val insets = floatingBounds(holder, 0, 0)
        val maxPanelWidth = (insets.maxX - insets.minX).coerceAtLeast(0)
        val maxPanelHeight = (insets.maxY - insets.minY).coerceAtLeast(0)
        panel.measure(
            View.MeasureSpec.makeMeasureSpec(maxPanelWidth, View.MeasureSpec.AT_MOST),
            View.MeasureSpec.makeMeasureSpec(maxPanelHeight, View.MeasureSpec.AT_MOST)
        )
        val panelWidth = panel.measuredWidth
        val panelHeight = panel.measuredHeight
        val bounds = floatingBounds(holder, panelWidth, panelHeight)
        val opensLeft = button.x + button.width / 2f >= root.width / 2f
        val requestedX = if (opensLeft) button.x.toInt() - panelWidth - margin
        else button.x.toInt() + button.width + margin
        val requestedY = button.y.toInt() + (button.height - panelHeight) / 2
        panel.x = requestedX.coerceIn(bounds.minX, bounds.maxX).toFloat()
        panel.y = requestedY.coerceIn(bounds.minY, bounds.maxY).toFloat()
    }

    private fun cancelFloatingAutoHide(holder: VH) {
        holder.floatingHideRunnable?.let(holder.root::removeCallbacks)
        holder.floatingHideRunnable = null
    }

    private fun scheduleFloatingAutoHide(holder: VH) {
        cancelFloatingAutoHide(holder)
        if (holder.seekBar.isPressed || holder.videoControlBar.visibility != View.VISIBLE) return
        val hide = Runnable {
            holder.floatingHideRunnable = null
            if (!holder.seekBar.isPressed && holder.videoControlBar.visibility == View.VISIBLE) {
                setFloatingControlsExpanded(holder, false)
            }
        }
        holder.floatingHideRunnable = hide
        holder.root.postDelayed(hide, FLOATING_AUTO_HIDE_MS)
    }

    private fun observeFloatingPanelTouch(holder: VH, event: MotionEvent) {
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> cancelFloatingAutoHide(holder)
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL ->
                holder.root.post { scheduleFloatingAutoHide(holder) }
        }
    }

    private fun clearFloatingControls(holder: VH) {
        cancelFloatingAutoHide(holder)
        holder.floatingAnimationGeneration++
        holder.floatingDragging = false
        holder.root.parent?.requestDisallowInterceptTouchEvent(false)
        holder.videoControlsButton.animate().cancel()
        holder.videoControlsButton.setOnTouchListener(null)
        holder.videoControlsButton.setOnClickListener(null)
        holder.videoControlBar.setOnTouchListener(null)
        listOf(holder.rewindButton, holder.playPauseButton, holder.forwardButton, holder.speedButton, holder.fullScreenButton)
            .forEach { it.setOnTouchListener(null) }
        holder.floatingLayoutListener?.let(holder.root::removeOnLayoutChangeListener)
        holder.floatingLayoutListener = null
        ViewCompat.setOnApplyWindowInsetsListener(holder.root, null)
        holder.videoControlsButton.visibility = View.GONE
        holder.videoControlBar.visibility = View.GONE
        holder.fullScreenButton.visibility = View.GONE
    }

    private fun hasSupportedVideoTrack(player: ExoPlayer): Boolean =
        hasPlayableVideoTrack(player.currentTracks.groups.flatMap { group ->
            (0 until group.length).map { index -> group.type to group.isTrackSupported(index) }
        })

    private companion object {
        const val PAWCHIVE_FIRST_FRAME_TIMEOUT_MS = 15_000L
        const val FLOATING_CONTROL_SIZE_DP = 48
        const val FLOATING_PANEL_BUTTON_DP = 40
        const val FLOATING_CONTROL_MARGIN_DP = 8
        const val FLOATING_SNAP_DURATION_MS = 180L
        const val FLOATING_AUTO_HIDE_MS = 5_000L
    }

    private fun stopControlUpdates(holder: VH) {
        holder.controlUpdate?.let(holder.root::removeCallbacks)
        holder.controlUpdate = null
        holder.mediaPlayer = null
    }

    private fun toggleFullScreen(holder: VH) {
        val activity = holder.root.context.findActivity() ?: return
        if (holder.fullScreen) {
            exitFullScreen(holder)
            return
        }
        holder.topBarVisibility = activity.findViewById<View>(R.id.readerTop)?.visibility ?: View.GONE
        holder.bottomBarVisibility = activity.findViewById<View>(R.id.readerBottom)?.visibility ?: View.GONE
        holder.nextChapterPromptVisibility =
            activity.findViewById<View>(R.id.nextChapterPrompt)?.visibility ?: View.GONE
        val controller = WindowInsetsControllerCompat(activity.window, activity.window.decorView)
        holder.systemBarsVisible = ViewCompat.getRootWindowInsets(activity.window.decorView)
            ?.isVisible(WindowInsetsCompat.Type.systemBars()) ?: true
        activity.findViewById<View>(R.id.readerTop)?.visibility = View.GONE
        activity.findViewById<View>(R.id.readerBottom)?.visibility = View.GONE
        activity.findViewById<View>(R.id.nextChapterPrompt)?.visibility = View.GONE
        controller.hide(WindowInsetsCompat.Type.systemBars())
        holder.fullScreen = true
        setFullscreenButtonState(holder, true)
        holder.root.post {
            if (holder.videoControlsButton.visibility == View.VISIBLE) restoreFloatingControlPosition(holder)
        }
    }

    private fun exitFullScreen(holder: VH) {
        if (!holder.fullScreen) return
        val activity = holder.root.context.findActivity()
        if (activity != null) {
            activity.findViewById<View>(R.id.readerTop)?.visibility = holder.topBarVisibility
            activity.findViewById<View>(R.id.readerBottom)?.visibility = holder.bottomBarVisibility
            activity.findViewById<View>(R.id.nextChapterPrompt)?.visibility = holder.nextChapterPromptVisibility
            val controller = WindowInsetsControllerCompat(activity.window, activity.window.decorView)
            if (holder.systemBarsVisible) controller.show(WindowInsetsCompat.Type.systemBars())
            else controller.hide(WindowInsetsCompat.Type.systemBars())
        }
        holder.fullScreen = false
        setFullscreenButtonState(holder, false)
        holder.root.post {
            if (holder.videoControlsButton.visibility == View.VISIBLE) restoreFloatingControlPosition(holder)
        }
    }

    private tailrec fun Context.findActivity(): Activity? = when (this) {
        is Activity -> this
        is ContextWrapper -> baseContext.findActivity()
        else -> null
    }

    private fun isVideoUrl(url: String): Boolean =
        (sourceId == "miohentai_com" && Uri.parse(url).host.equals("cdn.miohentai.com", true)) ||
        Uri.parse(url).path.orEmpty().trimEnd('/').substringAfterLast('/')
            .let { it.endsWith(".mp4", ignoreCase = true) || it.endsWith(".webm", ignoreCase = true) || it.endsWith(".m3u8", ignoreCase = true) }

    /** HLS episodes play once; short MP4 clips keep looping as before. */
    private fun isStreamUrl(url: String): Boolean =
        Uri.parse(url).lastPathSegment.orEmpty().substringBefore('?').endsWith(".m3u8", ignoreCase = true)

    override fun onViewRecycled(holder: VH) {
        boundImages.entries.removeAll { it.value === holder.image }
        boundHolders.entries.removeAll { it.value === holder }
        holder.image.resetZoom()
        holder.image.onZoomChanged = null
        holder.image.setImageDrawable(null)
        holder.video.stopPlayback()
        releasePawchivePlayer(holder)
        holder.video.setOnPreparedListener(null)
        holder.video.setOnErrorListener(null)
        holder.video.setOnInfoListener(null)
        holder.mediaController.hide()
        stopControlUpdates(holder)
        if (floatingVideoControls) clearFloatingControls(holder)
        holder.video.visibility = View.GONE
        holder.videoControlsButton.visibility = View.GONE
        holder.videoControlBar.visibility = View.GONE
        exitFullScreen(holder)
        setVideoPageLayout(holder, false)
        holder.fullScreenButton.visibility = View.GONE
        holder.videoControlsButton.setOnClickListener(null)
        holder.rewindButton.setOnClickListener(null)
        holder.playPauseButton.setOnClickListener(null)
        holder.forwardButton.setOnClickListener(null)
        holder.speedButton.setOnClickListener(null)
        holder.seekBar.setOnSeekBarChangeListener(null)
        holder.fullScreenButton.setOnClickListener(null)
        holder.video.setOnClickListener(null)
        if (webtoon) holder.root.minimumHeight = holder.root.context.dp(320)
        super.onViewRecycled(holder)
    }

    fun resetZoom(position: Int) {
        boundImages[position]?.resetZoom()
    }
}
