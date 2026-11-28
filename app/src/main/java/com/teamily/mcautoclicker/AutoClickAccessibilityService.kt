package com.teamily.mcautoclicker

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.graphics.Path
import android.os.Build
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume

/**
 * Служба спец. возможностей. Единственная задача — отправлять нажатия в точку экрана.
 *
 * ГЛАВНОЕ ПРО НЕПРЕРЫВНЫЙ ЖЕСТ (режим «удержание»):
 * каждый вызов dispatchGesture отменяет ВСЕ касания, которые сейчас идут на экране —
 * включая пальцы игрока на кнопках ходьбы. Поэтому серия отдельных тапов «рвёт» управление.
 * Решение: один жест с willContinue = true, который продлевается через continueStroke.
 * Новых dispatchGesture нет — значит и новых отмен нет: игрок спокойно ходит и прыгает.
 */
class AutoClickAccessibilityService : AccessibilityService() {

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        connected = true
        runCatching {
            serviceInfo = (serviceInfo ?: AccessibilityServiceInfo()).apply {
                eventTypes = 0
                feedbackType = AccessibilityServiceInfo.FEEDBACK_GENERIC
                flags = AccessibilityServiceInfo.DEFAULT
                notificationTimeout = 100
            }
        }
        Log.i(TAG, "Accessibility service connected")
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        // Намеренно пусто: события экрана нам не нужны.
    }

    override fun onInterrupt() {
        // Ничего не делаем.
    }

    override fun onUnbind(intent: android.content.Intent?): Boolean {
        connected = false
        if (instance === this) instance = null
        Log.w(TAG, "Accessibility service unbound")
        return super.onUnbind(intent)
    }

    override fun onDestroy() {
        connected = false
        if (instance === this) instance = null
        super.onDestroy()
    }

    // ------------------------------------------------------------ одиночный тап

    private fun pointPath(x: Float, y: Float): Path {
        val safeX = if (x.isNaN() || x.isInfinite()) 0f else x
        val safeY = if (y.isNaN() || y.isInfinite()) 0f else y
        return Path().apply { moveTo(safeX, safeY) }
    }

    /** Одиночное нажатие. Используется только в режиме «CPS» и в тесте клика. */
    fun tap(x: Float, y: Float, durationMs: Long): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
            lastError = "Нужен Android 7.0 или новее"
            return false
        }
        return try {
            val stroke = GestureDescription.StrokeDescription(
                pointPath(x, y),
                0L,
                durationMs.coerceIn(1L, MAX_GESTURE_MS)
            )
            val accepted = dispatchGesture(
                GestureDescription.Builder().addStroke(stroke).build(),
                object : AccessibilityService.GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        sentCount++
                        lastError = null
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        cancelledCount++
                        lastError = CANCEL_HINT
                    }
                },
                null
            )
            if (!accepted) lastError = NOT_READY
            accepted
        } catch (t: Throwable) {
            lastError = "Ошибка dispatchGesture: ${t.javaClass.simpleName}: ${t.message}"
            Log.e(TAG, "dispatchGesture failed", t)
            false
        }
    }

    /** Тап с ожиданием завершения — чтобы следующий не наложился на предыдущий. */
    suspend fun tapAwait(x: Float, y: Float, durationMs: Long): Boolean =
        dispatchAwait(x, y, durationMs)

    private suspend fun dispatchAwait(x: Float, y: Float, durationMs: Long): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
            lastError = "Нужен Android 7.0 или новее"
            return false
        }
        return try {
            suspendCancellableCoroutine { cont ->
                val callback = object : AccessibilityService.GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        sentCount++
                        lastError = null
                        if (cont.isActive) cont.resume(true)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        cancelledCount++
                        lastError = CANCEL_HINT
                        if (cont.isActive) cont.resume(false)
                    }
                }
                val stroke = GestureDescription.StrokeDescription(
                    pointPath(x, y),
                    0L,
                    durationMs.coerceIn(1L, MAX_GESTURE_MS)
                )
                val accepted = try {
                    dispatchGesture(
                        GestureDescription.Builder().addStroke(stroke).build(),
                        callback,
                        null
                    )
                } catch (t: Throwable) {
                    lastError = "Ошибка dispatchGesture: ${t.javaClass.simpleName}: ${t.message}"
                    Log.e(TAG, "dispatchGesture failed", t)
                    false
                }
                if (!accepted) {
                    lastError = NOT_READY
                    if (cont.isActive) cont.resume(false)
                }
            }
        } catch (t: Throwable) {
            lastError = "Ошибка жеста: ${t.javaClass.simpleName}: ${t.message}"
            Log.e(TAG, "gesture failed", t)
            false
        }
    }

    // ------------------------------------------------- непрерывное удержание

    @Volatile
    private var holdStroke: GestureDescription.StrokeDescription? = null

    @Volatile
    private var holdX = 0f

    @Volatile
    private var holdY = 0f

    @Volatile
    private var holdRunning = false

    /** Номер текущего удержания: старые колбэки не должны гасить новое. */
    @Volatile
    private var holdToken = 0

    /** Идёт ли сейчас непрерывный жест. */
    val isHolding: Boolean get() = holdRunning

    /**
     * Начинает ОДИН непрерывный жест в точке (x, y). Дальше его надо продлевать
     * через [continueHold] — новых dispatchGesture не будет, поэтому касания игрока не рвутся.
     */
    fun startHold(x: Float, y: Float): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
            lastError = "Нужен Android 7.0 или новее"
            return false
        }
        if (holdRunning) stopHold()
        holdX = x
        holdY = y
        val token = ++holdToken
        return try {
            val stroke = GestureDescription.StrokeDescription(
                pointPath(x, y),
                0L,
                HOLD_SLICE_MS,
                true // willContinue — жест остаётся «в процессе»
            )
            val accepted = dispatchGesture(
                GestureDescription.Builder().addStroke(stroke).build(),
                object : AccessibilityService.GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        // Жест с willContinue = true не должен завершаться сам.
                        // Ничего не гасим: если он всё же кончился, continueStroke бросит
                        // исключение, и цикл удержания корректно остановится.
                        Log.d(TAG, "hold segment completed (token=$token)")
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        if (token != holdToken) return
                        cancelledCount++
                        holdRunning = false
                        holdStroke = null
                        lastError = CANCEL_HINT
                    }
                },
                null
            )
            if (accepted) {
                holdStroke = stroke
                holdRunning = true
                lastError = null
            } else {
                lastError = NOT_READY
            }
            accepted
        } catch (t: Throwable) {
            lastError = "Ошибка старта удержания: ${t.javaClass.simpleName}: ${t.message}"
            Log.e(TAG, "startHold failed", t)
            false
        }
    }

    /**
     * Продлевает текущий жест. Вызывать чаще, чем раз в [HOLD_SLICE_MS].
     * @param x,y новая точка (если кружок переехал) — иначе передавайте прежние.
     */
    fun continueHold(x: Float, y: Float): Boolean {
        if (!holdRunning) return false
        val prev = holdStroke ?: return false
        holdX = x
        holdY = y
        return try {
            val next = prev.continueStroke(pointPath(x, y), 0L, HOLD_SLICE_MS, true)
            holdStroke = next
            true
        } catch (t: Throwable) {
            // Жест уже завершился (система оборвала) — начинаем заново.
            Log.w(TAG, "continueHold failed: ${t.javaClass.simpleName}: ${t.message}")
            holdRunning = false
            holdStroke = null
            lastError = "Удержание прервано: ${t.javaClass.simpleName}"
            false
        }
    }

    /** Завершает непрерывный жест — палец «отпускается». */
    fun stopHold() {
        val prev = holdStroke
        holdRunning = false
        holdStroke = null
        holdToken++
        if (prev == null) return
        try {
            // willContinue = false и короткая длительность = отпускание.
            prev.continueStroke(pointPath(holdX, holdY), 0L, 1L, false)
        } catch (t: Throwable) {
            Log.w(TAG, "stopHold: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    companion object {
        private const val TAG = "McAutoClick"

        /** Система не принимает жест длиннее 60 секунд. */
        private const val MAX_GESTURE_MS = 60_000L

        /** Длина одного куска непрерывного жеста. Продлеваем чаще, чем он кончается. */
        const val HOLD_SLICE_MS = 1_200L

        private const val CANCEL_HINT =
            "Жест отменён системой (другой жест, палец на экране или экран заблокирован)"
        private const val NOT_READY = "dispatchGesture вернул false — служба не готова"

        @Volatile
        var instance: AutoClickAccessibilityService? = null
            private set

        @Volatile
        var connected: Boolean = false
            private set

        @Volatile
        var sentCount: Int = 0

        @Volatile
        var cancelledCount: Int = 0

        @Volatile
        var lastError: String? = null

        val isReady: Boolean get() = instance != null && connected

        fun resetCounters() {
            sentCount = 0
            cancelledCount = 0
            lastError = null
        }
    }
}
