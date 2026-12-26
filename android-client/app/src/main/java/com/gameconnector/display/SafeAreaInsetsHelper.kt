package com.gameconnector.display

import android.graphics.Rect
import android.os.Build
import android.view.RoundedCorner
import android.view.View
import android.view.Window
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

object SafeAreaInsetsHelper {
    data class Margins(val left: Int, val top: Int, val right: Int, val bottom: Int)

    fun calculate(cutout: Margins, topLeft: Int, topRight: Int, bottomLeft: Int,
                  bottomRight: Int, padding: Int) = Margins(
        maxOf(cutout.left, topLeft, bottomLeft) + padding,
        maxOf(cutout.top, topLeft, topRight) + padding,
        maxOf(cutout.right, topRight, bottomRight) + padding,
        maxOf(cutout.bottom, bottomLeft, bottomRight) + padding
    )

    fun attach(window: Window, content: View, update: (Margins) -> Unit) {
        WindowCompat.getInsetsController(window, content).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            hide(WindowInsetsCompat.Type.systemBars())
        }
        val density = content.resources.displayMetrics.density
        fun refresh() {
            val insets = content.rootWindowInsets ?: return
            val cutout = if (Build.VERSION.SDK_INT >= 28) insets.displayCutout else null
            val unsafe = if (Build.VERSION.SDK_INT >= 28 && cutout != null) {
                Margins(cutout.safeInsetLeft, cutout.safeInsetTop, cutout.safeInsetRight, cutout.safeInsetBottom)
            } else Margins(0, 0, 0, 0)
            val padding = (8 * density).toInt()
            val safe = if (Build.VERSION.SDK_INT >= 31) {
                fun radius(position: Int) = insets.getRoundedCorner(position)?.radius ?: 0
                calculate(unsafe, radius(RoundedCorner.POSITION_TOP_LEFT), radius(RoundedCorner.POSITION_TOP_RIGHT),
                    radius(RoundedCorner.POSITION_BOTTOM_LEFT), radius(RoundedCorner.POSITION_BOTTOM_RIGHT), padding)
            } else calculate(unsafe, 0, 0, 0, 0, padding)
            update(safe)
            if (Build.VERSION.SDK_INT >= 29 && content.width > 0 && content.height > 0) {
                val width = minOf(content.width, (28 * density).toInt())
                val bottom = (content.height - safe.bottom).coerceAtLeast(0)
                val top = maxOf(safe.top, bottom - (200 * density).toInt())
                if (bottom > top) content.systemGestureExclusionRects = listOf(
                    Rect(0, top, width, bottom), Rect(content.width - width, top, content.width, bottom)
                )
            }
        }
        content.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> refresh() }
        content.setOnApplyWindowInsetsListener { view, insets ->
            view.post { refresh() }
            view.onApplyWindowInsets(insets)
        }
        content.post { refresh() }
    }
}
