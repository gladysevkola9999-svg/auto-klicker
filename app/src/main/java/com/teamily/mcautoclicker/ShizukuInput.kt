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
 *  2) [tapShell]  — `input tap x y` в постоянном shell-процессе. Медленнее, но работает, если
 *     binder-путь на прошивке закрыт.
 *
 * ВАЖНО ПРО ВЫБОР СПОСОБА:
 * способ ввода хранится в [Prefs.inputMethod] и читается здесь в [method]. Если пользователь
 * выбрал Shizuku, а он недоступен — приложение НЕ откатывается молча на AccessibilityService,
 * а возвращает [Method.NONE] и объясняет причину в [reason]. Тихий откат остался только внутри
 * Shizuku (binder → shell), потому что оба пути не рвут касания игрока.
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

    /** Подробный статус для карточки на экране. */
    data class Status(
        val installed: Boolean,
        val binderAlive: Boolean,
        val permission: Boolean,
        val state: State,
        /** Выбранный пользователем способ: [Prefs.METHOD_SHIZUKU] или [Prefs.METHOD_ACCESSIBILITY]. */
        val chosen: String,
        /** Фактический способ, которым пойдут клики. */
        val active: Method,
        val activeLabel: String,
        /** Почему клики не пойдут (если [active] == NONE). */
        val reason: String?,
        /** Результат последней проверки binder-пути: null — ещё не проверяли. */
        val binderWorks: Boolean?,
        /** Результат последней проверки shell-пути: null — ещё не проверяли. */
        val shellWorks: Boolean?
    )

    /** Результат тестового клика. */
    data class TestResult(val ok: Boolean, val method: Method, val message: String)

    @Volatile
    var lastError: String? = null

    @Volatile
    private var binderBroken = false

    @Volatile
    private var shellBroken = false

    @Volatile
    private var binderWorks: Boolean? = null

    @Volatile
    private var shellWorks: Boolean? = null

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

    /**
     * Какой способ ввода сейчас будет использован.
     *
     * ГЛАВНОЕ: сначала смотрим, что выбрал пользователь. Если выбраны спец. возможности —
     * Shizuku не трогаем вообще. Если выбран Shizuku — работаем только через него и НЕ
     * подменяем его на AccessibilityService.
     */
    fun method(ctx: Context): Method {
        if (Prefs.inputMethod(ctx) == Prefs.METHOD_ACCESSIBILITY) {
            return if (AutoClickAccessibilityService.isReady) Method.ACCESSIBILITY else Method.NONE
        }

        // Выбран Shizuku.
        if (!isReady(ctx)) return Method.NONE
        if (!binderBroken) return Method.BINDER
        if (!shellBroken) return Method.SHELL
        return Method.NONE
    }

    fun methodLabel(ctx: Context): String = when (method(ctx)) {
        Method.BINDER -> "Shizuku (быстрый)"
        Method.SHELL -> "Shizuku (shell)"
        Method.ACCESSIBILITY -> "Спец. возможности"
        Method.NONE -> "не выбран"
    }

    /** Человеческое объяснение, почему клики не пойдут. null — всё в порядке. */
    fun reason(ctx: Context): String? {
        if (Prefs.inputMethod(ctx) == Prefs.METHOD_ACCESSIBILITY) {
            return if (AutoClickAccessibilityService.isReady) null
            else "Выбран способ «Спец. возможности», но служба не включена. " +
                "Включите её в карточке 1 или выберите Shizuku."
        }

        return when (state(ctx)) {
            State.NOT_INSTALLED ->
                "Выбран Shizuku, но приложение Shizuku не установлено. " +
                    "Установите его (кнопка «Установить») или выберите «Спец. возможности»."

            State.NOT_RUNNING ->
                "Выбран Shizuku, но его служба не запущена. Откройте Shizuku и нажмите «Запустить» " +
                    "(нужна «Отладка по Wi-Fi»). После перезагрузки телефона Shizuku надо запускать заново."

            State.NO_PERMISSION ->
                "Выбран Shizuku, но приложению не выдано разрешение. Нажмите «Разрешить» " +
                    "и подтвердите в диалоге Shizuku."

            State.READY -> when {
                !binderBroken -> null
                !shellBroken -> null
                else -> "Shizuku запущен, но ни binder, ни shell не отвечают. " +
                    "Нажмите «Проверить» — попробуем заново. Если не поможет, перезапустите Shizuku."
            }
        }
    }

    /** Полный статус по шагам — для карточки на экране. */
    fun status(ctx: Context): Status {
        val st = state(ctx)
        val chosen = Prefs.inputMethod(ctx)
        val active = method(ctx)
        return Status(
            installed = isInstalled(ctx),
            binderAlive = isBinderAlive(),
            permission = hasPermission(),
            state = st,
            chosen = chosen,
            active = active,
            activeLabel = methodLabel(ctx),
            reason = reason(ctx),
            binderWorks = binderWorks,
            shellWorks = shellWorks
        )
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

    /**
     * Тестовый клик: пробует пути по порядку и честно сообщает, каким он прошёл.
     * Используется кнопкой «Тест клика» на экране.
     */
    fun testTap(ctx: Context, x: Float, y: Float, durationMs: Long): TestResult {
        if (Prefs.inputMethod(ctx) == Prefs.METHOD_ACCESSIBILITY) {
            val svc = AutoClickAccessibilityService.instance
            if (svc == null || !AutoClickAccessibilityService.connected) {
                return TestResult(
                    false,
                    Method.ACCESSIBILITY,
                    "Служба спец. возможностей не подключена"
                )
            }
            val ok = svc.tap(x, y, durationMs)
            return TestResult(
                ok,
                Method.ACCESSIBILITY,
                if (ok) "Тап ушёл через спец. возможности"
                else AutoClickAccessibilityService.lastError ?: "dispatchGesture вернул false"
            )
        }

        val st = state(ctx)
        if (st != State.READY) {
            return TestResult(false, Method.NONE, reason(ctx) ?: "Shizuku не готов")
        }

        // Сбрасываем «сломанные» флаги: пользователь явно просит проверить заново.
        binderBroken = false
        shellBroken = false
        inputBinder = null
        injectCode = -1

        if (tapBinder(x, y, durationMs)) {
            binderWorks = true
            return TestResult(true, Method.BINDER, "Тап ушёл через Shizuku (binder)")
        }
        val binderErr = lastError

        if (tapShell(x, y)) {
            shellWorks = true
            return TestResult(
                true,
                Method.SHELL,
                "Тап ушёл через Shizuku (shell). Binder не сработал: ${binderErr ?: "—"}"
            )
        }

        return TestResult(
            false,
            Method.NONE,
            "Не сработал ни binder, ни shell. Binder: ${binderErr ?: "—"}. " +
                "Shell: ${lastError ?: "—"}"
        )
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
            binderWorks = false
            return false
        }
        val binder = inputBinder ?: run {
            binderBroken = true
            binderWorks = false
            return false
        }
        val code = injectCode
        if (code <= 0) {
            binderBroken = true
            binderWorks = false
            return false
        }

        val downTime = SystemClock.uptimeMillis()
        val hold = durationMs.coerceIn(1L, 500L)

        val ok = inject(binder, code, downTime, downTime, MotionEvent.ACTION_DOWN, x, y) &&
            inject(binder, code, downTime, downTime + hold, MotionEvent.ACTION_UP, x, y)

        if (!ok) {
            binderBroken = true
            binderWorks = false
            lastError = "injectInputEvent отклонён — переключаюсь на shell"
            Log.w(TAG, "tapBinder failed, falling back to shell")
        } else {
            binderWorks = true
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
            shellWorks = false
            return false
        }
        val w = shellWriter ?: run {
            shellBroken = true
            shellWorks = false
            return false
        }
        return try {
            val xi = x.toInt().coerceAtLeast(0)
            val yi = y.toInt().coerceAtLeast(0)
            w.write("input tap $xi $yi\n")
            w.flush()
            shellWorks = true
            true
        } catch (t: Throwable) {
            lastError = "shell tap: ${t.javaClass.simpleName}"
            Log.w(TAG, "tapShell failed", t)
            shellBroken = true
            shellWorks = false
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

    /** Сбрасываем кэш путей — например, после перезапуска Shizuku или смены способа ввода. */
    fun reset() {
        binderBroken = false
        shellBroken = false
        binderWorks = null
        shellWorks = null
        inputBinder = null
        injectCode = -1
        closeShell()
        lastError = null
    }
}
