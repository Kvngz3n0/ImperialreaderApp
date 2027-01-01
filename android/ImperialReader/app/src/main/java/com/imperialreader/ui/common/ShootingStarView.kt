package com.imperialreader.ui.common

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PointF
import android.graphics.RadialGradient
import android.graphics.Shader
import android.util.AttributeSet
import android.util.TypedValue
import android.view.View
import android.view.animation.AccelerateInterpolator
import androidx.core.graphics.withSave
import com.imperialreader.R

class ShootingStarView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {
    private val starColor = TypedValue().let { value ->
        if (context.theme.resolveAttribute(com.google.android.material.R.attr.colorPrimary, value, true)) {
            value.data
        } else {
            context.getColor(R.color.gold)
        }
    }
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var progress = 0f
    private var animator: ValueAnimator? = null

    init {
        visibility = GONE
    }

    fun play() {
        animator?.cancel()
        progress = 0f
        visibility = VISIBLE
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 850L
            interpolator = AccelerateInterpolator()
            addUpdateListener {
                progress = it.animatedValue as Float
                invalidate()
            }
            doOnEnd {
                visibility = GONE
                animator = null
            }
            start()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width <= 0 || height <= 0) return
        val x = -width * 0.1f + width * 1.2f * progress
        val y = height * (0.72f - 0.38f * progress)
        val tail = Path().apply {
            moveTo(x, y)
            lineTo(x - width * 0.2f, y + height * 0.28f)
        }
        paint.style = Paint.Style.STROKE
        paint.strokeWidth = height * 0.055f
        paint.strokeCap = Paint.Cap.ROUND
        paint.shader = android.graphics.LinearGradient(
            x - width * 0.2f, y + height * 0.28f, x, y,
            intArrayOf(starColor and 0x00FFFFFF, starColor),
            null,
            Shader.TileMode.CLAMP
        )
        canvas.drawPath(tail, paint)
        paint.shader = null
        paint.style = Paint.Style.FILL
        val radius = height * 0.11f
        paint.shader = RadialGradient(
            x, y, radius * 2f,
            intArrayOf(starColor, starColor and 0x00FFFFFF),
            null,
            Shader.TileMode.CLAMP
        )
        canvas.drawCircle(x, y, radius * 2f, paint)
        paint.shader = null
        canvas.withSave {
            translate(x, y)
            val points = listOf(
                PointF(0f, -radius),
                PointF(radius * 0.24f, -radius * 0.24f),
                PointF(radius, 0f),
                PointF(radius * 0.24f, radius * 0.24f),
                PointF(0f, radius),
                PointF(-radius * 0.24f, radius * 0.24f),
                PointF(-radius, 0f),
                PointF(-radius * 0.24f, -radius * 0.24f)
            )
            val star = Path().apply {
                moveTo(points.first().x, points.first().y)
                points.drop(1).forEach { lineTo(it.x, it.y) }
                close()
            }
            paint.color = starColor
            canvas.drawPath(star, paint)
        }
    }

    override fun onDetachedFromWindow() {
        animator?.cancel()
        animator = null
        super.onDetachedFromWindow()
    }

    private fun ValueAnimator.doOnEnd(action: () -> Unit) {
        addListener(object : android.animation.AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: android.animation.Animator) = action()
        })
    }
}
