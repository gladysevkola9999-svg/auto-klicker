package com.teamily.mcautoclicker

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CompoundButton
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import rikka.shizuku.Shizuku

/**
 * Единственный экран приложения: настройки автокликера.
 *
 * Сделан на классических Android View, без Jetpack Compose — сборка не зависит
 * от версий compose-компилятора и BOM, а APK получается в разы меньше.
 */
class MainActivity : Activity() {

    private var statusOverlay: TextView? = null
    private var statusA11y: TextView? = null
    private var statusShizuku: TextView? = null
    private var shizukuButton: Button? = null
    private var methodText: TextView? = null
    private var methodShizukuButton: Button? = null
    private var methodA11yButton: Button? = null
    private var stepInstalled: TextView? = null
    private var stepRunning: TextView? = null
    private var stepPermission: TextView? = null
    private var stepBinder: TextView? = null
    private var stepShell: TextView? = null
    private var testResultText: TextView? = null
    private var counters: TextView? = null
    private var errorText: TextView? = null
    private var overlayState: TextView? = null
    private var overlaySwitch: Switch? = null
    private var cpsValue: TextView? = null
    private var sizeValue: TextView? = null
    private var alphaValue: TextView? = null
    private var tapLabel: TextView? = null
    private var preview: View? = null
    private var target: TargetBox? = null

    private val tapButtons = ArrayList<Button>()
    private var tapMs = 50

    private val ui = Handler(Looper.getMainLooper())

    /** Shizuku: binder пришёл/ушёл. */
    private val binderReceived = Shizuku.OnBinderReceivedListener {
        ShizukuInput.reset()
        ui.post { refreshStatus() }
    }

    private val binderDead = Shizuku.OnBinderDeadListener {
        ShizukuInput.reset()
        ui.post { refreshStatus() }
    }

    /** Shizuku: пользователь ответил на запрос разрешения. */
    private val permissionResult = Shizuku.OnRequestPermissionResultListener { _, grantResult ->
        if (grantResult != PackageManager.PERMISSION_GRANTED) {
            ShizukuInput.lastError = "Разрешение Shizuku не выдано"
        }
        ui.post { refreshStatus() }
    }

    private val ticker = object : Runnable {
        override fun run() {
            refreshStatus()
            ui.postDelayed(this, 400L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1001)
        }

        tapMs = Prefs.tapMs(this)
        setContentView(buildUi())
        refreshStatus()

        // Слушатели Shizuku: без них не узнаем, когда служба поднялась.
        runCatching {
            Shizuku.addBinderReceivedListenerSticky(binderReceived)
            Shizuku.addBinderDeadListener(binderDead)
            Shizuku.addRequestPermissionResultListener(permissionResult)
        }
    }

    override fun onResume() {
        super.onResume()
        ui.post(ticker)
    }

    override fun onPause() {
        ui.removeCallbacks(ticker)
        super.onPause()
    }

