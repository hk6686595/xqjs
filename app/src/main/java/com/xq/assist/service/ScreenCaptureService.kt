package com.xq.assist.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.SystemClock
import android.util.Log
import com.xq.assist.R

/**
 * 用 MediaProjection 常驻抓屏。
 *
 * Android 14 起要求：先 `startForeground(..., FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)`，
 * 再 `getMediaProjection` 并注册 Callback，最后才能 `createVirtualDisplay`。
 * 本项目只按需 `acquireLatestImage()`，不做持续解码。
 */
class ScreenCaptureService : Service() {

    companion object {
        private const val TAG = "XqCapture"
        private const val CHANNEL_ID = "xq_capture"
        private const val NOTIFICATION_ID = 41

        const val ACTION_START = "com.xq.assist.START_CAPTURE"
        const val ACTION_STOP = "com.xq.assist.STOP_CAPTURE"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_DATA = "projection_data"

        /** 默认缓存帧间隔；实时跟随开启时会临时调到 100ms。 */
        const val DEFAULT_FRAME_INTERVAL_MS = 200L

        @Volatile
        var instance: ScreenCaptureService? = null
            private set

        /**
         * 真实屏幕尺寸（含状态栏/导航栏）。
         *
         * `resources.displayMetrics` 在部分机型上不含系统栏，而 MediaProjection
         * 抓到的是整屏；用错了会让悬浮层网格和截图差半颗棋子。
         */
        fun realDisplaySize(context: Context): Pair<Int, Int> {
            val dm = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
            val display = dm.getDisplay(android.view.Display.DEFAULT_DISPLAY)
            if (display == null) {
                val m = context.resources.displayMetrics
                return m.widthPixels to m.heightPixels
            }
            val metrics = android.util.DisplayMetrics()
            @Suppress("DEPRECATION")
            display.getRealMetrics(metrics)
            return metrics.widthPixels to metrics.heightPixels
        }
    }

    private var projection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var thread: HandlerThread? = null
    private var handler: Handler? = null

    /**
     * 最近一帧的缓存。
     *
     * MediaProjection 只在画面变化时产帧：静态画面上 `acquireLatestImage`
     * 会一直返回 null（实测抓帧永远失败）。所以用 OnImageAvailableListener
     * 持续接收并缓存最近一帧，按需拷贝返回。按 200ms 节流，避免动画时
     * 每秒做 60 次 Bitmap 转换。
     */
    private var latestBitmap: Bitmap? = null
    private var lastStoreMs = 0L
    private var frameCount = 0

    /** 已缓存帧的序号，每存下一帧 +1。实时跟随靠它跳过重复帧。 */
    @Volatile
    var frameSerial = 0L
        private set

    /**
     * 缓存帧的最小间隔。
     *
     * 默认 200ms，避免动画时每秒做几十次整屏转换；实时跟随开启时会被调到
     * 100ms，让标注跟随更及时（跟随轮询本身只做像素采样，几毫秒）。
     */
    @Volatile
    var frameIntervalMs = DEFAULT_FRAME_INTERVAL_MS

    /** 当前抓屏分辨率（MediaProjection 帧的像素尺寸）。 */
    @Volatile
    var captureWidth = 0
        private set

    @Volatile
    var captureHeight = 0
        private set

    @Volatile
    var lastError: String? = null
        private set

    private val projectionCallback = object : MediaProjection.Callback() {
        override fun onStop() {
            Log.i(TAG, "MediaProjection stopped by system/user")
            releaseProjection()
            stopSelf()
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                createChannel()
                startForeground(
                    NOTIFICATION_ID,
                    buildNotification(),
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION
                    } else {
                        0
                    },
                )
                val code = intent.getIntExtra(EXTRA_RESULT_CODE, 0)
                @Suppress("DEPRECATION")
                val data = intent.getParcelableExtra<Intent>(EXTRA_DATA)
                if (code != 0 && data != null) {
                    startCapture(code, data)
                } else {
                    lastError = "缺少录屏授权数据"
                    stopSelf()
                }
            }
            ACTION_STOP -> stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun startCapture(resultCode: Int, data: Intent) {
        if (projection != null) return

        val metrics = resources.displayMetrics
        val (realWidth, realHeight) = realDisplaySize(this)
        captureWidth = realWidth
        captureHeight = realHeight

        val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val mp = try {
            mpm.getMediaProjection(resultCode, data)
        } catch (t: Throwable) {
            lastError = "取录屏权限失败：${t.message}"
            stopSelf()
            return
        }
        if (mp == null) {
            lastError = "录屏授权已失效，请重新授权"
            stopSelf()
            return
        }

        val ht = HandlerThread("xq-capture").also { it.start() }
        thread = ht
        handler = Handler(ht.looper)

        mp.registerCallback(projectionCallback, handler)
        projection = mp

        val ir = ImageReader.newInstance(
            captureWidth, captureHeight, PixelFormat.RGBA_8888, 2,
        )
        reader = ir
        ir.setOnImageAvailableListener({ r -> onFrame(r) }, handler)

        virtualDisplay = mp.createVirtualDisplay(
            "xq-capture",
            captureWidth, captureHeight,
            metrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            ir.surface, null, handler,
        )
        instance = this
        lastError = null
        Log.i(TAG, "capture started ${captureWidth}x${captureHeight}")
    }

