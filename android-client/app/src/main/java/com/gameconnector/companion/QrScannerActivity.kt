package com.gameconnector.companion

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.os.Bundle
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.WindowManager
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import com.gameconnector.display.SafeAreaInsetsHelper
import com.gameconnector.ui.ConnectorDesign
import com.gameconnector.ui.ConnectorDesign.installPressScale
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.zxing.BarcodeFormat
import com.google.zxing.DecodeHintType
import com.journeyapps.barcodescanner.DecoratedBarcodeView
import com.journeyapps.barcodescanner.DefaultDecoderFactory
import com.journeyapps.barcodescanner.Size
import com.journeyapps.barcodescanner.camera.CameraSettings
import com.limelight.R
import kotlin.math.min

class QrScannerActivity : AppCompatActivity() {
    private lateinit var camera: DecoratedBarcodeView
    private lateinit var hint: TextView
    private var torchButton: MaterialButton? = null
    private var torchOn = false
    private var editing = false
    private var done = false
    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        if (it) resumeCamera()
        else hint.text = "相机权限未开启，可点击下方按钮手动粘贴配对链接。"
    }

    private fun dp(v: Int) = ConnectorDesign.dp(this, v)

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        val pad = dp(20)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ConnectorDesign.BG_OBSIDIAN)
        }

        // Top navigation bar clear of status bar & punch-hole
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val backBtn = ImageButton(this).apply {
            contentDescription = "返回"
            setImageResource(R.drawable.ic_gc_close)
            setColorFilter(ConnectorDesign.TEXT_PRIMARY)
            background = ConnectorDesign.pillDrawable(context, ConnectorDesign.BG_SURFACE, ConnectorDesign.BORDER_ELEVATED)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            setPadding(dp(10), dp(10), dp(10), dp(10))
            installPressScale()
            setOnClickListener { finish() }
        }
        topBar.addView(backBtn, LinearLayout.LayoutParams(dp(42), dp(42)))

        val titleCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), 0, 0, 0)
            addView(TextView(this@QrScannerActivity).apply {
                text = "扫码配对游戏电脑"
                textSize = 19f
                setTextColor(ConnectorDesign.TEXT_PRIMARY)
                setTypeface(typeface, Typeface.BOLD)
            })
            hint = TextView(this@QrScannerActivity).apply {
                text = "打开 PC Hub 的「手机配对」，对准二维码。"
                textSize = 13f
                setTextColor(ConnectorDesign.TEXT_MUTED)
            }
            addView(hint)
        }
        topBar.addView(titleCol, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        root.addView(topBar)

        // Framed camera viewfinder card
        val cameraFrame = FrameLayout(this).apply {
            background = ConnectorDesign.cardDrawable(context, ConnectorDesign.BG_SURFACE, ConnectorDesign.BORDER_ELEVATED, 22)
            val inner = dp(3)
            setPadding(inner, inner, inner, inner)
            clipToOutline = true
        }
        camera = DecoratedBarcodeView(this)
        val dm = resources.displayMetrics
        val box = (min(dm.widthPixels, dm.heightPixels) * 0.82f).toInt().coerceAtLeast(300)
        camera.barcodeView.framingRectSize = Size(box, box)
        camera.barcodeView.cameraSettings = CameraSettings().apply {
            isAutoFocusEnabled = true
            isContinuousFocusEnabled = true
            isExposureEnabled = true
            focusMode = CameraSettings.FocusMode.CONTINUOUS
        }
        camera.barcodeView.decoderFactory = DefaultDecoderFactory(
            listOf(BarcodeFormat.QR_CODE),
            mapOf(DecodeHintType.TRY_HARDER to true),
            null,
            0
        )
        camera.setStatusText("与屏幕保持 20–35 cm 距离")
        camera.decodeContinuous { result -> if (!editing && !done) accept(result.text) }
        cameraFrame.addView(camera, FrameLayout.LayoutParams(-1, -1))
        root.addView(cameraFrame, LinearLayout.LayoutParams(-1, 0, 1f).apply {
            topMargin = dp(16)
            bottomMargin = dp(16)
        })

        val pasteButton = MaterialButton(this).apply {
            text = "手动粘贴配对链接"
            isAllCaps = false
            textSize = 14f
            setPadding(dp(8), 0, dp(8), 0)
            setTypeface(typeface, Typeface.BOLD)
            icon = ContextCompat.getDrawable(this@QrScannerActivity, R.drawable.ic_gc_paste)
            iconTint = ColorStateList.valueOf(ConnectorDesign.INK_DARK)
            iconPadding = dp(8)
            iconGravity = MaterialButton.ICON_GRAVITY_TEXT_START
            cornerRadius = dp(999)
            minHeight = dp(52)
            backgroundTintList = ColorStateList.valueOf(ConnectorDesign.TEXT_PRIMARY)
            setTextColor(ConnectorDesign.INK_DARK)
            installPressScale()
            setOnClickListener { paste() }
        }
        val actions = LinearLayout(this).apply { gravity = Gravity.CENTER_VERTICAL }
        actions.addView(pasteButton, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        if (packageManager.hasSystemFeature(PackageManager.FEATURE_CAMERA_FLASH)) {
            val button = MaterialButton(this).apply {
                text = "开启补光"
                isEnabled = allowed()
                minHeight = dp(52)
                cornerRadius = dp(999)
                minWidth = 0
                setPadding(dp(12), 0, dp(12), 0)
                backgroundTintList = ColorStateList.valueOf(ConnectorDesign.BG_SURFACE_ELEVATED)
                strokeWidth = 1
                strokeColor = ColorStateList.valueOf(ConnectorDesign.BORDER_ELEVATED)
                setTextColor(ConnectorDesign.TEXT_PRIMARY)
                installPressScale()
                setOnClickListener { setTorch(!torchOn) }
            }
            torchButton = button
            actions.addView(button, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(10) })
        }
        root.addView(actions, LinearLayout.LayoutParams(-1, LinearLayout.LayoutParams.WRAP_CONTENT))

        setContentView(root)
        SafeAreaInsetsHelper.applyEdgeToEdge(this, root, pad, dp(14), pad, dp(18))
        if (!allowed() && state == null) permission.launch(Manifest.permission.CAMERA)
    }

    private fun allowed() = checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
    private fun setTorch(on: Boolean) {
        if (on == torchOn) return
        if (on) camera.setTorchOn() else camera.setTorchOff()
        torchOn = on
        torchButton?.apply {
            text = if (on) "关闭补光" else "开启补光"
            isSelected = on
            backgroundTintList = ColorStateList.valueOf(if (on) ConnectorDesign.BLUE_SOFT else ConnectorDesign.BG_SURFACE_ELEVATED)
            strokeColor = ColorStateList.valueOf(if (on) ConnectorDesign.ACCENT_BLUE else ConnectorDesign.BORDER_ELEVATED)
        }
    }
    private fun pauseCamera() {
        setTorch(false)
        camera.pause()
    }
    private fun resumeCamera() {
        torchButton?.isEnabled = allowed()
        if (allowed() && !editing && !done && lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED))
            camera.resume()
    }
    override fun onResume() {
        super.onResume()
        torchButton?.isEnabled = allowed()
        if (allowed() && !editing && !done) camera.resume()
    }
    override fun onPause() { pauseCamera(); super.onPause() }

    private fun paste() {
        editing = true
        pauseCamera()
        val field = EditText(this).apply {
            hint = "gc://pair?d=… 或 JSON"
            setTextColor(ConnectorDesign.TEXT_PRIMARY)
            setHintTextColor(ConnectorDesign.TEXT_MUTED)
            setPadding(dp(22), dp(14), dp(22), dp(14))
            isSaveEnabled = false
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
            filters = arrayOf(InputFilter.LengthFilter(8192))
        }
        val dialog = MaterialAlertDialogBuilder(this).setTitle("粘贴配对链接").setView(field)
            .setPositiveButton("连接") { _, _ -> accept(field.text.toString()) }
            .setNegativeButton("取消", null).setOnDismissListener {
                field.text.clear()
                editing = false
                resumeCamera()
            }.create()
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        dialog.show()
    }

    private fun accept(raw: String) {
        try {
            QrPairParser.parse(raw)
            done = true
            setResult(RESULT_OK, Intent().putExtra("pair", raw))
            finish()
        } catch (e: IllegalArgumentException) {
            if (hint.text.toString() == e.message) return
            hint.setTextColor(ConnectorDesign.DANGER_RED)
            hint.text = e.message
        }
    }
}
