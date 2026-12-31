package ir.persianassistant

import android.app.*
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.IBinder
import android.os.Handler
import android.os.Looper

class ScreenService : Service() {
    companion object { @Volatile var frame: Bitmap? = null }
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    override fun onBind(intent: Intent?): IBinder? = null
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent == null || projection != null) return START_NOT_STICKY
        try {
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel("screen", "نمایش صفحه", NotificationManager.IMPORTANCE_LOW))
            val n = Notification.Builder(this, "screen").setContentTitle("نمایش صفحه فعال است").setSmallIcon(android.R.drawable.ic_menu_view).setOngoing(true).build()
            startForeground(31, n)
            @Suppress("DEPRECATION")
            val data = intent.getParcelableExtra<Intent>("data") ?: run { stopSelf(); return START_NOT_STICKY }
            projection = getSystemService(MediaProjectionManager::class.java).getMediaProjection(Activity.RESULT_OK, data)
            projection?.registerCallback(object : MediaProjection.Callback() {
                override fun onStop() { release(); stopSelf() }
            }, Handler(Looper.getMainLooper()))
            val dm = resources.displayMetrics
            val w = dm.widthPixels.coerceAtLeast(1); val h = dm.heightPixels.coerceAtLeast(1)
            reader = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 2)
            reader?.setOnImageAvailableListener({ r ->
                val image = r.acquireLatestImage()
                if (image != null) {
                    try {
                        val plane = image.planes[0]
                        val stride = plane.rowStride
                        val padded = Bitmap.createBitmap(stride / plane.pixelStride, h, Bitmap.Config.ARGB_8888)
                        padded.copyPixelsFromBuffer(plane.buffer)
                        frame = Bitmap.createBitmap(padded, 0, 0, w, h)
                        padded.recycle()
                    } finally { image.close() }
                }
            }, Handler(Looper.getMainLooper()))
            display = projection?.createVirtualDisplay("PersianAssistant", w, h, dm.densityDpi, DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, reader?.surface, null, null)
        } catch (_: Exception) { release(); stopSelf() }
        return START_NOT_STICKY
    }
    private fun release() {
        display?.release(); display = null
        reader?.close(); reader = null
        val p = projection; projection = null; p?.stop()
        frame = null
    }
    override fun onDestroy() { release(); super.onDestroy() }
}