package com.gameconnector

import android.app.Activity
import android.content.Intent
import android.os.Looper
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import android.widget.EditText
import android.widget.FrameLayout
import com.gameconnector.companion.QrScannerActivity
import com.gameconnector.display.QualityPreset
import com.gameconnector.display.StreamProfile
import com.gameconnector.hud.PerformanceHud
import com.gameconnector.ui.HomeActivity
import com.limelight.preferences.PreferenceConfiguration
import com.limelight.shadows.ShadowMoonBridge
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], shadows = [ShadowMoonBridge::class])
class HomeTest {
    private fun View.descendants(): Sequence<View> = sequence {
        yield(this@descendants)
        if (this@descendants is ViewGroup) {
            for (index in 0 until childCount) yieldAll(getChildAt(index).descendants())
        }
    }

    @Test fun scannerOffersPasteWithoutCameraPermission() {
        val controller = Robolectric.buildActivity(QrScannerActivity::class.java).setup()
        val activity = controller.get()
        val root = activity.findViewById<View>(android.R.id.content)
        root.descendants().filterIsInstance<TextView>().first { it.text.contains("手动粘贴") }.performClick()
        val dialog = org.robolectric.shadows.ShadowDialog.getLatestDialog() as androidx.appcompat.app.AlertDialog
        val edit = dialog.window!!.decorView.descendants().filterIsInstance<EditText>().first()
        edit.setText(payload(System.currentTimeMillis() + 90_000))
        dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).performClick()
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals(Activity.RESULT_OK, shadowOf(activity).resultCode)
        assertTrue(activity.isFinishing)
        controller.pause().stop().destroy()
    }

    @Test fun mainActivityLoadsAndRestores() {
        val controller = Robolectric.buildActivity(HomeActivity::class.java).setup()
        assertNotNull(controller.get().findViewById<View>(android.R.id.content))
        controller.recreate()
        controller.pause().stop().destroy()
    }

    @Test fun profileOnlyChangesExplicitLaunches() {
        val intent = Intent()
        val prefs = PreferenceConfiguration()
        assertFalse(StreamProfile.apply(intent, prefs))
        StreamProfile.attach(intent, QualityPreset.defaults[1])
        assertTrue(StreamProfile.apply(intent, prefs))
        assertEquals(3136, prefs.width)
        assertEquals(120f, prefs.fps, 0.01f)
        assertTrue(prefs.enableHdr)
        assertEquals(80000, prefs.meteredBitrate)
        assertEquals(0, prefs.renderMode)
        assertEquals(PreferenceConfiguration.FormatOption.FORCE_HEVC, prefs.videoFormat)
    }

    @Test fun hudCollapsesAndPassesOutsideTouchThrough() {
        val controller = Robolectric.buildActivity(Activity::class.java).setup()
        val activity = controller.get()
        var touched = false
        val game = View(activity).apply { setOnTouchListener { _, _ -> touched = true; true } }
        activity.setContentView(game)
        val hud = PerformanceHud(activity)
        val root = activity.findViewById<FrameLayout>(android.R.id.content)
        var opened = false
        hud.bindEditor({}) { opened = true }
        val edit = root.descendants().first { it.contentDescription == "手柄编辑" }
        assertEquals(View.GONE, edit.visibility)
        val exact = View.MeasureSpec.EXACTLY
        root.measure(View.MeasureSpec.makeMeasureSpec(1800, exact), View.MeasureSpec.makeMeasureSpec(900, exact))
        root.layout(0, 0, 1800, 900)
        hud.sample(143.9f, 2f, 5, (100L shl 32) or 2L, 53.5f, 0)
        shadowOf(Looper.getMainLooper()).idle()
        assertEquals("144 FPS", hud.text.toString())
        hud.performClick()
        assertTrue(hud.text.contains("2.00%") && hud.text.contains("53.5 Mbps"))
        assertEquals(View.VISIBLE, edit.visibility)
        edit.performClick()
        assertTrue(opened)
        shadowOf(Looper.getMainLooper()).idle()
        val x = game.right - 5f
        val y = game.bottom - 5f
        assertTrue(x > 0 && y > hud.bottom)
        val event = MotionEvent.obtain(0, 0, MotionEvent.ACTION_DOWN, x, y, 0)
        root.dispatchTouchEvent(event)
        event.recycle()
        assertTrue(touched)
        hud.performClick()
        assertEquals("144 FPS", hud.text.toString())
        assertEquals(View.GONE, edit.visibility)
        controller.pause().stop().destroy()
    }
}
