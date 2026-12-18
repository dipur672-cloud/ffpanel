package ai.venice.ffpanel

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.app.Activity
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Point
import android.graphics.drawable.GradientDrawable
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.view.accessibility.AccessibilityEvent
import android.widget.Button
import android.widget.CompoundButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.NotificationCompat
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

class Prefs(ctx: Context) {
    private val sp = ctx.getSharedPreferences("ff", Context.MODE_PRIVATE)
    private val h = Handler(Looper.getMainLooper())
    private var dirty = false
    private val flush = Runnable {
        if (dirty) {
            dirty = false
            sp.edit().apply {
                putBoolean("esp", _esp); putBoolean("aim", _aim); putBoolean("trigger", _trigger)
                putInt("fov", _fov); putInt("smooth", _smooth); putInt("sens", _sens)
                putInt("blob", _blob); putInt("fx", _fx); putInt("fy", _fy)
                putInt("frameMs", _frameMs); putInt("holdMs", _holdMs); putInt("cool", _cool)
            }.apply()
        }
    }
    private fun mark() { dirty = true; h.removeCallbacks(flush); h.postDelayed(flush, 400) }

    private var _esp = sp.getBoolean("esp", true)
    private var _aim = sp.getBoolean("aim", false)
    private var _trigger = sp.getBoolean("trigger", false)
    private var _fov = sp.getInt("fov", 230)
    private var _smooth = sp.getInt("smooth", 4)
    private var _sens = sp.getInt("sens", 55)
    private var _blob = sp.getInt("blob", 3)
    private var _fx = sp.getInt("fx", 86)
    private var _fy = sp.getInt("fy", 78)
    private var _frameMs = sp.getInt("frameMs", 90)
    private var _holdMs = sp.getInt("holdMs", 45)
    private var _cool = sp.getInt("cool", 95)

    var esp: Boolean get() = _esp; set(v) { _esp = v; mark() }
    var aim: Boolean get() = _aim; set(v) { _aim = v; mark() }
    var trigger: Boolean get() = _trigger; set(v) { _trigger = v; mark() }
    var fov: Int get() = _fov; set(v) { _fov = v; mark() }
    var smooth: Int get() = _smooth; set(v) { _smooth = v; mark() }
    var sens: Int get() = _sens; set(v) { _sens = v; mark() }
    var minBlob: Int get() = _blob; set(v) { _blob = v; mark() }
    var fireX: Int get() = _fx; set(v) { _fx = v; mark() }
    var fireY: Int get() = _fy; set(v) { _fy = v; mark() }
    var frameMs: Int get() = _frameMs; set(v) { _frameMs = v; mark() }
    var holdMs: Int get() = _holdMs; set(v) { _holdMs = v; mark() }
    var cooldown: Int get() = _cool; set(v) { _cool = v; mark() }
}

object Detector {
    data class Box(var x: Float, var y: Float, var w: Float, var h: Float)
    private const val CELL = 16

    fun detect(pixels: IntArray, w: Int, h: Int, sensitivity: Int, minBlob: Int): List<Box> {
        val cw = w / CELL
        val ch = h / CELL
        if (cw <= 0 || ch <= 0) return emptyList()
        val rMin = 210 - (sensitivity * 11 / 10)
        val ratio = 2.4f - (sensitivity / 100f) * 1.1f
        val grid = IntArray(cw * ch)
        var y = 0
        while (y < h) {
            val row = y * w
            var x = 0
            while (x < w) {
                val c = pixels[row + x]
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                if (r >= rMin && r > g * ratio && r > b * ratio) grid[(y / CELL) * cw + (x / CELL)]++
                x += 2
            }
            y += 2
        }
        val hits = ArrayList<Box>()
        for (cy in 0 until ch) for (cx in 0 until cw)
            if (grid[cy * cw + cx] >= minBlob) hits.add(Box(cx * CELL.toFloat(), cy * CELL.toFloat(), CELL.toFloat(), CELL.toFloat()))
        return merge(hits)
    }

