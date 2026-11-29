package com.teamily.mcautoclicker

import android.content.Context
import android.content.SharedPreferences

/**
 * Настройки приложения. Хранятся в SharedPreferences, читаются экраном и оверлеем.
 */
object Prefs {

    private const val FILE = "mc_autoclicker_prefs"

    const val KEY_CPS = "cps"
    const val KEY_SIZE = "size_dp"
    const val KEY_ALPHA = "alpha"
    const val KEY_OVERLAY = "overlay_enabled"
    const val KEY_X = "pos_x"
    const val KEY_Y = "pos_y"
    const val KEY_TAP_MS = "tap_ms"
    const val KEY_HOLD_MODE = "hold_mode"
    const val KEY_TOGGLE = "toggle_mode"
    const val KEY_USE_SHIZUKU = "use_shizuku"
    const val KEY_INPUT_METHOD = "input_method"

    /** Способы ввода. */
    const val METHOD_SHIZUKU = "shizuku"
    const val METHOD_ACCESSIBILITY = "accessibility"

    const val CPS_MIN = 1
    const val CPS_MAX = 20
    const val SIZE_MIN = 44
    const val SIZE_MAX = 140
    const val ALPHA_MIN = 20
    const val ALPHA_MAX = 100

    /** Допустимые длительности одного тапа, мс. */
    val TAP_OPTIONS = intArrayOf(30, 50, 80, 120)

    /** Доступ к самому SharedPreferences — нужен для слушателя изменений в оверлее. */
    fun raw(ctx: Context): SharedPreferences =
        ctx.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)

    private fun sp(ctx: Context): SharedPreferences = raw(ctx)

    fun cps(ctx: Context): Int = sp(ctx).getInt(KEY_CPS, 8).coerceIn(CPS_MIN, CPS_MAX)

    fun setCps(ctx: Context, v: Int) {
        sp(ctx).edit().putInt(KEY_CPS, v.coerceIn(CPS_MIN, CPS_MAX)).apply()
    }

    fun sizeDp(ctx: Context): Int = sp(ctx).getInt(KEY_SIZE, 68).coerceIn(SIZE_MIN, SIZE_MAX)

    fun setSizeDp(ctx: Context, v: Int) {
        sp(ctx).edit().putInt(KEY_SIZE, v.coerceIn(SIZE_MIN, SIZE_MAX)).apply()
    }

    /** Прозрачность в процентах: 100 = полностью непрозрачный. */
    fun alphaPercent(ctx: Context): Int =
        sp(ctx).getInt(KEY_ALPHA, 80).coerceIn(ALPHA_MIN, ALPHA_MAX)

    fun setAlphaPercent(ctx: Context, v: Int) {
        sp(ctx).edit().putInt(KEY_ALPHA, v.coerceIn(ALPHA_MIN, ALPHA_MAX)).apply()
    }

    fun overlayEnabled(ctx: Context): Boolean = sp(ctx).getBoolean(KEY_OVERLAY, false)

    fun setOverlayEnabled(ctx: Context, v: Boolean) {
        sp(ctx).edit().putBoolean(KEY_OVERLAY, v).apply()
    }

    /** Позиция кружка в пикселях; -1 = ещё не задана. */
    fun posX(ctx: Context): Int = sp(ctx).getInt(KEY_X, -1)
    fun posY(ctx: Context): Int = sp(ctx).getInt(KEY_Y, -1)

    fun setPos(ctx: Context, x: Int, y: Int) {
        sp(ctx).edit().putInt(KEY_X, x).putInt(KEY_Y, y).apply()
    }

    /** Длительность одного тапа, мс. По умолчанию 50 — Minecraft не всегда засчитывает 30. */
    fun tapMs(ctx: Context): Int {
        val v = sp(ctx).getInt(KEY_TAP_MS, 50)
        return if (TAP_OPTIONS.contains(v)) v else 50
    }

    fun setTapMs(ctx: Context, v: Int) {
        sp(ctx).edit().putInt(KEY_TAP_MS, v).apply()
    }

    /** Режим «удержание»: один длинный жест вместо серии коротких тапов. */
    fun holdMode(ctx: Context): Boolean = sp(ctx).getBoolean(KEY_HOLD_MODE, true)

    fun setHoldMode(ctx: Context, v: Boolean) {
        sp(ctx).edit().putBoolean(KEY_HOLD_MODE, v).apply()
    }

    /**
     * Режим «по нажатию»: одно касание лапки включает клики, второе — выключает.
     * Запасной вариант для телефонов, где физическое касание экрана
     * отменяет синтетические жесты.
     */
    fun toggleMode(ctx: Context): Boolean = sp(ctx).getBoolean(KEY_TOGGLE, false)

    fun setToggleMode(ctx: Context, v: Boolean) {
        sp(ctx).edit().putBoolean(KEY_TOGGLE, v).apply()
    }

    /**
     * Выбранный пользователем способ ввода.
     *
     * Раньше здесь был только boolean `use_shizuku`, и он нигде не влиял на то, каким путём
     * реально уходят клики: [ShizukuInput.method] его вообще не читал. Теперь способ хранится
     * явной строкой, и его читают и экран, и оверлей.
     */
    fun inputMethod(ctx: Context): String {
        val p = sp(ctx)
        val stored = p.getString(KEY_INPUT_METHOD, null)
        if (stored == METHOD_SHIZUKU || stored == METHOD_ACCESSIBILITY) return stored
        // Миграция со старого boolean-ключа: если его нет — по умолчанию Shizuku.
        return if (p.getBoolean(KEY_USE_SHIZUKU, true)) METHOD_SHIZUKU else METHOD_ACCESSIBILITY
    }

    fun setInputMethod(ctx: Context, v: String) {
        val safe = if (v == METHOD_ACCESSIBILITY) METHOD_ACCESSIBILITY else METHOD_SHIZUKU
        sp(ctx).edit()
            .putString(KEY_INPUT_METHOD, safe)
            .putBoolean(KEY_USE_SHIZUKU, safe == METHOD_SHIZUKU)
            .apply()
    }

    /** Выбран ли Shizuku. */
    fun useShizuku(ctx: Context): Boolean = inputMethod(ctx) == METHOD_SHIZUKU

    fun setUseShizuku(ctx: Context, v: Boolean) {
        setInputMethod(ctx, if (v) METHOD_SHIZUKU else METHOD_ACCESSIBILITY)
    }
}
