package com.gameconnector.companion

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.WindowManager
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.zxing.BarcodeFormat
import com.google.zxing.DecodeHintType
import com.journeyapps.barcodescanner.DecoratedBarcodeView
import com.journeyapps.barcodescanner.DefaultDecoderFactory
import com.journeyapps.barcodescanner.Size
import com.journeyapps.barcodescanner.camera.CameraSettings
import kotlin.math.min

class QrScannerActivity : AppCompatActivity() {
    private lateinit var camera: DecoratedBarcodeView
    private lateinit var hint: TextView
    private var editing = false
    private var done = false
    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        if (it) resumeCamera()
        else hint.text = "相机权限未开启，可手动粘贴 PC Hub 配对链接。"
    }

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        val pad = (20 * resources.displayMetrics.density).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        hint = TextView(this).apply {
            text = "扫描 PC Hub  ·  手机配对"
            textSize = 20f
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, pad)
        }
        root.addView(hint)
        camera = DecoratedBarcodeView(this)
        val dm = resources.displayMetrics
        val box = (min(dm.widthPixels, dm.heightPixels) * 0.78f).toInt().coerceAtLeast(320)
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
            2
        )
        camera.setStatusText("将电脑上的二维码放入取景框（略微拉远 20~35cm 更易对焦）")
        camera.decodeContinuous { result -> if (!editing && !done) accept(result.text) }
        root.addView(camera, LinearLayout.LayoutParams(-1, 0, 1f))
        root.addView(MaterialButton(this).apply {
            text = "手动粘贴配对链接"
            setOnClickListener { paste() }
        })
        setContentView(root)
        if (!allowed() && state == null) permission.launch(Manifest.permission.CAMERA)
    }

    private fun allowed() = checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED
    private fun resumeCamera() {
        if (allowed() && !editing && !done && lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED))
            camera.resume()
    }
    override fun onResume() { super.onResume(); if (allowed() && !editing && !done) camera.resume() }
    override fun onPause() { camera.pause(); super.onPause() }

    private fun paste() {
        editing = true
        camera.pause()
        val field = EditText(this).apply {
            hint = "gc://pair?d=… 或 JSON"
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
        } catch (e: IllegalArgumentException) { hint.text = e.message }
    }
}