    private fun merge(input: List<Box>): List<Box> {
        val out = ArrayList<Box>()
        for (b in input) {
            var done = false
            for (o in out) {
                if (abs(b.x - o.x) < CELL * 3 && abs(b.y - o.y) < CELL * 3) {
                    val nx = minOf(o.x, b.x); val ny = minOf(o.y, b.y)
                    val ex = maxOf(o.x + o.w, b.x + b.w); val ey = maxOf(o.y + o.h, b.y + b.h)
                    o.x = nx; o.y = ny; o.w = ex - nx; o.h = ey - ny
                    done = true; break
                }
            }
            if (!done) out.add(b)
        }
        return out
    }
}

class AutoTouchService : AccessibilityService() {
    companion object {
        @Volatile private var ref: AutoTouchService? = null
        fun alive(): Boolean = ref != null
        fun instanceOrNull(): AutoTouchService? = ref
    }

    override fun onServiceConnected() { ref = this }

    fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, ms: Long) = guard {
        val p = Path().apply { moveTo(x1, y1); lineTo(x2, y2) }
        dispatchGesture(GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(p, 0, ms.coerceIn(20L, 120L)))
            .build(), null, null)
    }

    fun hold(x: Float, y: Float, ms: Long) = guard {
        val p = Path().apply { moveTo(x, y); lineTo(x + 1f, y) }
        dispatchGesture(GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(p, 0, ms.coerceIn(30L, 400L)))
            .build(), null, null)
    }

    private inline fun guard(block: () -> Unit) { try { block() } catch (_: Throwable) {} }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {}
    override fun onInterrupt() {}
    override fun onUnbind(intent: Intent?): Boolean { ref = null; return super.onUnbind(intent) }
    override fun onDestroy() { ref = null; super.onDestroy() }
}

class OverlayService : Service() {
    companion object {
        const val ACTION_STOP = "ai.venice.ffpanel.STOP"
        const val ACTION_TOGGLE_AIM = "ai.venice.ffpanel.TOGGLE_AIM"
        const val EXTRA_CODE = "code"
        const val EXTRA_DATA = "data"
        private const val CH = "ff"
        private const val NID = 1
        private const val STICKY_MS = 350L
    }

    private lateinit var wm: WindowManager
    private lateinit var prefs: Prefs
    private lateinit var thread: HandlerThread
    private lateinit var cap: Handler
    private val ui = Handler(Looper.getMainLooper())

    private var proj: MediaProjection? = null
    private var vd: VirtualDisplay? = null
    private var reader: ImageReader? = null
    private var espView: View? = null
    private var panel: View? = null
    private var fab: View? = null
    private val switches = HashMap<String, CompoundButton>()

    @Volatile private var snapshot: List<Detector.Box> = emptyList()
    private var sticky: Detector.Box? = null
    private var stickyAt = 0L
    private var sw = 0
    private var sh = 0
    private val scale = 3
    private var cw = 0
    private var ch = 0
    private var lastFrame = 0L
    private var lastGesture = 0L
    private var lastTrigger = 0L

