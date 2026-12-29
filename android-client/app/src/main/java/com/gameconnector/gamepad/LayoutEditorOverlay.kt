package com.gameconnector.gamepad

import android.content.Context
import android.graphics.*
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.*
import androidx.lifecycle.lifecycleScope
import com.gameconnector.display.SafeAreaInsetsHelper.Margins
import com.gameconnector.ui.ConnectorDesign
import androidx.activity.ComponentActivity
import kotlinx.coroutines.*

internal fun Context.conflictDialog(resolve: (Boolean) -> Unit) {
    dialog().setTitle("布局版本冲突").setMessage("电脑上的布局已更新。拉取会替换手机的修改，覆盖则会把手机的方案写入电脑。")
        .setPositiveButton("拉取最新") { _, _ -> resolve(false) }
        .setNegativeButton("覆盖保存") { _, _ -> resolve(true) }
        .setNeutralButton("保留待处理", null).show()
}

internal class LayoutEditorOverlay(
    private val game: ComponentActivity,
    private val repository: LayoutRepository,
    initial: LayoutResult,
    private val applied: (LayoutResult) -> Unit,
    private val exit: () -> Unit
) : FrameLayout(game) {
    private var saved = initial
    var draft = initial.layout
        private set
    private val painter = PadPainter()
    private val gridPaint = Paint().apply { color = ConnectorDesign.BLUE_SOFT; strokeWidth = 1f }
    private val history = ArrayDeque<ControllerLayout>()
    private var selection: String? = null
    private var snap = false
    private var busy = false
    private var dragId = -1
    private var beforeDrag = draft
    private var offset = Point.ZERO
    private var margins = Margins(0,0,0,0)
    private val area get() = safe(margins)
    private val tools = LinearLayout(context)
    private val actions = LinearLayout(context)
    private val title = chip("选择控件") { pick() }
    private val undo = chip("撤销") {
        if (history.isNotEmpty()) {
            draft = history.removeLast().copy(updatedAt = saved.layout.updatedAt)
            refresh()
        }
    }

    init {
        elevation = dp(30).toFloat()
        setBackgroundColor(0x7309090B)
        setWillNotDraw(false)
        isClickable = true
        tools.addView(chip("模板") {
            val all = repository.templates.all
            context.dialog().setTitle("切换模板").setItems(all.map { it.name }.toTypedArray()) { _, i ->
                change(all[i].copy(gameId = draft.gameId, updatedAt = draft.updatedAt))
            }.show()
        })
        tools.addView(undo)
        val grid = chip("吸附 · 关") {}
        grid.setOnClickListener {
            snap = !snap
            grid.text = if (snap) "吸附 · 开" else "吸附 · 关"
            invalidate()
        }
        tools.addView(grid)
        tools.addView(chip("全局设置") {
            val old = draft
            globalProperties(context, draft.settings, { draft = old.copy(settings = it); invalidate() }) { finishEdit(old, it) }
        })
        tools.addView(chip("恢复默认") {
            context.dialog().setTitle("恢复游戏默认布局？")
                .setMessage("将清除手机和 PC Hub 上该游戏的自定义方案。")
                .setPositiveButton("恢复") { _, _ -> val revision = saved.layout.updatedAt; sync { repository.reset(revision) } }
                .setNegativeButton("取消", null).show()
        })
        tools.addView(chip("保存并同步", true) { save() })
        tools.addView(chip("退出") { requestExit() })
        actions.addView(title)
        actions.addView(chip("属性") { edit() })
        actions.addView(chip("新增") {
            addControl(context) {
                selection = it.id
                change(draft.copy(controls = draft.controls + it))
            }
        })
        actions.addView(chip("删除") {
            when {
                selection == null -> toast("先选择一个控件")
                draft.controls.size == 1 -> toast("至少保留一个控件")
                else -> change(draft.copy(controls = draft.controls.filterNot { it.id == selection }))
            }
        })
        val collapse = chip("收起") {}
        collapse.setOnClickListener {
            val hide = getChildAt(0).visibility == VISIBLE
            getChildAt(0).visibility = if (hide) GONE else VISIBLE
            for (i in 0 until actions.childCount - 1) actions.getChildAt(i).visibility = if (hide) GONE else VISIBLE
            collapse.text = if (hide) "工具" else "收起"
        }
        actions.addView(collapse)
        bar(tools, Gravity.TOP)
        bar(actions, Gravity.BOTTOM)
        refresh()
        if (initial.status == SyncStatus.CONFLICT) post { if (isAttachedToWindow) conflict() }
    }

    private fun bar(items: LinearLayout, gravity: Int) {
        items.setBackgroundColor(ConnectorDesign.BG_SURFACE)
        val scroll = HorizontalScrollView(context).apply { addView(items) }
        addView(scroll, LayoutParams(-2, -2, gravity or Gravity.CENTER_HORIZONTAL))
    }
    private fun chip(name: String, primary: Boolean = false, action: () -> Unit) = TextView(context).apply {
        text = name
        textSize = 14f
        gravity = Gravity.CENTER
        minHeight = dp(44)
        minWidth = dp(52)
        setPadding(dp(12), 0, dp(12), 0)
        setTextColor(if (primary) ConnectorDesign.INK_DARK else ConnectorDesign.TEXT_PRIMARY)
        if (primary) background = ConnectorDesign.pillDrawable(context, ConnectorDesign.TEXT_PRIMARY)
        isFocusable = true
        setOnClickListener { if (!busy) action() }
    }

    fun setSafeArea(value: Margins) {
        if (margins == value) return
        margins = value
        setPadding(value.left, value.top, value.right, value.bottom)
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val safe = area
        if (snap) {
            canvas.save()
            canvas.translate(safe.left.toFloat(), safe.top.toFloat())
            val w = safe.width.toFloat()
            val h = safe.height.toFloat()
            for (i in 0..40) {
                canvas.drawLine(w*i/40, 0f, w*i/40, h, gridPaint)
                canvas.drawLine(0f,h*i/40,w,h*i/40,gridPaint)
            }
            canvas.restore()
        }
        painter.draw(canvas, draft, safe, safe.shapes(draft), selected = selection)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (busy) return true
        val index = event.actionIndex
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                val x = event.x.toDouble()
                val y = event.y.toDouble()
                val hit = area.shapes(draft).lastOrNull { it.hit(x, y) }
                selection = hit?.control?.id
                refresh()
                if (hit == null) return true
                beforeDrag = draft
                dragId = event.getPointerId(index)
                offset = Point(x-hit.origin.x, y-hit.origin.y)
            }
            MotionEvent.ACTION_MOVE -> {
                val active = event.findPointerIndex(dragId)
                if (active < 0) return true
                val safe = area
                val pos = safe.normalized(event.getX(active) - offset.x, event.getY(active) - offset.y)
                draft = draft.copy(controls = draft.controls.map {
                    if (it.id == selection) safe.place(it, pos.x, pos.y, snap) else it
                })
                invalidate()
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_POINTER_UP -> if (dragId == event.getPointerId(index)) {
                dragId = -1
                finishEdit(beforeDrag, true)
            }
            MotionEvent.ACTION_CANCEL -> if (dragId >= 0) {
                dragId = -1
                finishEdit(beforeDrag, false)
            }
        }
        return true
    }

    private fun pick() {
        val controls = draft.controls
        context.dialog().setTitle("选择控件").setItems(controls.map { it.title }.toTypedArray()) { _, i ->
            selection = controls[i].id
            refresh()
            edit()
        }.show()
    }

    private fun edit() {
        val current = draft.controls.find { it.id == selection } ?: return pick()
        val old = draft
        controlProperties(context, current, { control ->
            draft = old.copy(controls = old.controls.map { if (it.id == selection) area.place(control) else it })
            invalidate()
        }) { finishEdit(old, it) }
    }

    private fun change(next: ControllerLayout) {
        val old = draft
        draft = next
        finishEdit(old, true)
    }
    private fun finishEdit(old: ControllerLayout, keep: Boolean) {
        if (!keep) draft = old
        if (old.copy(updatedAt = draft.updatedAt) != draft) {
            if (history.size == 64) history.removeFirst()
            history.addLast(old)
        }
        refresh()
    }
    private fun refresh() {
        val current = draft.controls.find { it.id == selection }
        if (current == null) selection = null
        title.text = (current?.title ?: "选择控件").take(12) + " ▾"
        undo.alpha = if (history.isEmpty()) .4f else 1f
        invalidate()
    }

    private fun toast(text: String) = Toast.makeText(context, text, Toast.LENGTH_SHORT).show()
    private fun conflict() = context.conflictDialog { overwrite ->
        sync { if (overwrite) repository.overwrite() else repository.pull() }
    }
    private fun save(andExit: Boolean = false) {
        val snapshot = draft.copy(updatedAt = saved.layout.updatedAt)
        sync(andExit) { repository.save(snapshot) }
    }
    private fun sync(andExit: Boolean = false, task: () -> LayoutResult) {
        if (busy) return
        busy = true
        tools.alpha = .5f
        game.lifecycleScope.launch {
            try {
                val result = withContext(Dispatchers.IO) { task() }
                saved = result
                change(result.layout)
                applied(result)
                if (result.status == SyncStatus.CONFLICT) conflict()
                else {
                    toast(result.status.message)
                    if (andExit) exit()
                }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { toast("操作失败，编辑内容已保留，请检查连接和存储。") }
            finally { busy = false; tools.alpha = 1f }
        }
    }
    fun requestExit() {
        if (busy) return toast("正在保存，请稍等")
        if (draft == saved.layout) exit()
        else context.dialog().setTitle("还有未保存的修改")
            .setPositiveButton("保存并同步") { _, _ -> save(andExit = true) }
            .setNegativeButton("放弃修改") { _, _ -> exit() }
            .setNeutralButton("继续编辑", null).show()
    }
}
