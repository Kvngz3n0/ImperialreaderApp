package com.imperialreader.ui.reader

import kotlin.math.max

internal data class FloatingControlInsets(
    val left: Int = 0,
    val top: Int = 0,
    val right: Int = 0,
    val bottom: Int = 0
)

internal data class FloatingControlBounds(
    val minX: Int,
    val minY: Int,
    val maxX: Int,
    val maxY: Int
)

internal data class FloatingControlPoint(val x: Int, val y: Int)

internal data class FloatingControlFractions(val x: Float, val y: Float)

internal fun floatingControlBounds(
    pageWidth: Int,
    pageHeight: Int,
    elementWidth: Int,
    elementHeight: Int,
    insets: FloatingControlInsets,
    topBarHeight: Int,
    bottomBarHeight: Int,
    margin: Int
): FloatingControlBounds {
    val left = insets.left + margin
    val top = max(insets.top, topBarHeight) + margin
    val right = (pageWidth - insets.right - margin - elementWidth).coerceAtLeast(left)
    val bottom = (pageHeight - max(insets.bottom, bottomBarHeight) - margin - elementHeight)
        .coerceAtLeast(top)
    return FloatingControlBounds(left, top, right, bottom)
}

internal fun clampFloatingControlPoint(
    point: FloatingControlPoint,
    bounds: FloatingControlBounds
) = FloatingControlPoint(
    point.x.coerceIn(bounds.minX, bounds.maxX),
    point.y.coerceIn(bounds.minY, bounds.maxY)
)

internal fun snapFloatingControlToEdge(
    point: FloatingControlPoint,
    bounds: FloatingControlBounds
): FloatingControlPoint {
    val clamped = clampFloatingControlPoint(point, bounds)
    val x = if (clamped.x - bounds.minX <= bounds.maxX - clamped.x) bounds.minX else bounds.maxX
    return FloatingControlPoint(x, clamped.y)
}

internal fun floatingControlFractions(
    point: FloatingControlPoint,
    pageWidth: Int,
    pageHeight: Int
) = FloatingControlFractions(
    x = if (pageWidth > 0) (point.x.toFloat() / pageWidth).coerceIn(0f, 1f) else 1f,
    y = if (pageHeight > 0) (point.y.toFloat() / pageHeight).coerceIn(0f, 1f) else 0.5f
)

internal fun floatingControlPoint(
    fractions: FloatingControlFractions,
    pageWidth: Int,
    pageHeight: Int,
    bounds: FloatingControlBounds
) = clampFloatingControlPoint(
    FloatingControlPoint(
        (fractions.x.coerceIn(0f, 1f) * pageWidth).toInt(),
        (fractions.y.coerceIn(0f, 1f) * pageHeight).toInt()
    ),
    bounds
)