    override fun onDestroy() {
        runCatching {
            Shizuku.removeBinderReceivedListener(binderReceived)
            Shizuku.removeBinderDeadListener(binderDead)
            Shizuku.removeRequestPermissionResultListener(permissionResult)
        }
        ui.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    // --------------------------------------------------------------- интерфейс

    private fun buildUi(): View {
        val scroll = ScrollView(this)
        scroll.setBackgroundColor(BG)
        scroll.isFillViewport = true

        val root = LinearLayout(this)
        root.orientation = LinearLayout.VERTICAL
        root.setPadding(dp(18), dp(18), dp(18), dp(24))
        scroll.addView(root)

        root.addView(label("Автокликер MC", 26f, GREEN, bold = true), matchWrap())
        val intro = label(
            "Кружок поверх игры. Центр кружка — точка удара. Зажмите зелёную лапку на его краю — " +
                "идут клики, а вы в это время свободно ходите и прыгаете. Отпустите — стоп.",
            14f,
            MUTED
        )
        intro.setPadding(0, dp(6), 0, dp(14))
        root.addView(intro, matchWrap())

        buildPermissions(root)
        buildShizukuCard(root)
        buildDiagnostics(root)
        buildOverlayCard(root)
        buildSpeed(root)
        buildTapSection(root)
        buildAppearance(root)
        buildHowTo(root)

        root.addView(
            actionButton("Остановить кружок", CARD_DARK, RED, filled = false) {
                Prefs.setOverlayEnabled(this, false)
                OverlayService.stop(this)
                refreshStatus()
            },
            matchWrap()
        )

        return scroll
    }

    private fun buildPermissions(root: LinearLayout) {
        val card = section(root, "1. Разрешения")

        statusOverlay = addPermissionRow(
            card,
            "Показ поверх других приложений",
            "Разрешить"
        ) { openOverlaySettings() }

        card.addView(spacer(10), matchWrap())

        statusA11y = addPermissionRow(
            card,
            "Спец. возможности (нажатия)",
            "Включить"
        ) { openA11ySettings() }

        card.addView(spacer(8), matchWrap())
        card.addView(
            label("В списке найдите «Автокликер MC» и включите переключатель.", 12f, MUTED),
            matchWrap()
        )
    }

    /**
     * Карточка Shizuku — основной способ ввода.
     * Показывает статус и кнопку, которая делает ровно то, что нужно на текущем шаге.
     */
    private fun buildShizukuCard(root: LinearLayout) {
        val card = section(root, "2. Shizuku — клики без блокировки управления")

        card.addView(
            label(
                "Через Shizuku клики идут от имени shell и НЕ отменяют ваши касания: " +
                    "джойстик, прыжок и присед работают во время кликания.",
                12f,
                MUTED
            ),
            matchWrap()
        )
        card.addView(spacer(10), matchWrap())

        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        row.gravity = Gravity.CENTER_VERTICAL

        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL
        col.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        col.addView(label("Статус Shizuku", 14f, TEXT), matchWrap())

        val st = label("проверка…", 12f, MUTED)
        statusShizuku = st
        col.addView(st, matchWrap())

        val btn = Button(this)
        btn.text = "Проверить"
        btn.textSize = 12f
        btn.isAllCaps = false
        btn.background = rounded(GREEN, 12)
        btn.backgroundTintList = ColorStateList.valueOf(Color.TRANSPARENT)
        btn.setTextColor(DARK_TEXT)
        btn.setOnClickListener { onShizukuButton() }
        shizukuButton = btn

        row.addView(col)
        row.addView(btn)
        card.addView(row, matchWrap())

        card.addView(spacer(10), matchWrap())
        val m = label("Способ ввода: —", 13f, GREEN)
        methodText = m
        card.addView(m, matchWrap())

        // --- явный выбор способа ввода: два варианта, выбранный подсвечен ---
        card.addView(spacer(12), matchWrap())
        card.addView(label("Чем кликать", 14f, TEXT), matchWrap())
        card.addView(spacer(6), matchWrap())

        val choiceRow = LinearLayout(this)
        choiceRow.orientation = LinearLayout.HORIZONTAL

        val shizukuBtn = Button(this)
        shizukuBtn.text = "Shizuku"
        shizukuBtn.textSize = 13f
        shizukuBtn.isAllCaps = false
        shizukuBtn.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        shizukuBtn.setOnClickListener { chooseMethod(Prefs.METHOD_SHIZUKU) }
        methodShizukuButton = shizukuBtn
        choiceRow.addView(shizukuBtn)

        val a11yBtn = Button(this)
        a11yBtn.text = "Спец. возможности"
        a11yBtn.textSize = 13f
        a11yBtn.isAllCaps = false
        val aLp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        aLp.leftMargin = dp(8)
        a11yBtn.layoutParams = aLp
        a11yBtn.setOnClickListener { chooseMethod(Prefs.METHOD_ACCESSIBILITY) }
        methodA11yButton = a11yBtn
        choiceRow.addView(a11yBtn)

        card.addView(choiceRow, matchWrap())

        card.addView(spacer(8), matchWrap())
        card.addView(
            label(
                "Shizuku — клики не рвут управление в игре. Спец. возможности — запасной вариант, " +
                    "но тогда джойстик будет отваливаться на каждом клике.",
                11f,
                MUTED
            ),
            matchWrap()
        )

        // --- пошаговый статус ---
        card.addView(spacer(12), matchWrap())
        card.addView(label("Проверка по шагам", 14f, TEXT), matchWrap())
        card.addView(spacer(6), matchWrap())

        stepInstalled = addStepRow(card, "Пакет Shizuku установлен")
        stepRunning = addStepRow(card, "Служба Shizuku запущена")
        stepPermission = addStepRow(card, "Разрешение выдано")
        stepBinder = addStepRow(card, "Binder отвечает")
        stepShell = addStepRow(card, "Shell-путь работает")

        card.addView(spacer(10), matchWrap())
        card.addView(
            actionButton("Тест клика", GREEN, DARK_TEXT, filled = true) { runTestTap() },
            matchWrap()
        )

        card.addView(spacer(6), matchWrap())
        val testOut = label("", 12f, TEXT_SOFT)
        testOut.visibility = View.GONE
        testResultText = testOut
        card.addView(testOut, matchWrap())

        card.addView(spacer(10), matchWrap())
        card.addView(
            label(
                "Как включить Shizuku:\n" +
                    "1. Установите приложение Shizuku из Google Play или с shizuku.rikka.app.\n" +
                    "2. Включите «Отладку по Wi-Fi» в Настройках разработчика.\n" +
                    "3. Откройте Shizuku и нажмите «Запустить» (Start).\n" +
                    "4. Вернитесь сюда и нажмите «Разрешить» — Shizuku спросит доступ.",
                12f,
                TEXT_SOFT
            ),
            matchWrap()
        )
    }

    /** Пользователь выбрал способ ввода — сохраняем и сразу перерисовываем экран. */
    private fun chooseMethod(method: String) {
        Prefs.setInputMethod(this, method)
        ShizukuInput.reset()
        AutoClickAccessibilityService.lastError = null
        refreshStatus()
    }

    /** Строка пошагового статуса: возвращает TextView, куда пишем «✓ / ✕ / —». */
    private fun addStepRow(card: LinearLayout, title: String): TextView {
        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        row.gravity = Gravity.CENTER_VERTICAL

        val mark = label("—", 14f, MUTED, bold = true)
        mark.width = dp(22)
        row.addView(mark)

        val t = label(title, 12f, TEXT_SOFT)
        row.addView(t)

        card.addView(row, matchWrap())
        return mark
    }

    /** Тестовый клик: пробует выбранный путь и показывает, каким он прошёл. */
    private fun runTestTap() {
        val box = target
        val out = testResultText
        if (box == null || out == null) return

        val r = Rect()
        box.getScreenRect(r)
        if (r.width() <= 0 || r.height() <= 0) {
            out.text = "Квадрат для теста ещё не отрисован — попробуйте ещё раз"
            out.setTextColor(RED)
            out.visibility = View.VISIBLE
            return
        }

        val cx = r.exactCenterX()
        val cy = r.exactCenterY()
        out.text = "Проверяю…"
        out.setTextColor(MUTED)
        out.visibility = View.VISIBLE

        Thread {
            val res = ShizukuInput.testTap(this, cx, cy, tapMs.toLong())
            ui.post {
                out.text = res.message
                out.setTextColor(if (res.ok) GREEN else RED)
                out.visibility = View.VISIBLE
                refreshStatus()
            }
        }.start()
    }

    private fun buildDiagnostics(root: LinearLayout) {
        val card = section(root, "3. Диагностика — уходят ли клики")

        val c = label("Отправлено: 0    Отменено: 0", 15f, MUTED)
        counters = c
        card.addView(c, matchWrap())

        val err = label("", 12f, RED)
        err.visibility = View.GONE
        err.setPadding(0, dp(6), 0, 0)
        errorText = err
        card.addView(err, matchWrap())

        card.addView(spacer(10), matchWrap())
        card.addView(
            label(
                "Нажмите «Тест клика» — приложение тапнет по квадрату ниже. " +
                    "Если счётчик попаданий вырос, жесты работают.",
                12f,
                MUTED
            ),
            matchWrap()
        )
        card.addView(spacer(10), matchWrap())

        val box = TargetBox(this)
        box.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            dp(96)
        )
        target = box
        card.addView(box)

        card.addView(spacer(10), matchWrap())
        card.addView(
            actionButton("Тест клика", GREEN, DARK_TEXT, filled = true) {
                val r = Rect()
                box.getScreenRect(r)
                if (r.width() <= 0 || r.height() <= 0) return@actionButton
                val cx = r.exactCenterX()
                val cy = r.exactCenterY()

                // Тест идёт тем же путём, что и настоящие клики.
                Thread {
                    val res = ShizukuInput.testTap(this, cx, cy, tapMs.toLong())
                    if (!res.ok) ShizukuInput.lastError = res.message
                    ui.post { refreshStatus() }
                }.start()
            },
            matchWrap()
        )

        card.addView(spacer(8), matchWrap())
        card.addView(
            actionButton("Сбросить счётчики", CARD_DARK, TEXT, filled = false) {
                AutoClickAccessibilityService.resetCounters()
                box.resetHits()
                refreshStatus()
            },
            matchWrap()
        )
    }

