package com.gameconnector

import android.app.Activity
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import com.gameconnector.hud.HudTelemetry
import com.gameconnector.hud.HudVisibility
import com.gameconnector.hud.PerformanceHud
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PerformanceHudTest {
    private fun View.descendants(): Sequence<View> = sequence {
        yield(this@descendants)
        if (this@descendants is ViewGroup) {
            for (i in 0 until childCount) yieldAll(getChildAt(i).descendants())
        }
    }

    @Test fun routeIsVisibleOnlyInExpandedModeAndFeedsTheDrawerEvenWhenHidden() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        activity.setContentView(View(activity))
        val hud = PerformanceHud(activity, persistPreference = false, showActions = false)
        var latest: HudTelemetry? = null
        hud.onTelemetryUpdated = { latest = it }
        hud.routeLabel = "IPv6 直连"
        hud.sample(60f, 1f, 23, (100L shl 32) or 1L, 16f, 0)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(View.GONE, hud.visibility)
        assertEquals("IPv6 直连", latest?.routeText)
        assertEquals(1.0, latest?.lossPct)
        assertEquals(0, latest?.consecutiveHighLossSamples)
        hud.toggleHidden()
        assertEquals("60 FPS", hud.text.toString())
        hud.performClick()
        assertTrue(hud.text.contains("RTT 23 ms"))
        assertTrue(hud.text.endsWith("IPv6 直连"))
        hud.routeLabel = "5G 中继"
        assertFalse(hud.text.contains("IPv6 直连"))
        assertTrue(hud.text.endsWith("5G 中继"))
        hud.sample(60f, 2f, 90, 0, 8f, 0)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("5G 中继", latest?.routeText)
        assertEquals(null, latest?.lossPct)
        assertTrue(hud.text.endsWith("5G 中继"))
        hud.performClick()
        assertEquals("60 FPS", hud.text.toString())
        controller.pause().stop().destroy()
    }

    @Test fun transitionsAcrossBriefExpandedAndZeroResidualHiddenAndPersistsChoice() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        activity.getSharedPreferences("gc.hud", 0).edit().clear().commit()
        activity.setContentView(View(activity))
        val root = activity.findViewById<FrameLayout>(android.R.id.content)

        val hud = PerformanceHud(activity, persistPreference = true)
        var latest: HudTelemetry? = null
        hud.onTelemetryUpdated = { latest = it }

        assertEquals(HudVisibility.HIDDEN, hud.hudVisibility)
        assertEquals(View.GONE, hud.visibility)
        assertTrue(hud.toggleHidden())
        assertEquals(HudVisibility.BRIEF, hud.hudVisibility)
        assertEquals(View.VISIBLE, hud.visibility)

        val hideBtn = root.descendants().first { it.contentDescription == "隐藏浮窗" }
        val actionsParent = hideBtn.parent as View
        assertEquals(View.GONE, actionsParent.visibility)

        // BRIEF -> EXPANDED
        hud.performClick()
        assertEquals(HudVisibility.EXPANDED, hud.hudVisibility)
        assertEquals(View.VISIBLE, actionsParent.visibility)

        // Clicking hide button -> HIDDEN with GONE visibility and zero action icons left
        hideBtn.performClick()
        assertEquals(HudVisibility.HIDDEN, hud.hudVisibility)
        assertEquals(View.GONE, hud.visibility)
        assertEquals(View.GONE, actionsParent.visibility)

        // Telemetry updates still feed StreamControlDrawer while HUD is hidden
        hud.sample(120.2f, 1.6f, 4, (200L shl 32) or 0L, 78.4f, 0)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("120 FPS", latest?.fpsText)
        assertEquals(View.GONE, hud.visibility)

        // New instance restores persisted HIDDEN preference
        val restored = PerformanceHud(activity, persistPreference = true)
        assertEquals(HudVisibility.HIDDEN, restored.hudVisibility)
        assertEquals(View.GONE, restored.visibility)

        // toggleHidden switches back to BRIEF
        assertTrue(restored.toggleHidden())
        assertEquals(HudVisibility.BRIEF, restored.hudVisibility)
        assertEquals(View.VISIBLE, restored.visibility)
        assertFalse(restored.toggleHidden())
        assertEquals(View.GONE, restored.visibility)

        controller.pause().stop().destroy()
    }
}