    override fun onBind(i: Intent?) = null

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(WindowManager::class.java)
        prefs = Prefs(this)
        thread = HandlerThread("ffcap").also { it.start() }
        cap = Handler(thread.looper)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> { stopSelf(); return START_NOT_STICKY }
            ACTION_TOGGLE_AIM -> {
                prefs.aim = !prefs.aim
                ui.post { switches["aim"]?.isChecked = prefs.aim }
                return START_STICKY
            }
        }
        foreground(if (proj == null) "Waiting for capture" else "Overlay active")
        if (proj == null) {
            val code = intent?.getIntExtra(EXTRA_CODE, -1) ?: -1
            val data = if (Build.VERSION.SDK_INT >= 33)
                intent?.getParcelableExtra(EXTRA_DATA, Intent::class.java)
            else @Suppress("DEPRECATION") intent?.getParcelableExtra(EXTRA_DATA)
            if (code != -1 && data != null) startCapture(code, data)
            else { foreground("Capture lost - reopen FF Panel"); return START_NOT_STICKY }
        }
        return START_STICKY
    }

    private fun foreground(text: String) {
        val nm = getSystemService(NotificationManager::class.java)
        if (nm.getNotificationChannel(CH) == null)
            nm.createNotificationChannel(NotificationChannel(CH, "FF Panel", NotificationManager.IMPORTANCE_LOW))
        val stopPi = PendingIntent.getService(this, 0,
            Intent(this, OverlayService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val aimPi = PendingIntent.getService(this, 1,
            Intent(this, OverlayService::class.java).setAction(ACTION_TOGGLE_AIM),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val n = NotificationCompat.Builder(this, CH)
            .setSmallIcon(android.R.drawable.ic_menu_view)
            .setContentTitle("FF Panel").setContentText(text).setOngoing(true)
            .addAction(0, "Aim", aimPi).addAction(0, "Stop", stopPi).build()
        if (Build.VERSION.SDK_INT >= 29)
            startForeground(NID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        else startForeground(NID, n)
    }

    private fun screenSize(): Point =
        if (Build.VERSION.SDK_INT >= 30) {
            val b = wm.currentWindowMetrics.bounds
            Point(b.width(), b.height())
        } else {
            val dm = resources.displayMetrics
            Point(dm.widthPixels, dm.heightPixels)
        }

    private fun startCapture(code: Int, data: Intent) {
        val size = screenSize()
        sw = size.x; sh = size.y
        cw = sw / scale; ch = sh / scale
        if (cw < 32 || ch < 32) { foreground("Screen too small"); stopSelf(); return }
        val mpm = getSystemService(MediaProjectionManager::class.java)
        val p = try { mpm.getMediaProjection(code, data) } catch (_: Throwable) { null }
            ?: run { foreground("Projection denied"); stopSelf(); return }
        proj = p
        p.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() { stopSelf() }
        }, ui)
        addEsp(); addFab(); addPanel()
        val r = ImageReader.newInstance(cw, ch, PixelFormat.RGBA_8888, 3)
        reader = r
        r.setOnImageAvailableListener({ rd -> onFrame(rd) }, cap)
        vd = p.createVirtualDisplay("ffcap", cw, ch, resources.displayMetrics.densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR, r.surface, null, null)
    }

    private fun onFrame(rd: ImageReader) {
        val now = SystemClock.uptimeMillis()
        if (now - lastFrame < prefs.frameMs) { rd.acquireLatestImage()?.close(); return }
        val img = try { rd.acquireLatestImage() } catch (_: Throwable) { null } ?: return
        lastFrame = now
        try {
            val w = img.width; val h = img.height
            val plane = img.planes[0]
            val buf = plane.buffer
            val rs = plane.rowStride
            val ps = plane.pixelStride
            val row = ByteArray(rs)
            val px = IntArray(w * h)
            for (y in 0 until h) {
                val off = y * rs
                if (off >= buf.capacity()) break
                buf.position(off)
                val n = minOf(rs, buf.remaining())
                buf.get(row, 0, n)
                for (x in 0 until w) {
                    val o = x * ps
                    if (o + 2 < n) {
                        val r = row[o].toInt() and 0xFF
                        val g = row[o + 1].toInt() and 0xFF
                        val b = row[o + 2].toInt() and 0xFF
                        px[y * w + x] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                    }
                }
            }
            val found = Detector.detect(px, w, h, prefs.sens, prefs.minBlob)
            snapshot = found
            espView?.postInvalidate()
            act(found)
        } catch (_: Throwable) {
        } finally { try { img.close() } catch (_: Throwable) {} }
    }

    private fun act(found: List<Detector.Box>) {
        if (!prefs.aim && !prefs.trigger) return
        val cx = cw / 2f
        val cy = ch / 2f
        val fov = prefs.fov.toFloat() / scale
        val now = SystemClock.uptimeMillis()
        val lock = sticky
        val target = when {
            lock != null && now - stickyAt < STICKY_MS && found.any { hypot(it.x - lock.x, it.y - lock.y) < 40f } -> lock
            else -> found.filter { hypot(it.x - cx, it.y - cy) <= fov }
                .minByOrNull { hypot(it.x - cx, it.y - cy) }?.also { sticky = it; stickyAt = now }
        } ?: return
        val dist = hypot(target.x - cx, target.y - cy)
        val svc = AutoTouchService.instanceOrNull() ?: return
        if (prefs.aim && dist > 5f && dist <= fov && now - lastGesture > prefs.cooldown) {
            lastGesture = now
            val k = 1f / prefs.smooth.coerceAtLeast(1)
            svc.swipe(cx * scale, cy * scale,
                (cx + (target.x - cx) * k) * scale,
                (cy + (target.y - cy) * k - 12f) * scale, prefs.holdMs.toLong())
        }
        if (prefs.trigger && dist < 14f && now - lastTrigger > prefs.cooldown) {
            lastTrigger = now
            svc.hold(sw * prefs.fireX / 100f, sh * prefs.fireY / 100f, prefs.holdMs.toLong() * 2)
        }
    }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).roundToInt()

    private fun base(touch: Boolean) = WindowManager.LayoutParams(
        WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            (if (touch) 0 else WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE),
        PixelFormat.TRANSLUCENT
    ).apply {
        gravity = Gravity.TOP or Gravity.START
        if (Build.VERSION.SDK_INT >= 28)
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
    }

    private fun addEsp() {
        val v = object : View(this) {
            private val p = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
            override fun onDraw(c: Canvas) {
                val list = snapshot
                val cx = width / 2f
                val cy = height / 2f
                p.strokeWidth = 2f
                p.color = Color.CYAN
                c.drawCircle(cx, cy, prefs.fov.toFloat(), p)
                for (b in list) {
                    val x = b.x * scale; val y = b.y * scale
                    val w = b.w * scale; val h = b.h * scale
                    p.strokeWidth = 2f; p.color = Color.GREEN
                    c.drawRect(x - w / 2, y - h / 2, x + w / 2, y + h / 2, p)
                    p.strokeWidth = 1f
                    c.drawLine(cx, height - 20f, x, y, p)
                }
            }
        }
        espView = v
        wm.addView(v, base(false))
    }

    private fun addFab() {
        val b = TextView(this).apply {
            text = "FF"; setTextColor(Color.WHITE); textSize = 11f
            gravity = Gravity.CENTER
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(0xE6101014.toInt()); setStroke(dp(2), 0xFFFF2D55.toInt())
            }
            alpha = 0.5f
        }
        val lp = WindowManager.LayoutParams(dp(48), dp(48),
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT).apply { gravity = Gravity.TOP or Gravity.START; x = dp(12); y = dp(160) }
        b.setOnTouchListener(object : View.OnTouchListener {
            var dx = 0f; var dy = 0f; var moved = false
            override fun onTouch(v: View, e: MotionEvent): Boolean {
                val cur = fab?.layoutParams as? WindowManager.LayoutParams ?: return false
                when (e.action) {
                    MotionEvent.ACTION_DOWN -> { dx = e.rawX - cur.x; dy = e.rawY - cur.y; moved = false; return true }
                    MotionEvent.ACTION_MOVE -> {
                        if (hypot(e.rawX - dx - cur.x, e.rawY - dy - cur.y) > dp(6)) moved = true
                        cur.x = (e.rawX - dx).toInt(); cur.y = (e.rawY - dy).toInt()
                        fab?.let { wm.updateViewLayout(it, cur) }
                        return true
                    }
                    MotionEvent.ACTION_UP -> {
                        if (!moved) {
                            prefs.aim = !prefs.aim
                            switches["aim"]?.isChecked = prefs.aim
                            b.alpha = if (prefs.aim) 1f else 0.5f
                        }
                        return true
                    }
                }
                return false
            }
        })
        fab = b
        wm.addView(b, lp)
    }

    private fun addPanel() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = dp(14).toFloat()
                setColor(0xF2101014.toInt()); setStroke(dp(1), 0x55FF2D55.toInt())
            }
        }
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(dp(12), dp(8), dp(8), dp(8))
            gravity = Gravity.CENTER_VERTICAL
        }
        val title = TextView(this).apply {
            text = "FF PANEL"; setTextColor(0xFFFF2D55.toInt()); textSize = 13f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        }
        val collapse = TextView(this).apply { text = "-"; setTextColor(0xFF8A8AA0.toInt()); textSize = 16f; setPadding(dp(12), 0, dp(12), 0) }
        val close = TextView(this).apply { text = "X"; setTextColor(0xFF8A8AA0.toInt()); textSize = 13f; setPadding(dp(8), 0, dp(4), 0) }
        header.addView(title, LinearLayout.LayoutParams(0, -2, 1f))
        header.addView(collapse); header.addView(close)
        root.addView(header)

        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(dp(12), 0, dp(12), dp(12)) }
        val scroll = ScrollView(this).apply { addView(body) }
        root.addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))

        fun section(t: String) { body.addView(TextView(this).apply {
            text = t; setTextColor(0xFFFF2D55.toInt()); textSize = 9f
            setTypeface(typeface, android.graphics.Typeface.BOLD); setPadding(0, dp(10), 0, dp(2))
        }) }

        fun toggle(key: String, label: String, get: () -> Boolean, set: (Boolean) -> Unit) {
            val s = Switch(this).apply {
                text = label; setTextColor(Color.WHITE); textSize = 12f; isChecked = get()
                setOnCheckedChangeListener { _, v -> set(v) }
            }
            switches[key] = s
            body.addView(s)
        }

        fun slider(label: String, max: Int, get: () -> Int, set: (Int) -> Unit) {
            val tv = TextView(this).apply { text = "$label: ${get()}"; setTextColor(0xFF8A8AA0.toInt()); textSize = 10f }
            body.addView(tv)
            body.addView(SeekBar(this).apply {
                this.max = max; progress = get()
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(s: SeekBar?, p: Int, u: Boolean) { tv.text = "$label: $p"; set(p) }
                    override fun onStartTrackingTouch(s: SeekBar?) {}
                    override fun onStopTrackingTouch(s: SeekBar?) {}
                })
            })
        }

        section("TOGGLES")
        toggle("esp", "ESP", { prefs.esp }) { prefs.esp = it }
        toggle("aim", "AIMBOT", { prefs.aim }) { prefs.aim = it; fab?.alpha = if (it) 1f else 0.5f }
        toggle("trigger", "TRIGGERBOT", { prefs.trigger }) { prefs.trigger = it }
        section("AIM")
        slider("FOV", 600, { prefs.fov }) { prefs.fov = it }
        slider("Smooth", 12, { prefs.smooth }) { prefs.smooth = it }
        slider("Cooldown ms", 250, { prefs.cooldown }) { prefs.cooldown = it }
        slider("Gesture ms", 120, { prefs.holdMs }) { prefs.holdMs = it }
        section("DETECTION")
        slider("Red sensitivity", 100, { prefs.sens }) { prefs.sens = it }
        slider("Min blob", 20, { prefs.minBlob }) { prefs.minBlob = it }
        slider("Frame ms", 250, { prefs.frameMs }) { prefs.frameMs = it }
        section("FIRE BUTTON")
        slider("X %", 100, { prefs.fireX }) { prefs.fireX = it }
        slider("Y %", 100, { prefs.fireY }) { prefs.fireY = it }

        body.addView(Button(this).apply { text = "STOP"; setOnClickListener { stopSelf() } },
            LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })

        collapse.setOnClickListener { scroll.visibility = if (scroll.visibility == View.VISIBLE) View.GONE else View.VISIBLE }
        close.setOnClickListener { stopSelf() }
        header.setOnTouchListener(object : View.OnTouchListener {
            var dx = 0f; var dy = 0f
            override fun onTouch(v: View, e: MotionEvent): Boolean {
                val lp = panel?.layoutParams as? WindowManager.LayoutParams ?: return false
                when (e.action) {
                    MotionEvent.ACTION_DOWN -> { dx = e.rawX - lp.x; dy = e.rawY - lp.y; return true }
                    MotionEvent.ACTION_MOVE -> {
                        lp.x = (e.rawX - dx).toInt(); lp.y = (e.rawY - dy).toInt()
                        panel?.let { wm.updateViewLayout(it, lp) }; return true
                    }
                }
                return false
            }
        })

        val lp = WindowManager.LayoutParams(dp(248), dp(430),
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT).apply {
            gravity = Gravity.TOP or Gravity.START; x = dp(72); y = dp(40)
            if (Build.VERSION.SDK_INT >= 28)
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        panel = root
        wm.addView(root, lp)
    }

    override fun onDestroy() {
        for (v in listOf(espView, panel, fab)) { try { v?.let { wm.removeView(it) } } catch (_: Throwable) {} }
        espView = null; panel = null; fab = null
        try { reader?.close() } catch (_: Throwable) {}
        try { vd?.release() } catch (_: Throwable) {}
        try { proj?.stop() } catch (_: Throwable) {}
        proj = null
        thread.quitSafely()
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }
}

