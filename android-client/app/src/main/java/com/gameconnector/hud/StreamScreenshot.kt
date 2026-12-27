package com.gameconnector.hud

import android.app.Activity
import android.content.ContentValues
import android.graphics.Bitmap
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.view.PixelCopy
import android.view.SurfaceView
import android.widget.Toast
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

object StreamScreenshot {
    @JvmStatic fun capture(activity: Activity, surface: SurfaceView, width: Int, height: Int) {
        if (Build.VERSION.SDK_INT < 29 || !surface.holder.surface.isValid) {
            toast(activity, "当前设备无法保存串流截图")
            return
        }
        val owner = activity as? LifecycleOwner ?: return
        val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val requested = runCatching {
            PixelCopy.request(surface, bitmap, { result ->
                if (result != PixelCopy.SUCCESS || activity.isDestroyed) {
                    bitmap.recycle()
                    if (!activity.isDestroyed) toast(activity, "截图失败，请稍后重试")
                } else owner.lifecycleScope.launch(Dispatchers.IO) {
                    try {
                        val saved = runCatching { save(activity, bitmap) }.isSuccess
                        withContext(Dispatchers.Main) {
                            toast(activity, if (saved) "截图已保存至 Pictures/GameConnector" else "截图保存失败")
                        }
                    } finally { bitmap.recycle() }
                }
            }, Handler(Looper.getMainLooper()))
        }
        if (requested.isFailure) {
            bitmap.recycle()
            toast(activity, "截图失败，请稍后重试")
        }
    }

    private fun save(activity: Activity, bitmap: Bitmap) {
        val resolver = activity.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, "GameConnector-${System.currentTimeMillis()}.png")
            put(MediaStore.Images.Media.MIME_TYPE, "image/png")
            put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/GameConnector")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        val uri = checkNotNull(resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values))
        try {
            check(resolver.openOutputStream(uri)?.use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) } == true)
            check(resolver.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null) == 1)
        } catch (failure: Exception) {
            resolver.delete(uri, null, null)
            throw failure
        }
    }

    private fun toast(activity: Activity, text: String) = Toast.makeText(activity, text, Toast.LENGTH_SHORT).show()
}