    private fun buildOverlayCard(root: LinearLayout) {
        val card = section(root, "4. Плавающий кружок")

        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        row.gravity = Gravity.CENTER_VERTICAL

        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL
        col.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        col.addView(label("Показывать кружок", 16f, TEXT), matchWrap())

        val state = label("Выключен", 12f, MUTED)
        overlayState = state
        col.addView(state, matchWrap())

        val sw = Switch(this)
        sw.isChecked = Prefs.overlayEnabled(this)
        sw.setOnCheckedChangeListener { _: CompoundButton, want: Boolean ->
            if (suppressSwitch) return@setOnCheckedChangeListener
            if (want) {
                if (!Permissions.canDrawOverlays(this)) {
                    sw.isChecked = false
                    openOverlaySettings()
                    return@setOnCheckedChangeListener
                }
                Prefs.setOverlayEnabled(this, true)
                OverlayService.start(this)
            } else {
                Prefs.setOverlayEnabled(this, false)
                OverlayService.stop(this)
            }
            refreshStatus()
        }
        overlaySwitch = sw

        row.addView(col)
        row.addView(sw)
        card.addView(row, matchWrap())
    }

    private fun buildSpeed(root: LinearLayout) {
        val card = section(root, "5. Скорость кликов")

        val line = LinearLayout(this)
        line.orientation = LinearLayout.HORIZONTAL
        line.gravity = Gravity.BOTTOM

        val value = label(Prefs.cps(this).toString(), 40f, GREEN, bold = true)
        cpsValue = value
        line.addView(value)

        val unit = label("кликов в секунду", 13f, MUTED)
        unit.setPadding(dp(8), 0, 0, dp(8))
        line.addView(unit)

        card.addView(line, matchWrap())
        card.addView(
            makeSlider(Prefs.CPS_MIN, Prefs.CPS_MAX, Prefs.cps(this)) { v ->
                Prefs.setCps(this, v)
                value.text = v.toString()
            },
            matchWrap()
        )
    }