class MainActivity : AppCompatActivity() {
    private lateinit var status: TextView

    private val capture = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { r ->
        if (r.resultCode == Activity.RESULT_OK && r.data != null) {
            startForegroundService(Intent(this, OverlayService::class.java)
                .putExtra(OverlayService.EXTRA_CODE, r.resultCode)
                .putExtra(OverlayService.EXTRA_DATA, r.data))
            status.text = "Running. Switch to Free Fire."
            finish()
        } else status.text = "Denied. Press Start again."
    }

    override fun onCreate(s: Bundle?) {
        super.onCreate(s)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(70, 110, 70, 60)
            setBackgroundColor(0xFF101014.toInt())
        }
        root.addView(TextView(this).apply { text = "FF PANEL - SETUP"; textSize = 22f; setTextColor(0xFFFF2D55.toInt()) })
        status = TextView(this).apply { setTextColor(0xFF00E5FF.toInt()); setPadding(0, 26, 0, 26); textSize = 13f }
        root.addView(status)

        fun btn(t: String, a: () -> Unit) = Button(this).apply { text = t; setOnClickListener { a() } }

        root.addView(btn("1. Allow display over apps") {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
        })
        root.addView(btn("2. Enable accessibility service") { startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) })
        root.addView(btn("3. Start panel") {
            if (!Settings.canDrawOverlays(this)) { status.text = "Overlay permission missing."; return@btn }
            if (!AutoTouchService.alive()) { status.text = "Accessibility service not enabled."; return@btn }
            capture.launch(getSystemService(MediaProjectionManager::class.java).createScreenCaptureIntent())
        })
        root.addView(btn("Stop panel") {
            startService(Intent(this, OverlayService::class.java).setAction(OverlayService.ACTION_STOP))
        })
        setContentView(root)
        if (Build.VERSION.SDK_INT >= 33) requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 1)
    }

    override fun onResume() {
        super.onResume()
        val o = Settings.canDrawOverlays(this)
        val a = AutoTouchService.alive()
        status.text = when {
            !o && !a -> "Overlay + accessibility still needed."
            !o -> "Overlay permission still needed."
            !a -> "Accessibility service still needed."
            else -> "All granted. Press 3."
        }
    }
}