    /**
     * 抓一帧。必须在后台线程调用（内部最多等待约 1.5 秒）。
     *
     * @return 当前屏幕位图；超时或未授权时返回 null
     */
    fun captureFrame(): Bitmap? {
        if (reader == null) {
            lastError = "抓屏服务未就绪"
            return null
        }
        val deadline = SystemClock.elapsedRealtime() + 1500
        while (SystemClock.elapsedRealtime() < deadline) {
            val copy = synchronized(this) {
                latestBitmap?.copy(Bitmap.Config.ARGB_8888, false)
            }
            if (copy != null) {
                Log.i(TAG, "captureFrame ok frames=$frameCount")
                return copy
            }
            Thread.sleep(20)
        }
        Log.w(TAG, "captureFrame timeout frames=$frameCount")
        lastError = "等待画面超时（屏幕未产生新帧）"
        return null
    }

    /**
     * 在锁内**借用**最近一帧（不复制），供实时跟随做像素采样。
     *
     * 实时跟随每 100ms 就要扫一次 90 格；每次都 [captureFrame] 复制一张
     * 8MB 的 ARGB 图会带来明显的 GC 压力。这里直接借用缓存帧，采样
     * （几毫秒）期间不会被 onFrame 回收。
     *
     * @return (帧序号, block 结果)；还没有任何帧时返回 null
     */
    fun <T> withLatestFrame(block: (Bitmap) -> T): Pair<Long, T>? {
        synchronized(this) {
            val bitmap = latestBitmap ?: return null
            return frameSerial to block(bitmap)
        }
    }

    /** 收到新帧：节流后转成 Bitmap 缓存。 */
    private fun onFrame(ir: ImageReader) {
        val image = try {
            ir.acquireLatestImage()
        } catch (t: Throwable) {
            null
        } ?: return
        try {
            frameCount++
            if (frameCount == 1) Log.i(TAG, "first frame arrived")
            val now = SystemClock.elapsedRealtime()
            if (now - lastStoreMs < frameIntervalMs) return
            lastStoreMs = now
            val converted = imageToBitmap(image) ?: return
            synchronized(this) {
                latestBitmap?.recycle()
                latestBitmap = converted
                frameSerial++
            }
        } finally {
            image.close()
        }
    }

    /**
     * ImageReader 的 RGBA_8888 帧 -> Bitmap。
     *
     * **不能用 `copyPixelsFromBuffer`**：它按 `Bitmap.Config.ARGB_8888` 的
     * 原生内存布局解释输入，而那个布局在 Android（小端）上实际是 `B,G,R,A`；
     * ImageReader 给的却是 `R,G,B,A`。两者直接对接会把**红蓝通道互换**。
     *
     * 后果非常严重且隐蔽：不报错，只是红棋子变成蓝色。实测同一张图
     * 召回从 0.980 掉到 0.576（漏检 39 个），而且「帅/将/仕/士」这类
     * 依赖字色的棋子几乎全被认错 —— 这正是界面里底排标成
     * 「土/帅/相」的原因。
     *
     * 所以这里逐个像素显式取通道，按 `0xAARRGGBB` 组装成 int 再 setPixels，
     * 与设备字节序无关。
     */
    private fun imageToBitmap(image: android.media.Image): Bitmap? {
        return try {
            val plane = image.planes[0]
            val buffer = plane.buffer
            val pixelStride = plane.pixelStride
            val rowStride = plane.rowStride
            val w = captureWidth
            val h = captureHeight

            val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val row = IntArray(w)
            val bytes = ByteArray(rowStride)

            for (y in 0 until h) {
                buffer.position(y * rowStride)
                val toRead = minOf(rowStride, buffer.remaining())
                buffer.get(bytes, 0, toRead)

                var o = 0
                for (x in 0 until w) {
                    if (o + 3 >= bytes.size) break
                    val r = bytes[o].toInt() and 0xFF
                    val g = bytes[o + 1].toInt() and 0xFF
                    val b = bytes[o + 2].toInt() and 0xFF
                    val a = bytes[o + 3].toInt() and 0xFF
                    row[x] = (a shl 24) or (r shl 16) or (g shl 8) or b
                    o += pixelStride
                }
                out.setPixels(row, 0, w, 0, y, w, 1)
            }
            out
        } catch (t: Throwable) {
            lastError = "转换画面失败：${t.message}"
            null
        }
    }

    private fun releaseProjection() {
        reader?.setOnImageAvailableListener(null, null)
        reader?.close()
        reader = null
        virtualDisplay?.release()
        virtualDisplay = null
        projection?.unregisterCallback(projectionCallback)
        projection?.stop()
        projection = null
        thread?.quitSafely()
        thread = null
        handler = null
        synchronized(this) {
            latestBitmap?.recycle()
            latestBitmap = null
        }
        instance = null
    }

    override fun onDestroy() {
        releaseProjection()
        super.onDestroy()
    }

    private fun createChannel() {
        val mgr = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val ch = NotificationChannel(
            CHANNEL_ID, "抓屏服务", NotificationManager.IMPORTANCE_LOW,
        )
        ch.description = "用于读取棋盘画面（仅本机识别，不上传）"
        mgr.createNotificationChannel(ch)
    }

    private fun buildNotification(): Notification {
        val open = android.app.PendingIntent.getActivity(
            this, 0,
            Intent(this, com.xq.assist.ui.MainActivity::class.java),
            android.app.PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.app_name))
            .setContentText("抓屏服务运行中")
            .setSmallIcon(R.mipmap.ic_launcher)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }
}
