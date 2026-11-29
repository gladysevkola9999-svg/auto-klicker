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
import kotlinx.coroutines.withContext
import kotlin.math.hypot

/**
 * Плавающий кружок поверх игры.
 *
 * КАК УСТРОЕНО (и почему именно так):
 *
 * Android отдаёт синтетический тап (dispatchGesture) самому верхнему ОКНУ в этой точке.
 * Если наше окно в этой точке «ловит» касания — тап уйдёт в него, а не в игру.
 * Значит точка клика НЕ МОЖЕТ лежать под пальцем и под нашим ловящим окном.
 *
 * Отсюда схема из двух окон:
 *  1) [RingView]  — большой кружок. Всегда FLAG_NOT_TOUCHABLE: только рисует.
 *     Его ЦЕНТР — это и есть точка клика. Тапы уходят в игру, потому что окно не ловит касания.
 *  2) [GripView]  — маленькая «лапка» на краю кружка. Единственное, что ловит палец:
 *     нажал и держишь — идут клики; потянул — кружок переехал.
 *     Она смещена от центра, поэтому не перекрывает точку клика.
 *
 * Клики не рвут управление игрока: в режиме «удержание» идёт ОДИН непрерывный жест
 * (willContinue + continueStroke), новых dispatchGesture нет — значит нет и отмен
 * касаний игрока на кнопках ходьбы/прыжка.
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

    /**
     * Палец «потерялся»: dispatchGesture отменил наше собственное касание,
     * поэтому ACTION_UP уже не придёт. Клики продолжаются, стоп — повторным тапом.
     */
    private var sticky = false
    private var downRawX = 0f
    private var downRawY = 0f
    private var startX = 0
    private var startY = 0
    private var holdRunnable: Runnable? = null

    /** Точка клика в экранных координатах — центр большого кружка. */
    private var clickX = 0f
    private var clickY = 0f

    private val prefsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        if (key == null) return@OnSharedPreferenceChangeListener
        when (key) {
            Prefs.KEY_CPS, Prefs.KEY_TAP_MS, Prefs.KEY_HOLD_MODE -> ringView?.invalidate()
            Prefs.KEY_SIZE, Prefs.KEY_ALPHA -> applySizeAndAlpha()
            Prefs.KEY_INPUT_METHOD, Prefs.KEY_USE_SHIZUKU -> {
                // Способ ввода сменили на экране — останавливаем текущие клики,
                // чтобы они не продолжались старым путём.
                if (clicking) stopClicking()
                ShizukuInput.reset()
                ringView?.invalidate()
            }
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

        // --- большой кружок: только рисует, касания не ловит ---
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
        // ВАЖНО (Android 12+): тап проходит сквозь TYPE_APPLICATION_OVERLAY только если
        // alpha окна <= 0.8. Держим окно не плотнее 0.8, а нужную пользователю
        // прозрачность добираем альфой самой отрисовки.
        ring.alpha = windowAlpha()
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

    /** Максимальная плотность окна, при которой тап ещё проходит в игру (Android 12+). */
    private fun windowAlpha(): Float =
        (Prefs.alphaPercent(this) / 100f).coerceAtMost(MAX_WINDOW_ALPHA)

    /** Дополнительная альфа для отрисовки: компенсирует ограничение окна. */
    private fun paintAlpha(): Float {
        val want = Prefs.alphaPercent(this) / 100f
        val win = windowAlpha()
        return if (win <= 0f) 1f else (want / win).coerceIn(0f, 1f)
    }

    private fun overlayType(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        else
            @Suppress("DEPRECATION") WindowManager.LayoutParams.TYPE_PHONE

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
        ring.alpha = windowAlpha()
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

    /** Точка клика — центр большого кружка по РЕАЛЬНОМУ положению на экране. */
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

        // Если клики «залипли» (система отменила наше касание) — этот тап их выключает.
        if (sticky && clicking) {
            sticky = false
            stopClicking()
            return
        }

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
        rlp.x = glp.x - rlp.width + glp.width / 2
        rlp.y = glp.y - rlp.height + glp.height / 2
        runCatching { wm.updateViewLayout(grip, glp) }
        runCatching { wm.updateViewLayout(ring, rlp) }
        updateClickPoint()
    }

    private fun onUp() {
        holdRunnable?.let { gripView?.removeCallbacks(it) }
        holdRunnable = null
        sticky = false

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

    /**
     * Система отменила наше касание. Так бывает, когда стартует синтетический жест:
     * dispatchGesture гасит ВСЕ касания на экране, включая палец на лапке.
     * Клики НЕ останавливаем (иначе кнопка «умирала» бы сразу), а помечаем sticky:
     * следующий тап по лапке выключит клики.
     */
    private fun onCancel() {
        holdRunnable?.let { gripView?.removeCallbacks(it) }
        holdRunnable = null
        if (dragging) savePosition()
        dragging = false
        if (clicking) {
            sticky = true
            ringView?.invalidate()
        }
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

        // Способ ввода берём из настроек — тот, который пользователь выбрал на экране.
        // ShizukuInput.method() сам решает: Shizuku (binder/shell) или спец. возможности.
        val method = ShizukuInput.method(this)

        if (method == ShizukuInput.Method.NONE) {
            // НЕ откатываемся молча на другой способ: показываем точную причину.
            val why = ShizukuInput.reason(this)
                ?: "Нет способа кликать: выбранный способ ввода недоступен"
            ShizukuInput.lastError = why
            Log.w(TAG, "startClicking: no input method — $why")
            ringView?.invalidate()
            return
        }

        updateClickPoint()
        clicking = true
        sticky = false
        ringView?.invalidate()

        if (method == ShizukuInput.Method.ACCESSIBILITY) {
            startAccessibilityClicking()
        } else {
            startShizukuClicking()
        }
    }

    /**
     * Клики через Shizuku.
     *
     * Здесь НЕ нужен режим «удержание»: каждый тап — отдельное событие от shell-процесса,
     * InputDispatcher добавляет его как дополнительный палец и не гасит касания игрока.
     * Поэтому просто шлём тапы с заданным CPS.
     */
    private fun startShizukuClicking() {
        clickJob = scope.launch {
            while (isActive) {
                val tapMs = Prefs.tapMs(this@OverlayService).toLong()
                val cps = Prefs.cps(this@OverlayService).coerceAtLeast(1)
                val period = 1000L / cps

                val x = clickX
                val y = clickY
                val started = System.nanoTime()

                // tap() блокирующий — уводим в фоновый поток, чтобы не вешать UI.
                val ok = withContext(Dispatchers.IO) { ShizukuInput.tap(x, y, tapMs) }

                if (!ok) {
                    // Shizuku отвалился на ходу. НЕ переключаемся молча на спец. возможности:
                    // останавливаем клики и показываем причину — пользователь сам решит.
                    Log.w(TAG, "Shizuku tap failed, stopping")
                    ShizukuInput.lastError = ShizukuInput.reason(this@OverlayService)
                        ?: "Shizuku перестал отвечать — нажмите «Проверить» на экране"
                    clicking = false
                    sticky = false
                    ringView?.invalidate()
                    return@launch
                }

                val spent = (System.nanoTime() - started) / 1_000_000L
                delay((period - spent).coerceAtLeast(MIN_GAP_MS))
            }
        }
    }

    /** Запасной путь: AccessibilityService. Управление в игре будет рваться — это ограничение API. */
    private fun startAccessibilityClicking() {
        val svc = AutoClickAccessibilityService.instance ?: return

        val hold = Prefs.holdMode(this)

        clickJob = scope.launch {
            if (hold) {
                // ОДИН непрерывный жест: продлеваем его, пока палец на лапке.
                // Новых dispatchGesture нет — касания игрока не отменяются.
                if (!svc.startHold(clickX, clickY)) {
                    clicking = false
                    ringView?.invalidate()
                    return@launch
                }
                val startedAt = System.currentTimeMillis()
                while (isActive) {
                    delay(AutoClickAccessibilityService.HOLD_SLICE_MS / 2)
                    if (!svc.isHolding) break
                    // Страховка от «залипших» кликов: дольше MAX_HOLD_MS не держим.
                    if (System.currentTimeMillis() - startedAt > MAX_HOLD_MS) break
                    updateClickPoint()
                    if (!svc.continueHold(clickX, clickY)) break
                }
                svc.stopHold()
                if (clicking) {
                    clicking = false
                    sticky = false
                    ringView?.invalidate()
                }
            } else {
                while (isActive) {
                    val tapMs = Prefs.tapMs(this@OverlayService).toLong()
                    val cps = Prefs.cps(this@OverlayService).coerceAtLeast(1)
                    val period = 1000L / cps

                    val started = System.nanoTime()
                    svc.tapAwait(clickX, clickY, tapMs)

                    val spent = (System.nanoTime() - started) / 1_000_000L
                    delay((period - spent).coerceAtLeast(MIN_GAP_MS))
                }
            }
        }
    }

    private fun stopClicking() {
        clickJob?.cancel()
        clickJob = null
        sticky = false
        AutoClickAccessibilityService.instance?.stopHold()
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

    /** Большой кружок. Касания не ловит вообще — только рисует. */
    private inner class RingView(ctx: Context) : View(ctx) {
        private val painter = RingPainter()

        override fun onDraw(canvas: android.graphics.Canvas) {
            painter.draw(
                canvas,
                width,
                height,
                clicking,
                Prefs.cps(this@OverlayService),
                paintAlpha(),
                sticky
            )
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

        /** Минимальный зазор между тапами. */
        private const val MIN_GAP_MS = 5L

        /** Страховочный предел одного удержания. */
        private const val MAX_HOLD_MS = 5 * 60 * 1000L

        /** Предел плотности окна кружка: выше — Android 12+ не пропустит тап в игру. */
        private const val MAX_WINDOW_ALPHA = 0.8f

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
