package com.teamily.mcautoclicker

import android.content.Context
import android.content.pm.PackageManager
import android.os.IBinder
import android.os.Parcel
import android.os.SystemClock
import android.util.Log
import android.view.InputDevice
import android.view.MotionEvent
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuBinderWrapper
import rikka.shizuku.SystemServiceHelper
import java.io.OutputStreamWriter

/**
 * Клики через Shizuku.
 *
 * ПОЧЕМУ ЭТО РЕШАЕТ ПРОБЛЕМУ С УПРАВЛЕНИЕМ:
 *
 * `AccessibilityService.dispatchGesture` идёт через AccessibilityInputFilter, который перед
 * каждым синтетическим жестом ГАСИТ все касания на экране (шлёт ACTION_CANCEL). Поэтому палец
 * игрока на джойстике «отваливался» на каждом клике.
 *
 * Shizuku работает от имени shell (uid 2000) и умеет вбрасывать события в InputDispatcher
 * напрямую — как будто это второе, отдельное устройство ввода. InputDispatcher добавляет такую
 * точку как ДОПОЛНИТЕЛЬНЫЙ палец и НЕ отменяет уже идущие касания. Игрок спокойно держит
 * джойстик, прыжок и присед, пока идут клики.
 *
 * Два пути, оба через Shizuku:
 *  1) [tapBinder] — прямой вызов IInputManager.injectInputEvent через binder. Быстро, десятки CPS.
 *  2) [tapShell]  — `input tap x y` в постоянном shell-процессе. Медленнее (каждый вызов
 *     поднимает app_process), но работает, если binder-путь на прошивке закрыт.
 * Если оба недоступны — приложение откатывается на AccessibilityService.
 */
object ShizukuInput {

    private const val TAG = "McAutoClick"

    const val SHIZUKU_PACKAGE = "moe.shizuku.manager"
    const val PERMISSION_REQUEST_CODE = 4001

    /** Состояние подключения Shizuku. */
    enum class State {
        /** Shizuku не установлен. */
        NOT_INSTALLED,

        /** Установлен, но служба не запущена. */
        NOT_RUNNING,

        /** Служба работает, разрешение не выдано. */
        NO_PERMISSION,

        /** Всё готово, можно кликать. */
        READY
    }

    /** Каким способом реально уходят клики. */
    enum class Method {
        /** Прямой injectInputEvent через binder Shizuku. */
        BINDER,

        /** `input tap` в shell-процессе Shizuku. */
        SHELL,

        /** Запасной путь: AccessibilityService.dispatchGesture. */
        ACCESSIBILITY,

        /** Ничего не доступно. */
        NONE
    }

    @Volatile
    var lastError: String? = null

    @Volatile
    private var binderBroken = false

    @Volatile
    private var shellBroken = false

    private var inputBinder: IBinder? = null
    private var injectCode = -1

    private var shell: Process? = null
    private var shellWriter: OutputStreamWriter? = null

    // ------------------------------------------------------------------ состояние

    fun isInstalled(ctx: Context): Boolean = try {
        ctx.packageManager.getPackageInfo(SHIZUKU_PACKAGE, 0)
        true
    } catch (t: Throwable) {
        false
    }

    fun isBinderAlive(): Boolean = try {
        Shizuku.pingBinder()
    } catch (t: Throwable) {
        false
    }

    fun hasPermission(): Boolean = try {
        if (!isBinderAlive()) false
        else if (Shizuku.isPreV11()) false
        else Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    } catch (t: Throwable) {
        false
    }

    fun state(ctx: Context): State = when {
        !isInstalled(ctx) -> State.NOT_INSTALLED
        !isBinderAlive() -> State.NOT_RUNNING
        !hasPermission() -> State.NO_PERMISSION
        else -> State.READY
    }

    fun isReady(ctx: Context): Boolean = state(ctx) == State.READY

    /** Запрос разрешения Shizuku. Результат придёт в OnRequestPermissionResultListener. */
    fun requestPermission() {
        try {
            if (!isBinderAlive()) {
                lastError = "Shizuku не запущен"
                return
            }
            if (Shizuku.isPreV11()) {
                lastError = "Слишком старая версия Shizuku — обновите приложение Shizuku"
                return
            }
            Shizuku.requestPermission(PERMISSION_REQUEST_CODE)
        } catch (t: Throwable) {
            lastError = "Не удалось запросить разрешение: ${t.javaClass.simpleName}"
            Log.w(TAG, "requestPermission failed", t)
        }
    }

    /** Какой способ ввода сейчас будет использован. */
    fun method(ctx: Context): Method = when {
        isReady(ctx) && !binderBroken -> Method.BINDER
        isReady(ctx) && !shellBroken -> Method.SHELL
        AutoClickAccessibilityService.isReady -> Method.ACCESSIBILITY
        else -> Method.NONE
    }

    fun methodLabel(ctx: Context): String = when (method(ctx)) {
        Method.BINDER -> "Shizuku (быстрый)"
        Method.SHELL -> "Shizuku (shell)"
        Method.ACCESSIBILITY -> "Спец. возможности"
        Method.NONE -> "не выбран"
    }

    // ------------------------------------------------------------------ клик

    /**
     * Один тап в точке (x, y). Блокирующий — вызывать из фонового потока.
     * @return true, если событие реально ушло.
     */
    fun tap(x: Float, y: Float, durationMs: Long): Boolean {
        if (binderBroken && shellBroken) return false

        if (!binderBroken && tapBinder(x, y, durationMs)) return true

        if (!shellBroken && tapShell(x, y)) return true

        return false
    }

