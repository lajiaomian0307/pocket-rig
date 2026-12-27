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
