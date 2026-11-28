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
 * Служба спец. возможностей. Единственная её задача — отправлять нажатия
 * в точку экрана по запросу от оверлея. Текст на экране не читается.
 *
 * Здесь же живёт диагностика: счётчики жестов и последняя ошибка, чтобы
 * на экране настроек было видно, уходят ли клики вообще.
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

    /** Собирает жест «тап и отпустить» в точке (x, y). */
    private fun buildGesture(x: Float, y: Float, durationMs: Long): GestureDescription {
        val safeX = if (x.isNaN() || x.isInfinite()) 0f else x
        val safeY = if (y.isNaN() || y.isInfinite()) 0f else y
        val path = Path().apply { moveTo(safeX, safeY) }
        val stroke = GestureDescription.StrokeDescription(
            path,
            0L,
            durationMs.coerceIn(1L, MAX_GESTURE_MS)
        )
        return GestureDescription.Builder().addStroke(stroke).build()
    }

    /**
     * Одиночное нажатие в экранных координатах.
     *
     * @param durationMs длительность удержания. Слишком короткий тап (30 мс)
     *                   Minecraft иногда не засчитывает, поэтому по умолчанию 50.
     * @return true, если система приняла жест в очередь.
     */
    fun tap(x: Float, y: Float, durationMs: Long): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
            lastError = "Нужен Android 7.0 или новее"
            return false
        }
        return try {
            val accepted = dispatchGesture(
                buildGesture(x, y, durationMs),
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

    /**
     * Тап с ожиданием завершения. Нужен, чтобы следующий тап не наложился
     * на предыдущий: иначе система отменяет жест, счётчики «Отменено» растут,
     * а реальный CPS получается ниже заданного.
     */
    suspend fun tapAwait(x: Float, y: Float, durationMs: Long): Boolean =
        dispatchAwait(x, y, durationMs, countSent = true)

    /**
     * Один длинный жест «палец прижат» — для режима «удержание».
     * Minecraft считает его непрерывным ударом.
     */
    suspend fun pressAndHoldAwait(x: Float, y: Float, durationMs: Long): Boolean =
        dispatchAwait(x, y, durationMs, countSent = false)

    /** Отправляет один жест и ждёт, чем он закончился. Ровно один вызов dispatchGesture. */
    private suspend fun dispatchAwait(
        x: Float,
        y: Float,
        durationMs: Long,
        countSent: Boolean
    ): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
            lastError = "Нужен Android 7.0 или новее"
            return false
        }

        return try {
            suspendCancellableCoroutine { cont ->
                val callback = object : AccessibilityService.GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        if (countSent) sentCount++
                        lastError = null
                        if (cont.isActive) cont.resume(true)
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        cancelledCount++
                        lastError = CANCEL_HINT
                        if (cont.isActive) cont.resume(false)
                    }
                }

                val accepted = try {
                    dispatchGesture(buildGesture(x, y, durationMs), callback, null)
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

    companion object {
        private const val TAG = "McAutoClick"

        /** Система не принимает жест длиннее 60 секунд. */
        private const val MAX_GESTURE_MS = 60_000L

        private const val CANCEL_HINT =
            "Жест отменён системой (идёт другой жест, палец на экране или экран заблокирован)"
        private const val NOT_READY = "dispatchGesture вернул false — служба не готова"

        @Volatile
        var instance: AutoClickAccessibilityService? = null
            private set

        /** Сервис реально подключён (а не просто галочка в настройках). */
        @Volatile
        var connected: Boolean = false
            private set

        /** Сколько жестов система подтвердила как выполненные. */
        @Volatile
        var sentCount: Int = 0

        /** Сколько жестов система отменила. */
        @Volatile
        var cancelledCount: Int = 0

        /** Последняя ошибка — показывается на экране настроек. */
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
