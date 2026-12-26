package com.gameconnector

import android.content.DialogInterface
import android.view.InputDevice
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.appcompat.app.AlertDialog
import com.gameconnector.companion.CompanionClient
import com.gameconnector.display.SafeAreaInsetsHelper.Margins
import com.gameconnector.gamepad.*
import com.limelight.nvstream.input.ControllerPacket.A_FLAG
import org.junit.*
import org.junit.Assert.*
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowDialog
import org.robolectric.shadows.ShadowLooper

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LayoutEditorOverlayTest {
    @get:Rule val temp = TemporaryFolder()
    private val controller by lazy { Robolectric.buildActivity(ComponentActivity::class.java).setup() }
    private val activity get() = controller.get()
    private val margins = Margins(100,50,100,50)
    private val initial = layout(button("A",.25), button("B",.75))
    private var exited = false
    private val editor by lazy {
        val repo = LayoutRepository(temp.root, hostId, "game", null,
            LayoutTemplates.read(activity), null, CompanionClient())
        LayoutEditorOverlay(activity, repo, LayoutResult(initial, SyncStatus.LOCAL), {}) { exited = true }
            .also { it.setSafeArea(margins); attach(it) }
    }

    private fun attach(view: View) {
        activity.setContentView(view)
        val exact = View.MeasureSpec.EXACTLY
        view.measure(View.MeasureSpec.makeMeasureSpec(2200,exact), View.MeasureSpec.makeMeasureSpec(1100,exact))
        view.layout(0,0,2200,1100)
    }
    private fun View.items(): Sequence<View> = sequence {
        yield(this@items)
        if (this@items is ViewGroup) for (i in 0 until childCount) yieldAll(getChildAt(i).items())
    }
    private fun click(label: String) {
        assertTrue(editor.items().filterIsInstance<TextView>().first { it.text == label }.performClick())
    }
    private fun View.touch(action: Int, x: Float, y: Float): Boolean {
        val event = MotionEvent.obtain(0,10,action,x,y,0)
        event.source = InputDevice.SOURCE_TOUCHSCREEN
        return try { dispatchTouchEvent(event) } finally { event.recycle() }
    }
    @After fun stop() { controller.pause().stop().destroy() }

    @Test fun dragSnapCancelAndUndoInSafeArea() {
        click("吸附 · 关")
        assertTrue(editor.touch(MotionEvent.ACTION_DOWN,600f,550f))
        editor.touch(MotionEvent.ACTION_MOVE,911f,453f)
        editor.touch(MotionEvent.ACTION_UP,911f,453f)
        assertEquals(.4,editor.draft.controls.first().x,1e-8)
        assertEquals(.4,editor.draft.controls.first().y,1e-8)
        editor.touch(MotionEvent.ACTION_DOWN,900f,450f)
        editor.touch(MotionEvent.ACTION_MOVE,0f,0f)
        assertEquals(.04,editor.draft.controls.first().x,1e-8)
        assertEquals(.08,editor.draft.controls.first().y,1e-8)
        editor.touch(MotionEvent.ACTION_CANCEL,0f,0f)
        assertEquals(.4,editor.draft.controls.first().x,1e-8)
        click("删除")
        assertEquals(1,editor.draft.controls.size)
        click("撤销")
        click("撤销")
        assertEquals(initial,editor.draft)
        click("退出")
        assertTrue(exited)
    }

    @Test fun globalSettingsPreviewCancelAndRestore() {
        click("全局设置")
        val dialog = ShadowDialog.getLatestDialog() as AlertDialog
        dialog.window!!.decorView.items().filterIsInstance<CheckBox>().first().performClick()
        assertFalse(editor.draft.settings.autoHideOnPhysicalGamepad)
        dialog.getButton(DialogInterface.BUTTON_NEGATIVE).performClick()
        ShadowLooper.idleMainLooper()
        assertEquals(initial,editor.draft)
    }

    @Test fun hidingReleasesTouchAndResetsEvenLatchedKeys() {
        val sent = mutableListOf<PadFrame>()
        val out = GamepadOutput { _, _, frame -> sent.add(frame) }
        out.enable(true)
        val pad = GamepadView(activity,out)
        attach(pad)
        pad.configure(layout(button("A",.25,Press.TOGGLE)),margins)
        pad.interactive(true)
        assertFalse(pad.touch(MotionEvent.ACTION_DOWN,1500f,500f))
        assertTrue(pad.touch(MotionEvent.ACTION_DOWN,600f,550f))
        assertTrue(pad.touch(MotionEvent.ACTION_UP,600f,550f))
        assertEquals(A_FLAG,sent.last().buttons)
        pad.showPad(false)
        assertEquals(PadFrame.ZERO,sent.last())
        assertFalse(pad.touch(MotionEvent.ACTION_DOWN,600f,550f))
        pad.showPad(true)
        pad.interactive(true)
        assertTrue(pad.touch(MotionEvent.ACTION_DOWN,600f,550f))
        assertEquals(A_FLAG,sent.last().buttons)
        pad.touch(MotionEvent.ACTION_CANCEL,600f,550f)
        assertEquals(PadFrame.ZERO,sent.last())
    }
}
