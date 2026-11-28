package com.teamily.mcautoclicker

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.os.Build
import android.os.IBinder
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.hypot

/**
 * Держит плавающий кружок поверх игры и запускает цикл нажатий.
 *
 * УСТРОЙСТВО — два окна:
 *  1) [RingView]  — сам кружок. Всегда FLAG_NOT_TOUCHABLE, то есть касания сквозь
 *     него проходят в игру. Именно в его центр уходят синтетические тапы.
 *  2) [GripView]  — маленькая «лапка» на краю кружка. Только она ловит палец:
 *     её таскают и на ней зажимают. Флаги у неё никогда не меняются, поэтому
 *     Android не присылает ACTION_CANCEL и отпускание ловится честно.
 *
 * Точка клика берётся через getLocationOnScreen — она верна и при повороте
 * экрана, и с вырезом, и со статус-баром.
 */
class OverlayService : Service() {

    private lateinit var wm: WindowManager
    private var ringView: RingView? = null
    private var ringParams: WindowManager.LayoutParams? = null
    private var gripView: GripView? = null
    private var gripParams: WindowManager.LayoutParams? = null

    private var clickJob: Job? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var clicking = false
    private var dragging = false
    private var downRawX = 0f
    private var downRawY = 0f
    private var startX = 0
    private var startY = 0
    private var holdRunnable: Runnable? = null