    private fun buildTapSection(root: LinearLayout) {
        val card = section(root, "6. Как нажимать")

        val caption = label("Длительность тапа: $tapMs мс", 14f, TEXT)
        tapLabel = caption
        card.addView(caption, matchWrap())
        card.addView(spacer(8), matchWrap())

        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        tapButtons.clear()
        Prefs.TAP_OPTIONS.forEach { opt ->
            val b = Button(this)
            b.text = opt.toString()
            b.textSize = 12f
            b.isAllCaps = false
            val lp = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            lp.rightMargin = dp(6)
            b.layoutParams = lp
            b.setOnClickListener {
                tapMs = opt
                Prefs.setTapMs(this, opt)
                updateTapButtons()
            }
            row.addView(b)
            tapButtons.add(b)
        }
        card.addView(row, matchWrap())
        updateTapButtons()

        card.addView(spacer(6), matchWrap())
        card.addView(
            label(
                "Длительность тапа — сколько держится палец в одном клике. Влияет на оба способа.",
                11f,
                MUTED
            ),
            matchWrap()
        )

        card.addView(spacer(14), matchWrap())
        card.addView(
            switchRow(
                "Режим «удержание» (только для спец. возможностей)",
                "Один непрерывный жест вместо серии тапов. С Shizuku не нужен и не используется",
                Prefs.holdMode(this)
            ) { on -> Prefs.setHoldMode(this, on) },
            matchWrap()
        )

        card.addView(spacer(14), matchWrap())
        card.addView(
            switchRow(
                "Режим «по нажатию»",
                "Тап по лапке включает клики, второй тап — выключает",
                Prefs.toggleMode(this)
            ) { on -> Prefs.setToggleMode(this, on) },
            matchWrap()
        )
    }

