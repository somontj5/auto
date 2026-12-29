package com.macropilotai.autoclicker

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.Point
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.view.Display
import kotlin.math.max
import kotlin.math.min

/** Keeps the latest screen picture, at most 720 px on the short side. */
class CaptureService : Service() {
    companion object {
        @Volatile
        var instance: CaptureService? = null

        fun screenSize(context: Context): Point {
            val p = Point()
            // The display itself, so the orientation is the current one even for a background context.
            @Suppress("DEPRECATION")
            (context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager)
                .getDisplay(Display.DEFAULT_DISPLAY).getRealSize(p)
            return p
        }
    }

    private val thread = HandlerThread("capture").apply { start() }
    private var projection: MediaProjection? = null
    private var display: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var held: Image? = null
    private var cached: Bitmap? = null
    private var screen = Point()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val notification = notification()
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(1, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(1, notification)
        }
        @Suppress("DEPRECATION")
        val data = intent?.getParcelableExtra<Intent>("data")
        if (data == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        release()
        val manager = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        projection = manager.getMediaProjection(intent.getIntExtra("code", Activity.RESULT_CANCELED), data)
        projection?.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                stopSelf()
            }
        }, Handler(thread.looper))
        synchronized(this) { open() }
        instance = this
        return START_NOT_STICKY
    }

    private fun notification(): Notification {
        val builder = if (Build.VERSION.SDK_INT >= 26) {
            (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).createNotificationChannel(
                NotificationChannel("capture", "Захват экрана", NotificationManager.IMPORTANCE_LOW)
            )
            Notification.Builder(this, "capture")
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder.setContentTitle("MacroPilot AI видит экран").setSmallIcon(R.drawable.app_icon).build()
    }

    private fun open() {
        screen = screenSize(this)
        val scale = min(1.0, 720.0 / min(screen.x, screen.y))
        val w = max(1, (screen.x * scale).toInt())
        val h = max(1, (screen.y * scale).toInt())
        val next = ImageReader.newInstance(w, h, PixelFormat.RGBA_8888, 3)
        next.setOnImageAvailableListener({ r ->
            synchronized(this) {
                val image = runCatching { r.acquireLatestImage() }.getOrNull() ?: return@synchronized
                held?.close()
                held = image
            }
        }, Handler(thread.looper))
        val old = reader
        reader = next
        held?.close()
        held = null
        cached = null
        val current = display
        if (current == null) {
            display = projection?.createVirtualDisplay(
                "macro", w, h, resources.displayMetrics.densityDpi,
                DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, next.surface, null, null
            )
        } else {
            current.resize(w, h, resources.displayMetrics.densityDpi)
            current.surface = next.surface
        }
        old?.close()
    }

    @Synchronized
    fun frame(): Bitmap? {
        if (screenSize(this) != screen) open()
        val image = held ?: return cached
        val plane = image.planes[0]
        val full = Bitmap.createBitmap(plane.rowStride / plane.pixelStride, image.height, Bitmap.Config.ARGB_8888)
        full.copyPixelsFromBuffer(plane.buffer)
        cached = if (full.width == image.width) full else Bitmap.createBitmap(full, 0, 0, image.width, image.height)
        image.close()
        held = null
        return cached
    }

    @Synchronized
    private fun release() {
        display?.release()
        display = null
        held?.close()
        held = null
        cached = null
        reader?.close()
        reader = null
        val old = projection
        projection = null
        old?.stop()
    }

    override fun onDestroy() {
        instance = null
        release()
        thread.quitSafely()
        super.onDestroy()
    }
}
