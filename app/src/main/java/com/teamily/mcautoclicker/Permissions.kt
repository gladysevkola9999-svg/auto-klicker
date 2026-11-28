package com.teamily.mcautoclicker

import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.provider.Settings
import android.text.TextUtils
import android.view.accessibility.AccessibilityManager
import android.accessibilityservice.AccessibilityServiceInfo

/** Вспомогательные проверки разрешений. */
object Permissions {

    /** Разрешён ли показ поверх других приложений. */
    fun canDrawOverlays(ctx: Context): Boolean = Settings.canDrawOverlays(ctx)

    /**
     * Включена ли наша служба спец. возможностей.
     *
     * Проверяем ДВА независимых источника:
     *  1) AccessibilityManager — то, что реально видит система (а не галочка);
     *  2) список ENABLED_ACCESSIBILITY_SERVICES — на случай, если менеджер ещё не обновился.
     * Плюс живой инстанс сервиса, если он уже поднят.
     */
    fun isAccessibilityEnabled(ctx: Context): Boolean {
        if (AutoClickAccessibilityService.isReady) return true

        val expected = "${ctx.packageName}/${AutoClickAccessibilityService::class.java.name}"

        val am = ctx.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
        if (am != null) {
            for (info in am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK)) {
                val id = info.id ?: continue
                if (id.equals(expected, ignoreCase = true)) return true
            }
        }

        val enabled = Settings.Secure.getString(
            ctx.contentResolver,
            Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES
        ) ?: return false

        val splitter = TextUtils.SimpleStringSplitter(':')
        splitter.setString(enabled)
        for (item in splitter) {
            if (item.equals(expected, ignoreCase = true)) return true
        }
        return false
    }

    fun overlaySettingsIntent(ctx: Context): Intent =
        Intent(
            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
            android.net.Uri.parse("package:${ctx.packageName}")
        )

    fun accessibilitySettingsIntent(): Intent = Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)

    /**
     * Экран «Спец. возможности» именно для нашего приложения (Android 11+).
     *
     * ВАЖНО: константы `Settings.ACTION_ACCESSIBILITY_DETAILS_SETTINGS` в публичном SDK НЕТ —
     * она помечена @hide, поэтому обращение к ней даёт `Unresolved reference` при компиляции.
     * Используем ту же строку действия напрямую: на Android 11+ система её понимает,
     * а на более старых версиях просто откроется общий список служб (fallback в MainActivity).
     */
    fun appAccessibilityDetailsIntent(ctx: Context): Intent =
        Intent(ACTION_ACCESSIBILITY_DETAILS).apply {
            data = android.net.Uri.parse("package:${ctx.packageName}")
        }

    /** Строковое значение скрытой константы android.provider.Settings.ACTION_ACCESSIBILITY_DETAILS_SETTINGS. */
    private const val ACTION_ACCESSIBILITY_DETAILS = "android.settings.ACCESSIBILITY_DETAILS_SETTINGS"
}

/** Рисование кружка — вынесено отдельно, чтобы не мешать логике касаний. */
internal class RingPainter {

    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.parseColor("#CC1B5E20")
    }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = Color.parseColor("#FF7CFC00")
    }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = Color.WHITE
    }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textAlign = Paint.Align.CENTER
        isFakeBoldText = true
    }

    fun draw(
        canvas: Canvas,
        w: Int,
        h: Int,
        active: Boolean,
        cps: Int,
        alpha: Float = 1f,
        sticky: Boolean = false
    ) {
        if (w <= 0 || h <= 0) return

        val cx = w / 2f
        val cy = h / 2f
        val r = minOf(w, h) / 2f

        val a = (alpha.coerceIn(0f, 1f) * 255f).toInt()

        ring.strokeWidth = (r * 0.10f).coerceAtLeast(2f)
        ring.color = when {
            sticky -> Color.parseColor("#FFFFB300")
            active -> Color.parseColor("#FFFF5252")
            else -> Color.parseColor("#FF7CFC00")
        }
        fill.color = when {
            sticky -> Color.parseColor("#CC7A4F00")
            active -> Color.parseColor("#CCB71C1C")
            else -> Color.parseColor("#CC1B5E20")
        }
        ring.alpha = a
        fill.alpha = a
        dot.alpha = a
        label.alpha = a

        canvas.drawCircle(cx, cy, r - ring.strokeWidth / 2f, fill)
        canvas.drawCircle(cx, cy, r - ring.strokeWidth / 2f, ring)

        // Точка в центре — ровно туда уходит нажатие.
        canvas.drawCircle(cx, cy, (r * 0.12f).coerceAtLeast(2f), dot)

        label.textSize = (r * 0.42f).coerceAtLeast(8f)
        canvas.drawText(if (sticky) "СТОП" else cps.toString(), cx, cy + r * 0.62f, label)
    }
}