    private fun buildAppearance(root: LinearLayout) {
        val card = section(root, "7. Вид кружка")

        val sizeCaption = label("Размер: ${Prefs.sizeDp(this)} dp", 14f, TEXT)
        sizeValue = sizeCaption
        card.addView(sizeCaption, matchWrap())
        card.addView(
            makeSlider(Prefs.SIZE_MIN, Prefs.SIZE_MAX, Prefs.sizeDp(this)) { v ->
                Prefs.setSizeDp(this, v)
                sizeCaption.text = "Размер: $v dp"
                updatePreview()
            },
            matchWrap()
        )

        card.addView(spacer(6), matchWrap())
        val alphaCaption = label("Прозрачность: ${Prefs.alphaPercent(this)}%", 14f, TEXT)
        alphaValue = alphaCaption
        card.addView(alphaCaption, matchWrap())
        card.addView(
            makeSlider(Prefs.ALPHA_MIN, Prefs.ALPHA_MAX, Prefs.alphaPercent(this)) { v ->
                Prefs.setAlphaPercent(this, v)
                alphaCaption.text = "Прозрачность: $v%"
                updatePreview()
            },
            matchWrap()
        )

        card.addView(spacer(10), matchWrap())
        val line = LinearLayout(this)
        line.orientation = LinearLayout.HORIZONTAL
        line.gravity = Gravity.CENTER_VERTICAL

        val pv = View(this)
        preview = pv
        line.addView(pv)

        val hint = label("Так кружок выглядит на экране", 12f, MUTED)
        hint.setPadding(dp(12), 0, 0, 0)
        line.addView(hint)

        card.addView(line, matchWrap())
        updatePreview()
    }

    private fun buildHowTo(root: LinearLayout) {
        val card = section(root, "Как пользоваться")
        card.addView(
            label(
                "1. Включите разрешение на показ поверх других приложений.\n" +
                    "2. Включите Shizuku (карточка 2) — это главное: без него управление в игре будет рваться.\n" +
                    "3. Включите «Показывать кружок».\n" +
                    "4. Откройте Minecraft. Кружок — зелёный круг, на его правом нижнем " +
                    "краю зелёная лапка.\n" +
                    "5. Тяните за лапку — кружок переедет. Поставьте ЦЕНТР кружка " +
                    "на кнопку удара.\n" +
                    "6. Зажмите лапку и держите — пойдут клики, кружок станет красным. " +
                    "Второй рукой спокойно ходите, прыгайте и крутите камеру.\n" +
                    "7. Отпустите лапку — клики прекратятся.",
                13f,
                TEXT_SOFT
            ),
            matchWrap()
        )
    }

    // ------------------------------------------------------------------ части

    private fun section(root: LinearLayout, title: String): LinearLayout {
        val card = LinearLayout(this)
        card.orientation = LinearLayout.VERTICAL
        card.background = rounded(CARD, 18)
        val pad = dp(16)
        card.setPadding(pad, pad, pad, pad)

        val lp = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )
        lp.bottomMargin = dp(14)
        card.layoutParams = lp

        card.addView(label(title, 13f, GREEN, bold = true), matchWrap())
        card.addView(spacer(10), matchWrap())