    /** Точка клика в экранных координатах. */
    private var clickX = 0f
    private var clickY = 0f

    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == null) return@OnSharedPreferenceChangeListener
        when (key) {
            Prefs.KEY_CPS, Prefs.KEY_TAP_MS, Prefs.KEY_HOLD_MODE -> ringView?.invalidate()
            Prefs.KEY_SIZE, Prefs.KEY_ALPHA -> applySizeAndAlpha()
        }
    }

    override fun onCreate() {
        super.onCreate()
        wm = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        Prefs.raw(this).registerOnSharedPreferenceChangeListener(prefsListener)
        startForegroundSafely()
        addWindows()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            Prefs.setOverlayEnabled(this, false)
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    /**
     * Поворот экрана и смена размера окна (складные телефоны, разделённый экран).
     * Раньше координаты оставались прежними, и после поворота тапы уходили
     * в старое место — теперь кружок прижимается к экрану, а точка пересчитывается.
     */
    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        ringView?.post {
            clampToScreen()
            updateClickPoint()
        }
    }

    override fun onDestroy() {
        stopClicking()
        holdRunnable?.let { gripView?.removeCallbacks(it) }
        holdRunnable = null
        ringView?.let { runCatching { wm.removeView(it) } }
        gripView?.let { runCatching { wm.removeView(it) } }
        ringView = null
        gripView = null
        ringParams = null
        gripParams = null
        Prefs.raw(this).unregisterOnSharedPreferenceChangeListener(prefsListener)
        scope.cancel()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- окна

    private fun sizePx(): Int = (Prefs.sizeDp(this) * resources.displayMetrics.density).toInt()

    private fun gripSizePx(): Int = (GRIP_DP * resources.displayMetrics.density).toInt()

    private fun addWindows() {
        val size = sizePx()
        val grip = gripSizePx()
        val metrics = resources.displayMetrics

        val defaultX = 24
        val defaultY = (metrics.heightPixels / 3).coerceAtLeast(defaultX)
        val sx = Prefs.posX(this).let { if (it >= 0) it else defaultX }
        val sy = Prefs.posY(this).let { if (it >= 0) it else defaultY }

        // --- кружок: только рисует, касания не ловит ---
        val ring = RingView(this)
        val rlp = WindowManager.LayoutParams(
            size,
            size,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = sx
            y = sy
        }
        ring.alpha = Prefs.alphaPercent(this) / 100f
        ringView = ring
        ringParams = rlp
        runCatching { wm.addView(ring, rlp) }

        // --- лапка: единственное, что ловит палец ---
        val g = GripView(this)
        val glp = WindowManager.LayoutParams(
            grip,
            grip,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = sx + size - grip / 2
            y = sy + size - grip / 2
        }
        g.alpha = Prefs.alphaPercent(this) / 100f
        gripView = g
        gripParams = glp
        runCatching { wm.addView(g, glp) }

        ring.post {
            clampToScreen()
            updateClickPoint()
        }
    }

    private fun overlayType(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else
            @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE

    /** Не даём кружку уехать за пределы экрана после поворота. */
    private fun clampToScreen() {
        val rlp = ringParams ?: return
        val glp = gripParams ?: return
        val ring = ringView ?: return
        val grip = gripView ?: return

        val d = resources.displayMetrics
        val maxX = (d.widthPixels - rlp.width).coerceAtLeast(0)
        val maxY = (d.heightPixels - rlp.height).coerceAtLeast(0)
        rlp.x = rlp.x.coerceIn(0, maxX)
        rlp.y = rlp.y.coerceIn(0, maxY)
        glp.x = rlp.x + rlp.width - glp.width / 2
        glp.y = rlp.y + rlp.height - glp.height / 2

        runCatching { wm.updateViewLayout(ring, rlp) }
        runCatching { wm.updateViewLayout(grip, glp) }
        Prefs.setPos(this, rlp.x, rlp.y)
    }

    private fun applySizeAndAlpha() {
        val ring = ringView ?: return
        val rlp = ringParams ?: return
        val grip = gripView ?: return
        val glp = gripParams ?: return

        val size = sizePx()
        val gs = gripSizePx()
        val alpha = Prefs.alphaPercent(this) / 100f

        rlp.width = size
        rlp.height = size
        ring.alpha = alpha
        runCatching { wm.updateViewLayout(ring, rlp) }

        glp.width = gs
        glp.height = gs
        glp.x = rlp.x + size - gs / 2
        glp.y = rlp.y + size - gs / 2
        grip.alpha = alpha
        runCatching { wm.updateViewLayout(grip, glp) }

        ring.invalidate()
        ring.post { updateClickPoint() }
    }

    /** Точка клика — центр кружка по РЕАЛЬНОМУ положению на экране. */
    private fun updateClickPoint() {
        val ring = ringView ?: return
        if (ring.width == 0 || ring.height == 0) return
        val loc = IntArray(2)
        ring.getLocationOnScreen(loc)
        clickX = loc[0] + ring.width / 2f
        clickY = loc[1] + ring.height / 2f
    }

    // ------------------------------------------------------------- касания

    private fun onDown(rawX: Float, rawY: Float) {
        val glp = gripParams ?: return
        downRawX = rawX
        downRawY = rawY
        startX = glp.x
        startY = glp.y
        dragging = false

        // В режиме «по нажатию» клики включаются одиночным тапом по лапке,
        // а не удержанием: физический палец на экране отменяет синтетические жесты.
        if (Prefs.toggleMode(this)) return

        val r = Runnable { if (!dragging) startClicking() }
        holdRunnable = r
        gripView?.postDelayed(r, HOLD_DELAY_MS)
    }

    private fun onMove(rawX: Float, rawY: Float) {
        val glp = gripParams ?: return
        val rlp = ringParams ?: return
        val grip = gripView ?: return
        val ring = ringView ?: return

        val dx = rawX - downRawX
        val dy = rawY - downRawY
        if (!dragging && hypot(dx, dy) > touchSlop()) {
            dragging = true
            holdRunnable?.let { grip.removeCallbacks(it) }
            holdRunnable = null
        }
        if (!dragging) return

        glp.x = startX + dx.toInt()
        glp.y = startY + dy.toInt()
        // Кружок держим так, чтобы лапка осталась на его правом нижнем краю.
        rlp.x = glp.x - rlp.width + glp.width / 2
        rlp.y = glp.y - rlp.height + glp.height / 2
        runCatching { wm.updateViewLayout(grip, glp) }
        runCatching { wm.updateViewLayout(ring, rlp) }
        // Пока тянут — точка клика едет за кружком, клики не прерываются.
        updateClickPoint()
    }

    private fun onUp() {
        holdRunnable?.let { gripView?.removeCallbacks(it) }
        holdRunnable = null

        if (Prefs.toggleMode(this)) {
            if (!dragging) {
                if (clicking) stopClicking() else startClicking()
            } else {
                savePosition()
            }
            dragging = false
            return
        }

        if (clicking) {
            stopClicking()
        } else if (dragging) {
            savePosition()
        }
        dragging = false
    }

    /** Жест прервала система — клики НЕ останавливаем, иначе цикл умирает зря. */
    private fun onCancel() {
        holdRunnable?.let { gripView?.removeCallbacks(it) }
        holdRunnable = null
        if (dragging) savePosition()
        dragging = false
    }

    private fun savePosition() {
        val rlp = ringParams ?: return
        clampToScreen()
        Prefs.setPos(this, rlp.x, rlp.y)
    }

    private fun touchSlop(): Float = 12f * resources.displayMetrics.density

    // -------------------------------------------------------------- клики

    private fun startClicking() {
        if (clicking) return
        val svc = AutoClickAccessibilityService.instance
        if (svc == null || !AutoClickAccessibilityService.connected) {
            AutoClickAccessibilityService.lastError =
                "Служба спец. возможностей не подключена — включите её в настройках"
            Log.w(TAG, "startClicking: accessibility service not ready")
            return
        }

        updateClickPoint()
        clicking = true
        ringView?.invalidate()

        val hold = Prefs.holdMode(this)

        clickJob = scope.launch {
            if (hold) {
                // Один длинный жест: Minecraft считает его непрерывным ударом.
                // Куски по 5 с — короче лимита системы в 60 с, и позиция
                // успевает обновиться, если кружок переехал.
                while (isActive) {
                    // pressAndHoldAwait сам ждёт окончания жеста — отдельная пауза не нужна.
                    svc.pressAndHoldAwait(clickX, clickY, HOLD_CHUNK_MS)
                }
            } else {
                while (isActive) {
                    val tapMs = Prefs.tapMs(this@OverlayService).toLong()
                    val cps = Prefs.cps(this@OverlayService).coerceAtLeast(1)
                    val period = 1000L / cps

                    // Ждём завершения жеста: иначе следующий тап накладывается
                    // на предыдущий и система отменяет его.
                    val started = System.nanoTime()
                    svc.tapAwait(clickX, clickY, tapMs)

                    val spent = (System.nanoTime() - started) / 1_000_000L
                    // Пауза = период минус длительность тапа, чтобы CPS был реальным.
                    delay((period - spent).coerceAtLeast(MIN_GAP_MS))
                }
            }
        }
    }

    private fun stopClicking() {
        clickJob?.cancel()
        clickJob = null
        if (clicking) {
            clicking = false
            ringView?.invalidate()
        }
    }

    // ------------------------------------------------------- уведомление

    private fun startForegroundSafely() {
        val channelId = CHANNEL_ID
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(channelId) == null) {
                nm.createNotificationChannel(
                    NotificationChannel(
                        channelId,
                        "Плавающий кружок",
                        NotificationManager.IMPORTANCE_LOW
                    ).apply {
                        description = "Держит автокликер запущенным"
                        setShowBadge(false)
                    }
                )
            }
        }

        val openIntent = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this,
            1,
            Intent(this, OverlayService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            Notification.Builder(this, channelId)
        else
            @Suppress("DEPRECATION") Notification.Builder(this)

        val notification: Notification = builder
            .setContentTitle("Автокликер MC работает")
            .setContentText("Кружок на экране. Нажмите, чтобы открыть настройки.")
            .setSmallIcon(R.drawable.ic_stat_click)
            .setOngoing(true)
            .setContentIntent(openIntent)
            .addAction(0, "Выключить", stopIntent)
            .build()

        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(
                NOTIF_ID,
                notification,
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE
            )
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    // ------------------------------------------------------------- вьюхи

    /** Кружок. Касания не ловит вообще — только рисует. */
    private inner class RingView(ctx: Context) : View(ctx) {
        private val painter = RingPainter()

        override fun onDraw(canvas: android.graphics.Canvas) {
            painter.draw(canvas, width, height, clicking, Prefs.cps(this@OverlayService))
        }
    }

    /** Лапка на краю кружка. Ловит палец: таскание и зажатие. */
    private inner class GripView(ctx: Context) : View(ctx) {

        private val outer = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            style = android.graphics.Paint.Style.FILL
            color = android.graphics.Color.parseColor("#FF7CFC00")
        }
        private val inner = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            style = android.graphics.Paint.Style.FILL
            color = android.graphics.Color.parseColor("#FF101418")
        }

        override fun onDraw(canvas: android.graphics.Canvas) {
            val cx = width / 2f
            val cy = height / 2f
            val r = minOf(width, height) / 2f
            canvas.drawCircle(cx, cy, r, outer)
            canvas.drawCircle(cx, cy, r * 0.45f, inner)
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    onDown(event.rawX, event.rawY)
                    return true
                }

                MotionEvent.ACTION_MOVE -> {
                    onMove(event.rawX, event.rawY)
                    return true
                }

                MotionEvent.ACTION_UP -> {
                    onUp()
                    performClick()
                    return true
                }

                MotionEvent.ACTION_CANCEL -> {
                    onCancel()
                    return true
                }
            }
            return super.onTouchEvent(event)
        }

        override fun performClick(): Boolean {
            super.performClick()
            return true
        }
    }

    companion object {
        private const val TAG = "McAutoClick"
        const val ACTION_STOP = "com.teamily.mcautoclicker.STOP_OVERLAY"

        private const val CHANNEL_ID = "overlay_channel"
        private const val NOTIF_ID = 42

        /** Сколько держать лапку до старта кликов в режиме удержания. */
        private const val HOLD_DELAY_MS = 150L

        /** Длина одного длинного жеста в режиме «удержание». */
        private const val HOLD_CHUNK_MS = 5_000L

        /** Минимальный зазор между тапами. */
        private const val MIN_GAP_MS = 5L

        private const val GRIP_DP = 34

        fun start(ctx: Context) {
            val i = Intent(ctx, OverlayService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) ctx.startForegroundService(i)
            else ctx.startService(i)
        }

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, OverlayService::class.java))
        }
    }
}
