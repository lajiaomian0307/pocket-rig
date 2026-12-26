package com.gameconnector.display

import android.app.Activity
import android.graphics.Color
import android.graphics.Rect
import android.os.Build
import android.view.RoundedCorner
import android.view.View
import android.view.Window
import android.view.WindowManager
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat

object SafeAreaInsetsHelper {
    data class Margins(val left: Int, val top: Int, val right: Int, val bottom: Int)

    fun combineBaseAndSystemInsets(base: Margins, systemBarsAndCutout: Margins) = Margins(
        left = base.left + systemBarsAndCutout.left.coerceAtLeast(0),
        top = base.top + systemBarsAndCutout.top.coerceAtLeast(0),
        right = base.right + systemBarsAndCutout.right.coerceAtLeast(0),
        bottom = base.bottom + systemBarsAndCutout.bottom.coerceAtLeast(0),
    )

    @Suppress("DEPRECATION")
    fun applyEdgeToEdge(
        activity: Activity,
        paddedTarget: View,
        baseLeft: Int,
        baseTop: Int,
        baseRight: Int,
        baseBottom: Int
    ) {
        val window = activity.window
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.statusBarColor = Color.TRANSPARENT
        window.navigationBarColor = Color.TRANSPARENT
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            window.isNavigationBarContrastEnforced = false
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                } else {
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
            }
        }
        WindowInsetsControllerCompat(window, window.decorView).apply {
            isAppearanceLightStatusBars = false
            isAppearanceLightNavigationBars = false
        }
        val base = Margins(baseLeft, baseTop, baseRight, baseBottom)
        paddedTarget.setPadding(base.left, base.top, base.right, base.bottom)
        ViewCompat.setOnApplyWindowInsetsListener(paddedTarget) { view, windowInsets ->
            val mask = WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout()
            val bars = windowInsets.getInsets(mask)
            val combined = combineBaseAndSystemInsets(base, Margins(bars.left, bars.top, bars.right, bars.bottom))
            view.setPadding(combined.left, combined.top, combined.right, combined.bottom)
            windowInsets
        }
        ViewCompat.requestApplyInsets(paddedTarget)
    }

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