        root.addView(card)
        return card
    }

    private fun addPermissionRow(
        card: LinearLayout,
        title: String,
        buttonText: String,
        onClick: () -> Unit
    ): TextView {
        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        row.gravity = Gravity.CENTER_VERTICAL

        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL
        col.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        col.addView(label(title, 14f, TEXT), matchWrap())

        val status = label("✕ Не разрешено", 12f, RED)
        col.addView(status, matchWrap())

        val btn = Button(this)
        btn.text = buttonText
        btn.textSize = 12f
        btn.isAllCaps = false
        btn.background = rounded(GREEN, 12)
        btn.backgroundTintList = ColorStateList.valueOf(Color.TRANSPARENT)
        btn.setTextColor(DARK_TEXT)
        btn.setOnClickListener { onClick() }

        row.addView(col)
        row.addView(btn)
        card.addView(row, matchWrap())
        return status
    }

    private fun switchRow(
        title: String,
        subtitle: String,
        initial: Boolean,
        onChange: (Boolean) -> Unit
    ): LinearLayout {
        val row = LinearLayout(this)
        row.orientation = LinearLayout.HORIZONTAL
        row.gravity = Gravity.CENTER_VERTICAL

        val col = LinearLayout(this)
        col.orientation = LinearLayout.VERTICAL
        col.layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        col.addView(label(title, 15f, TEXT), matchWrap())
        col.addView(label(subtitle, 11f, MUTED), matchWrap())

        val sw = Switch(this)
        sw.isChecked = initial
        sw.setOnCheckedChangeListener { _: CompoundButton, on: Boolean -> onChange(on) }

        row.addView(col)
        row.addView(sw)
        return row
    }

    private fun makeSlider(min: Int, max: Int, initial: Int, onChange: (Int) -> Unit): SeekBar {
        val sb = SeekBar(this)
        sb.max = (max - min).coerceAtLeast(1)
        sb.progress = (initial - min).coerceIn(0, sb.max)
        sb.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar?, progress: Int, fromUser: Boolean) {
                onChange(progress + min)
            }

            override fun onStartTrackingTouch(bar: SeekBar?) {}

            override fun onStopTrackingTouch(bar: SeekBar?) {}
        })
        return sb
    }

    private fun actionButton(
        text: String,
        bgColor: Int,
        textColor: Int,
        filled: Boolean,
        onClick: () -> Unit
    ): Button {
        val b = Button(this)
        b.text = text
        b.textSize = 14f
        b.isAllCaps = false
        b.background = if (filled) rounded(bgColor, 14) else outlined(14)
        b.backgroundTintList = ColorStateList.valueOf(Color.TRANSPARENT)
        b.setTextColor(textColor)
        b.setOnClickListener { onClick() }
        return b
    }

    private fun label(text: String, size: Float, color: Int, bold: Boolean = false): TextView {
        val t = TextView(this)
        t.text = text
        t.setTextSize(size)
        t.setTextColor(color)
        if (bold) t.setTypeface(Typeface.DEFAULT_BOLD)
        return t
    }

    private fun spacer(px: Int): View {
        val v = View(this)
        v.layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            dp(px)
        )
        return v
    }

    private fun matchWrap(): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT
        )

    private fun updateTapButtons() {
        tapButtons.forEach { b ->
            val selected = b.text.toString().toIntOrNull() == tapMs
            b.background = rounded(if (selected) GREEN else CARD_DARK, 12)
            b.backgroundTintList = ColorStateList.valueOf(Color.TRANSPARENT)
            b.setTextColor(if (selected) DARK_TEXT else TEXT)
        }
        tapLabel?.text = "Длительность тапа: $tapMs мс"
    }

    private fun updatePreview() {
        val v = preview ?: return
        val side = dp((Prefs.sizeDp(this) / 2).coerceAtLeast(18))
        v.layoutParams = LinearLayout.LayoutParams(side, side)

        val bg = GradientDrawable()
        bg.shape = GradientDrawable.OVAL
        bg.setColor(Color.parseColor("#CC1B5E20"))
        bg.setStroke(dp(3), GREEN)
        v.background = bg
        v.alpha = Prefs.alphaPercent(this) / 100f
        v.requestLayout()
    }

    private var suppressSwitch = false

    private fun refreshStatus() {
        val overlayPerm = Permissions.canDrawOverlays(this)
        statusOverlay?.text = if (overlayPerm) "✓ Разрешено" else "✕ Не разрешено"
        statusOverlay?.setTextColor(if (overlayPerm) GREEN else RED)

        val a11y = Permissions.isAccessibilityEnabled(this)
        statusA11y?.text = if (a11y) "✓ Разрешено" else "✕ Не разрешено"
        statusA11y?.setTextColor(if (a11y) GREEN else RED)

        // --- Shizuku ---
        val st = ShizukuInput.state(this)
        val (stText, stColor) = when (st) {
            ShizukuInput.State.READY -> "✓ Готово" to GREEN
            ShizukuInput.State.NO_PERMISSION -> "✕ Нет разрешения" to RED
            ShizukuInput.State.NOT_RUNNING -> "✕ Не запущен" to RED
            ShizukuInput.State.NOT_INSTALLED -> "✕ Не установлен" to MUTED
        }
        statusShizuku?.text = stText
        statusShizuku?.setTextColor(stColor)

        shizukuButton?.text = when (st) {
            ShizukuInput.State.READY -> "Проверить"
            ShizukuInput.State.NO_PERMISSION -> "Разрешить"
            ShizukuInput.State.NOT_RUNNING -> "Открыть Shizuku"
            ShizukuInput.State.NOT_INSTALLED -> "Установить"
        }

        // --- выбранный способ ввода: подсвечиваем кнопку и пишем фактический путь ---
        val chosen = Prefs.inputMethod(this)
        styleChoice(methodShizukuButton, chosen == Prefs.METHOD_SHIZUKU)
        styleChoice(methodA11yButton, chosen == Prefs.METHOD_ACCESSIBILITY)

        val status = ShizukuInput.status(this)
        val active = status.activeLabel
        methodText?.text = "Способ ввода: $active"
        methodText?.setTextColor(
            when (status.active) {
                ShizukuInput.Method.BINDER, ShizukuInput.Method.SHELL -> GREEN
                ShizukuInput.Method.ACCESSIBILITY -> Color.parseColor("#FFFFB300")
                ShizukuInput.Method.NONE -> RED
            }
        )

        // --- пошаговый статус ---
        setStep(stepInstalled, status.installed)
        setStep(stepRunning, status.binderAlive)
        setStep(stepPermission, status.permission)
        setStep(stepBinder, status.binderWorks)
        setStep(stepShell, status.shellWorks)

        val on = Prefs.overlayEnabled(this)
        overlayState?.text = if (on) "Включён" else "Выключен"
        overlayState?.setTextColor(if (on) GREEN else MUTED)
        overlaySwitch?.let { sw ->
            if (sw.isChecked != on) {
                suppressSwitch = true
                sw.isChecked = on
                suppressSwitch = false
            }
        }

        val sent = AutoClickAccessibilityService.sentCount
        val cancelled = AutoClickAccessibilityService.cancelledCount
        counters?.text = "Отправлено: $sent    Отменено: $cancelled"
        counters?.setTextColor(if (sent > 0) GREEN else MUTED)

        val err = AutoClickAccessibilityService.lastError ?: ShizukuInput.lastError
        val et = errorText ?: return
        if (err.isNullOrBlank()) {
            et.visibility = View.GONE
        } else {
            et.text = err
            et.visibility = View.VISIBLE
        }
    }

    /** Подсветка кнопки выбранного способа ввода. */
    private fun styleChoice(b: Button?, selected: Boolean) {
        if (b == null) return
        b.background = rounded(if (selected) GREEN else CARD_DARK, 12)
        b.backgroundTintList = ColorStateList.valueOf(Color.TRANSPARENT)
        b.setTextColor(if (selected) DARK_TEXT else TEXT)
    }

    /** Пошаговый статус: true — ✓, false — ✕, null — ещё не проверяли. */
    private fun setStep(t: TextView?, ok: Boolean?) {
        if (t == null) return
        when (ok) {
            true -> {
                t.text = "✓"
                t.setTextColor(GREEN)
            }

            false -> {
                t.text = "✕"
                t.setTextColor(RED)
            }

            null -> {
                t.text = "—"
                t.setTextColor(MUTED)
            }
        }
    }

    private fun openOverlaySettings() {
        runCatching { startActivity(Permissions.overlaySettingsIntent(this)) }
    }

    /** Кнопка Shizuku делает ровно тот шаг, который нужен сейчас. */
    private fun onShizukuButton() {
        when (ShizukuInput.state(this)) {
            ShizukuInput.State.READY -> {
                ShizukuInput.reset()
                refreshStatus()
            }

            ShizukuInput.State.NO_PERMISSION -> ShizukuInput.requestPermission()

            ShizukuInput.State.NOT_RUNNING -> openShizukuApp()

            ShizukuInput.State.NOT_INSTALLED -> openShizukuInstall()
        }
    }

    private fun openShizukuApp() {
        val ok = runCatching {
            startActivity(
                packageManager.getLaunchIntentForPackage(ShizukuInput.SHIZUKU_PACKAGE)
                    ?: throw IllegalStateException("no launch intent")
            )
        }.isSuccess
        if (!ok) openShizukuInstall()
    }

    private fun openShizukuInstall() {
        runCatching {
            startActivity(
                android.content.Intent(
                    android.content.Intent.ACTION_VIEW,
                    android.net.Uri.parse("https://shizuku.rikka.app/download/")
                )
            )
        }
    }

    private fun openA11ySettings() {
        val ok = runCatching {
            startActivity(Permissions.appAccessibilityDetailsIntent(this))
        }.isSuccess
        if (!ok) runCatching { startActivity(Permissions.accessibilitySettingsIntent()) }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private fun rounded(color: Int, radiusDp: Int): GradientDrawable {
        val d = GradientDrawable()
        d.shape = GradientDrawable.RECTANGLE
        d.cornerRadius = dp(radiusDp).toFloat()
        d.setColor(color)
        return d
    }

    private fun outlined(radiusDp: Int): GradientDrawable {
        val d = GradientDrawable()
        d.shape = GradientDrawable.RECTANGLE
        d.cornerRadius = dp(radiusDp).toFloat()
        d.setColor(Color.TRANSPARENT)
        d.setStroke(dp(1), Color.parseColor("#FF3A454F"))
        return d
    }

    /** Квадрат-цель: показывает, доходят ли синтетические нажатия. */
    private class TargetBox(ctx: Context) : View(ctx) {

        private val border = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = ctx.resources.displayMetrics.density * 2f
            color = Color.parseColor("#FF7CFC00")
        }
        private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            color = Color.parseColor("#FF0E1A0E")
        }
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.parseColor("#FF7CFC00")
            textAlign = Paint.Align.CENTER
            isFakeBoldText = true
        }
        private val box = RectF()
        private var hits = 0

        fun getScreenRect(out: Rect) {
            val loc = IntArray(2)
            getLocationOnScreen(loc)
            out.set(loc[0], loc[1], loc[0] + width, loc[1] + height)
        }

        fun resetHits() {
            hits = 0
            invalidate()
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            if (event.actionMasked == MotionEvent.ACTION_DOWN) {
                hits++
                invalidate()
                performClick()
                return true
            }
            return true
        }

        override fun performClick(): Boolean {
            super.performClick()
            return true
        }

        override fun onDraw(canvas: Canvas) {
            val radius = resources.displayMetrics.density * 14f
            val inset = border.strokeWidth / 2f
            box.set(inset, inset, width - inset, height - inset)
            canvas.drawRoundRect(box, radius, radius, fillPaint)
            canvas.drawRoundRect(box, radius, radius, border)

            textPaint.textSize = resources.displayMetrics.density * 22f
            canvas.drawText(
                "Попаданий: $hits",
                width / 2f,
                height / 2f + textPaint.textSize / 3f,
                textPaint
            )
        }
    }

    companion object {
        private val BG = Color.parseColor("#FF101418")
        private val CARD = Color.parseColor("#FF1B2126")
        private val CARD_DARK = Color.parseColor("#FF2C353D")
        private val GREEN = Color.parseColor("#FF7CFC00")
        private val RED = Color.parseColor("#FFFF8A80")
        private val MUTED = Color.parseColor("#FF9AA6B2")
        private val TEXT = Color.parseColor("#FFE8EDF2")
        private val TEXT_SOFT = Color.parseColor("#FFC7D0D9")
        private val DARK_TEXT = Color.parseColor("#FF0B1A00")
    }
}