    // ------------------------------------------------------- путь 1: binder

    private fun ensureBinder(): Boolean {
        if (inputBinder != null && injectCode > 0) return true
        return try {
            val service = SystemServiceHelper.getSystemService("input")
            if (service == null) {
                lastError = "Служба input недоступна"
                return false
            }
            val code = SystemServiceHelper.getTransactionCode(
                "android.hardware.input.IInputManager\$Stub",
                "injectInputEvent"
            )
            if (code == null || code <= 0) {
                lastError = "Не найден код injectInputEvent"
                return false
            }
            inputBinder = ShizukuBinderWrapper(service)
            injectCode = code
            true
        } catch (t: Throwable) {
            lastError = "binder: ${t.javaClass.simpleName}: ${t.message}"
            Log.w(TAG, "ensureBinder failed", t)
            false
        }
    }

    private fun tapBinder(x: Float, y: Float, durationMs: Long): Boolean {
        if (!ensureBinder()) {
            binderBroken = true
            return false
        }
        val binder = inputBinder ?: run {
            binderBroken = true
            return false
        }
        val code = injectCode
        if (code <= 0) {
            binderBroken = true
            return false
        }

        val downTime = SystemClock.uptimeMillis()
        val hold = durationMs.coerceIn(1L, 500L)

        val ok = inject(binder, code, downTime, downTime, MotionEvent.ACTION_DOWN, x, y) &&
            inject(binder, code, downTime, downTime + hold, MotionEvent.ACTION_UP, x, y)

        if (!ok) {
            binderBroken = true
            lastError = "injectInputEvent отклонён — переключаюсь на shell"
            Log.w(TAG, "tapBinder failed, falling back to shell")
        }
        return ok
    }

    private fun inject(
        binder: IBinder,
        code: Int,
        downTime: Long,
        eventTime: Long,
        action: Int,
        x: Float,
        y: Float
    ): Boolean {
        val event = makeEvent(downTime, eventTime, action, x, y) ?: return false
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken("android.hardware.input.IInputManager")
            event.writeToParcel(data, 0)
            // 0 = INJECT_INPUT_EVENT_MODE_ASYNC — не ждём доставки, иначе теряем CPS.
            data.writeInt(0)
            binder.transact(code, data, reply, 0)
            reply.readException()
            true
        } catch (t: Throwable) {
            Log.w(TAG, "inject failed: ${t.javaClass.simpleName}: ${t.message}")
            false
        } finally {
            event.recycle()
            data.recycle()
            reply.recycle()
        }
    }

    private fun makeEvent(
        downTime: Long,
        eventTime: Long,
        action: Int,
        x: Float,
        y: Float
    ): MotionEvent? = try {
        val props = MotionEvent.PointerProperties().apply {
            id = 0
            toolType = MotionEvent.TOOL_TYPE_FINGER
        }
        val coords = MotionEvent.PointerCoords().apply {
            this.x = x
            this.y = y
            pressure = 1f
            size = 1f
        }
        MotionEvent.obtain(
            downTime,
            eventTime,
            action,
            1,
            arrayOf(props),
            arrayOf(coords),
            0,
            0,
            1f,
            1f,
            0,
            0,
            InputDevice.SOURCE_TOUCHSCREEN,
            0
        )
    } catch (t: Throwable) {
        Log.w(TAG, "makeEvent failed", t)
        null
    }

    // -------------------------------------------------------- путь 2: shell

    private fun ensureShell(): Boolean {
        val current = shell
        if (current != null && current.isAlive && shellWriter != null) return true
        return try {
            val p = Shizuku.newProcess(arrayOf("sh"), null, null)
            shell = p
            shellWriter = OutputStreamWriter(p.outputStream)
            drain(p.inputStream)
            drain(p.errorStream)
            true
        } catch (t: Throwable) {
            lastError = "shell: ${t.javaClass.simpleName}: ${t.message}"
            Log.w(TAG, "ensureShell failed", t)
            false
        }
    }

    private fun drain(stream: java.io.InputStream) {
        Thread {
            runCatching { stream.bufferedReader().forEachLine { } }
        }.apply { isDaemon = true }.start()
    }

    private fun tapShell(x: Float, y: Float): Boolean {
        if (!ensureShell()) {
            shellBroken = true
            return false
        }
        val w = shellWriter ?: run {
            shellBroken = true
            return false
        }
        return try {
            val xi = x.toInt().coerceAtLeast(0)
            val yi = y.toInt().coerceAtLeast(0)
            w.write("input tap $xi $yi\n")
            w.flush()
            true
        } catch (t: Throwable) {
            lastError = "shell tap: ${t.javaClass.simpleName}"
            Log.w(TAG, "tapShell failed", t)
            shellBroken = true
            closeShell()
            false
        }
    }

    private fun closeShell() {
        runCatching { shellWriter?.close() }
        runCatching { shell?.destroy() }
        shellWriter = null
        shell = null
    }

    // ------------------------------------------------------------------ сброс

    /** Сбрасываем кэш путей — например, после перезапуска Shizuku. */
    fun reset() {
        binderBroken = false
        shellBroken = false
        inputBinder = null
        injectCode = -1
        closeShell()
        lastError = null
    }
}
