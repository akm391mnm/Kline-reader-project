package com.kob.waveklinereader

import android.app.Dialog
import android.content.Context
import android.content.SharedPreferences
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.SweepGradient
import android.graphics.drawable.Drawable
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.text.Editable
import android.text.TextWatcher
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.GridLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import androidx.core.graphics.ColorUtils

// Every customizable color. Order matters: PRESETS store their colors in this order.
enum class Slot(val key: String, val label: String, val group: Int) {
    BG("bg", "พื้นหลังแอป", 0),
    CARD("card", "การ์ด / กล่อง", 0),
    TEXT("text", "ตัวอักษรหลัก", 0),
    SUB("sub", "ตัวอักษรรอง", 0),
    DIVIDER("divider", "เส้นคั่น", 0),
    ACCENT("accent", "สีเน้น / ปุ่มหลัก", 0),
    RPM("rpm", "แถบ RPM", 1),
    TPS("tps", "แถบ TPS", 1),
    ECT("ect", "แถบ ECT", 1),
    IAT("iat", "แถบ IAT", 1),
    BATT("batt", "แถบแบตเตอรี่", 1),
    AFR_LEAN("afr_lean", "AFR ลีน (บาง)", 2),
    AFR_OK("afr_ok", "AFR ปกติ", 2),
    AFR_RICH("afr_rich", "AFR ริช (หนา)", 2);

    companion object {
        val groupTitles = listOf("พื้นผิว & ตัวอักษร", "สีแถบค่า", "สีตัวเลข AFR")
    }
}

class Preset(val name: String, val colors: IntArray)

private fun rgb(hex: Int): Int = (0xFF000000L or hex.toLong()).toInt()

val THEME_PRESETS: List<Preset> = listOf(
    // Slot order: BG, CARD, TEXT, SUB, DIVIDER, ACCENT, RPM, TPS, ECT, IAT, BATT, LEAN, OK, RICH
    Preset("กระดาษ (เดิม)", intArrayOf(
        rgb(0xE9E3D2), rgb(0xF4F0E6), rgb(0x1D1B16), rgb(0x6D6657), rgb(0xD9D2C3), rgb(0x2F6B3A),
        rgb(0xD2562B), rgb(0x2F6B3A), rgb(0xC28A1A), rgb(0x2D5F8A), rgb(0xB8860B),
        rgb(0x2196F3), rgb(0x4CAF50), rgb(0xF44336))),
    Preset("มิดไนท์", intArrayOf(
        rgb(0x0E1116), rgb(0x171B22), rgb(0xE8EAED), rgb(0x8B95A1), rgb(0x262C36), rgb(0x3DDC97),
        rgb(0xFF6B4A), rgb(0x3DDC97), rgb(0xFFB020), rgb(0x4DA3FF), rgb(0xF5C542),
        rgb(0x4DA3FF), rgb(0x3DDC97), rgb(0xFF5C5C))),
    Preset("AMOLED", intArrayOf(
        rgb(0x000000), rgb(0x0F0F13), rgb(0xFFFFFF), rgb(0x9AA0A6), rgb(0x1F1F26), rgb(0x00E5FF),
        rgb(0xFF3D71), rgb(0x00E676), rgb(0xFFC400), rgb(0x40C4FF), rgb(0xFFEA00),
        rgb(0x40C4FF), rgb(0x00E676), rgb(0xFF3D71))),
    Preset("เรซซิ่ง", intArrayOf(
        rgb(0x15110F), rgb(0x211A16), rgb(0xF5EDE6), rgb(0xA39385), rgb(0x33281F), rgb(0xFF6A1A),
        rgb(0xFF6A1A), rgb(0xFFB300), rgb(0xFF8A65), rgb(0x4FC3F7), rgb(0xFFD54F),
        rgb(0x4FC3F7), rgb(0x9CCC65), rgb(0xEF5350))),
    Preset("ฟ้าสว่าง", intArrayOf(
        rgb(0xE8F0F7), rgb(0xFFFFFF), rgb(0x10202E), rgb(0x5B7083), rgb(0xD5E1EC), rgb(0x1565C0),
        rgb(0xE64A19), rgb(0x2E7D32), rgb(0xF9A825), rgb(0x1565C0), rgb(0xEF6C00),
        rgb(0x1E88E5), rgb(0x43A047), rgb(0xE53935))),
    Preset("ซากุระ", intArrayOf(
        rgb(0xFBE8EE), rgb(0xFFF6F8), rgb(0x3A1F2B), rgb(0x8A6676), rgb(0xF0CFDA), rgb(0xD6336C),
        rgb(0xE8590C), rgb(0x2F9E44), rgb(0xF59F00), rgb(0x1C7ED6), rgb(0xE67700),
        rgb(0x339AF0), rgb(0x51CF66), rgb(0xE03131))),
    Preset("มิ้นต์", intArrayOf(
        rgb(0xE6F4EE), rgb(0xFFFFFF), rgb(0x0F2A20), rgb(0x5E7F70), rgb(0xCFE6DB), rgb(0x0CA678),
        rgb(0xF76707), rgb(0x0CA678), rgb(0xF59F00), rgb(0x1C7ED6), rgb(0xE67700),
        rgb(0x228BE6), rgb(0x40C057), rgb(0xFA5252))),
    Preset("ฮอนด้าแดง", intArrayOf(
        rgb(0xF2F2F2), rgb(0xFFFFFF), rgb(0x1B1B1B), rgb(0x6A6A6A), rgb(0xE0E0E0), rgb(0xD50000),
        rgb(0xD50000), rgb(0x1B1B1B), rgb(0xFF8F00), rgb(0x1565C0), rgb(0xF9A825),
        rgb(0x1E88E5), rgb(0x43A047), rgb(0xD50000))),
    Preset("โมโนโครม", intArrayOf(
        rgb(0xEDEDED), rgb(0xFFFFFF), rgb(0x111111), rgb(0x6B6B6B), rgb(0xDCDCDC), rgb(0x111111),
        rgb(0x333333), rgb(0x555555), rgb(0x777777), rgb(0x999999), rgb(0x444444),
        rgb(0x5B8DEF), rgb(0x4CAF50), rgb(0xE53935))),
    Preset("ป่าเขียว", intArrayOf(
        rgb(0x0F1A14), rgb(0x16251C), rgb(0xE3F1E7), rgb(0x84A08E), rgb(0x22382A), rgb(0x69DB7C),
        rgb(0xFF8A4C), rgb(0x69DB7C), rgb(0xFFD43B), rgb(0x4DABF7), rgb(0xFFE066),
        rgb(0x4DABF7), rgb(0x69DB7C), rgb(0xFF6B6B))),
    Preset("ทะเลลึก", intArrayOf(
        rgb(0x06161F), rgb(0x0C2430), rgb(0xDCF3FF), rgb(0x7FA6B8), rgb(0x153747), rgb(0x22D3EE),
        rgb(0xFF7A59), rgb(0x34D399), rgb(0xFBBF24), rgb(0x38BDF8), rgb(0xFACC15),
        rgb(0x38BDF8), rgb(0x34D399), rgb(0xF87171))),
    Preset("ช็อกโกแลต", intArrayOf(
        rgb(0x1E1410), rgb(0x2B1D17), rgb(0xF3E5DA), rgb(0xA58F7E), rgb(0x3E2B22), rgb(0xD9A066),
        rgb(0xE76F51), rgb(0xA7C957), rgb(0xF4A261), rgb(0x8ECAE6), rgb(0xE9C46A),
        rgb(0x8ECAE6), rgb(0xA7C957), rgb(0xE76F51))),
    Preset("ซันเซ็ต", intArrayOf(
        rgb(0x1A1020), rgb(0x281830), rgb(0xFFE9D6), rgb(0xB79A9A), rgb(0x3D2440), rgb(0xFF7A59),
        rgb(0xFF5E5B), rgb(0xFFB347), rgb(0xFFD166), rgb(0xC77DFF), rgb(0xFFC857),
        rgb(0x7AA2FF), rgb(0x8CE99A), rgb(0xFF5E5B))),
    Preset("ม่วงนีออน", intArrayOf(
        rgb(0x120B1F), rgb(0x1C1230), rgb(0xF1E9FF), rgb(0x9E8FBF), rgb(0x2E2150), rgb(0xB16CFF),
        rgb(0xFF4D94), rgb(0x5CFFB1), rgb(0xFFD166), rgb(0x5CC8FF), rgb(0xFFE45C),
        rgb(0x5CC8FF), rgb(0x5CFFB1), rgb(0xFF4D6D))),
    Preset("ไซเบอร์พังก์", intArrayOf(
        rgb(0x0A0A12), rgb(0x14141F), rgb(0xFFF7A8), rgb(0x8C88A8), rgb(0x2A2640), rgb(0xFCEE0A),
        rgb(0xFF2A6D), rgb(0x05D9E8), rgb(0xFCEE0A), rgb(0x05D9E8), rgb(0xFF9E00),
        rgb(0x05D9E8), rgb(0x7CFF6B), rgb(0xFF2A6D))),
    Preset("เมทริกซ์", intArrayOf(
        rgb(0x000A00), rgb(0x03140A), rgb(0xB6FFB6), rgb(0x4F9A5C), rgb(0x0B2A14), rgb(0x00FF41),
        rgb(0x00FF41), rgb(0x7CFF9B), rgb(0xC8FF00), rgb(0x00E5C3), rgb(0x9BFF00),
        rgb(0x00E5C3), rgb(0x00FF41), rgb(0xFF5555)))
)

class KobTheme(private val prefs: SharedPreferences) {
    private val c = IntArray(Slot.values().size)

    init {
        val d = THEME_PRESETS[0].colors
        for (s in Slot.values()) c[s.ordinal] = prefs.getInt("theme_" + s.key, d[s.ordinal])
    }

    operator fun get(s: Slot): Int = c[s.ordinal]

    // "RGB วิ่ง" animation, bit flags: 1 = accent color, 2 = gauge bars, 4 = card borders (0 = off)
    var rgbMode: Int = prefs.getInt("rgb_mode", 0)
    // 0 = slow, 1 = medium, 2 = fast
    var rgbSpeed: Int = prefs.getInt("rgb_speed", 1)

    fun saveRgb() {
        prefs.edit().putInt("rgb_mode", rgbMode).putInt("rgb_speed", rgbSpeed).apply()
    }

    fun setLive(s: Slot, v: Int) { c[s.ordinal] = v }

    fun save() {
        val e = prefs.edit()
        for (s in Slot.values()) e.putInt("theme_" + s.key, c[s.ordinal])
        e.apply()
    }

    fun applyPreset(p: Preset) {
        for (s in Slot.values()) c[s.ordinal] = p.colors[s.ordinal]
        save()
    }

    // Derived colors so the user only edits the main ones
    val fieldBg: Int get() = ColorUtils.blendARGB(this[Slot.CARD], this[Slot.TEXT], 0.07f)
    val track: Int get() = ColorUtils.blendARGB(this[Slot.CARD], this[Slot.TEXT], 0.10f)
    val danger: Int
        get() = if (ColorUtils.calculateLuminance(this[Slot.BG]) < 0.4) rgb(0xFF6B6B) else rgb(0xB3261E)
}

// Card background with an optional rainbow border that runs around the edge.
class RgbCardDrawable(
    private val fillColor: Int,
    private val radius: Float,
    private val strokeW: Float,
    private val value: Float
) : Drawable() {
    private val fillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = fillColor }
    private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = strokeW
    }
    private val rect = RectF()
    private val matrix = Matrix()
    private var shader: SweepGradient? = null
    var borderOn = false
    var angle = 0f

    override fun onBoundsChange(b: android.graphics.Rect) {
        val colors = IntArray(7) { Color.HSVToColor(floatArrayOf(it * 60f, 0.85f, value)) }
        shader = SweepGradient(b.exactCenterX(), b.exactCenterY(), colors, null)
        strokePaint.shader = shader
    }

    fun setRunning(on: Boolean, a: Float) {
        if (on == borderOn && a == angle) return
        borderOn = on
        angle = a
        invalidateSelf()
    }

    override fun draw(canvas: Canvas) {
        rect.set(bounds)
        canvas.drawRoundRect(rect, radius, radius, fillPaint)
        if (borderOn) {
            val sh = shader ?: return
            matrix.setRotate(angle, bounds.exactCenterX(), bounds.exactCenterY())
            sh.setLocalMatrix(matrix)
            val h = strokeW / 2f
            rect.inset(h, h)
            canvas.drawRoundRect(rect, radius - h, radius - h, strokePaint)
        }
    }

    override fun setAlpha(alpha: Int) {}
    override fun setColorFilter(cf: ColorFilter?) {}
    @Suppress("OVERRIDE_DEPRECATION")
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

object KobStyler {
    // Everything that follows the accent color registers a setter here while
    // the theme is applied; the RGB animation then just calls them each frame.
    val animTargets = ArrayList<(Int) -> Unit>()
    // Every card background, so the RGB border can run around all of them.
    val borderCards = ArrayList<RgbCardDrawable>()

    private fun dp(v: View, x: Float): Float = x * v.resources.displayMetrics.density

    fun onColor(fill: Int): Int =
        if (ColorUtils.calculateLuminance(fill) > 0.45) rgb(0x111111) else rgb(0xFFFFFF)

    private fun rounded(color: Int, radius: Float, stroke: Int? = null, strokePx: Int = 0): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setColor(color)
            cornerRadius = radius
            if (stroke != null) setStroke(strokePx, stroke)
        }

    private fun buttonBackground(
        v: View, fill: Int?, stroke: Int?, disabledFill: Int?, disabledStroke: Int?, ripple: Int
    ): Pair<android.graphics.drawable.Drawable, GradientDrawable> {
        val r = dp(v, 14f)
        val sw = dp(v, 2f).toInt()
        val normal = rounded(fill ?: Color.TRANSPARENT, r, stroke, sw)
        val states = StateListDrawable().apply {
            addState(
                intArrayOf(-android.R.attr.state_enabled),
                rounded(disabledFill ?: Color.TRANSPARENT, r, disabledStroke, sw)
            )
            addState(intArrayOf(), normal)
        }
        val mask = rounded(Color.WHITE, r)
        val ripd = RippleDrawable(ColorStateList.valueOf(ColorUtils.setAlphaComponent(ripple, 60)), states, mask)
        return Pair(ripd, normal)
    }

    private fun tonalLabel(t: KobTheme, accent: Int, fill: Int): Int =
        if (ColorUtils.calculateLuminance(accent) > 0.5 == ColorUtils.calculateLuminance(fill) > 0.5)
            t[Slot.TEXT] else accent

    private fun labelColors(disText: Int, label: Int) = ColorStateList(
        arrayOf(intArrayOf(-android.R.attr.state_enabled), intArrayOf()),
        intArrayOf(disText, label)
    )

    private fun styleButton(b: Button, t: KobTheme, kind: String) {
        val bg = t[Slot.BG]
        val disFill = ColorUtils.blendARGB(bg, t[Slot.TEXT], 0.18f)
        val disText = ColorUtils.blendARGB(bg, t[Slot.TEXT], 0.40f)
        val fill: Int?
        val stroke: Int?
        val label: Int
        val disStroke: Int?
        val disBg: Int?
        when (kind) {
            "btn_primary" -> {
                fill = t[Slot.ACCENT]; stroke = null; label = onColor(fill)
                disBg = disFill; disStroke = null
            }
            "btn_dark" -> {
                fill = t[Slot.TEXT]; stroke = null; label = onColor(fill)
                disBg = disFill; disStroke = null
            }
            "btn_tonal" -> {
                fill = ColorUtils.blendARGB(t[Slot.CARD], t[Slot.ACCENT], 0.18f); stroke = null
                label = tonalLabel(t, t[Slot.ACCENT], fill)
                disBg = ColorUtils.blendARGB(t[Slot.CARD], t[Slot.TEXT], 0.06f); disStroke = null
            }
            "btn_danger" -> {
                fill = null; stroke = t.danger; label = t.danger
                disBg = null; disStroke = disFill
            }
            else -> { // btn_outline
                fill = null; stroke = t[Slot.TEXT]; label = t[Slot.TEXT]
                disBg = null; disStroke = disFill
            }
        }
        val (bgDrawable, normal) = buttonBackground(b, fill, stroke, disBg, disStroke, label)
        b.background = bgDrawable
        b.setTextColor(labelColors(disText, label))
        if (kind == "btn_primary") {
            var lastLabel = label
            animTargets.add { c ->
                normal.setColor(c)
                val l = onColor(c)
                if (l != lastLabel) { lastLabel = l; b.setTextColor(labelColors(disText, l)) }
            }
        } else if (kind == "btn_tonal") {
            var lastLabel = label
            animTargets.add { c ->
                val f = ColorUtils.blendARGB(t[Slot.CARD], c, 0.18f)
                normal.setColor(f)
                val l = tonalLabel(t, c, f)
                if (l != lastLabel) { lastLabel = l; b.setTextColor(labelColors(disText, l)) }
            }
        }
    }

    private fun styleView(v: View, spec: String, t: KobTheme) {
        val parts = spec.split(":")
        val kind = parts[0]
        val num = parts.getOrNull(1)?.toFloatOrNull()
        when (kind) {
            "bg" -> v.setBackgroundColor(t[Slot.BG])
            "card" -> {
                val light = ColorUtils.calculateLuminance(t[Slot.BG]) > 0.5
                val d = RgbCardDrawable(t[Slot.CARD], dp(v, num ?: 20f), dp(v, 3f), if (light) 0.82f else 1f)
                v.background = d
                borderCards.add(d)
            }
            "accent_bg" -> {
                val d = rounded(t[Slot.ACCENT], dp(v, num ?: 2f))
                v.background = d
                animTargets.add { c -> d.setColor(c) }
            }
            "divider" -> v.setBackgroundColor(t[Slot.DIVIDER])
            "text" -> (v as? TextView)?.setTextColor(t[Slot.TEXT])
            "sub" -> (v as? TextView)?.setTextColor(t[Slot.SUB])
            "accent" -> (v as? TextView)?.let { tv ->
                tv.setTextColor(t[Slot.ACCENT])
                animTargets.add { c -> tv.setTextColor(c) }
            }
            "field" -> (v as? TextView)?.let {
                it.background = rounded(t.fieldBg, dp(v, 12f))
                it.setTextColor(t[Slot.TEXT])
                it.setHintTextColor(ColorUtils.setAlphaComponent(t[Slot.SUB], 170))
            }
            "btn_primary", "btn_dark", "btn_outline", "btn_tonal", "btn_danger" ->
                (v as? Button)?.let { styleButton(it, t, kind) }
        }
    }

    fun apply(root: View, t: KobTheme) {
        animTargets.clear()
        borderCards.clear()
        applyRec(root, t)
    }

    private fun applyRec(root: View, t: KobTheme) {
        (root.tag as? String)?.let { styleView(root, it, t) }
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) applyRec(root.getChildAt(i), t)
        }
    }

    fun styleBar(pb: ProgressBar, fill: Int, t: KobTheme) {
        pb.progressTintList = ColorStateList.valueOf(fill)
        val d = pb.progressDrawable.mutate()
        if (d is LayerDrawable) {
            (d.findDrawableByLayerId(android.R.id.background) as? GradientDrawable)?.setColor(t.track)
        }
    }
}

// ─────────────────────────── Editor dialogs ───────────────────────────
// The editor always uses its own neutral dark chrome (not the active theme) so
// it stays readable no matter which colors the user is trying out. It sits at
// the right edge with almost no dimming, so the dashboard behind it updates
// live as colors change.
object KobThemeEditor {
    private const val PANEL = 0xFF1E2229.toInt()
    private const val PANEL_TEXT = 0xFFE8EAED.toInt()
    private const val PANEL_SUB = 0xFF8B95A1.toInt()
    private const val PANEL_LINE = 0xFF343B46.toInt()

    private fun px(ctx: Context, dp: Int) = (dp * ctx.resources.displayMetrics.density).toInt()

    private fun hex(c: Int) = String.format("#%06X", c and 0xFFFFFF)

    private fun makeChip(ctx: Context, text: String, fill: Int, stroke: Int, textColor: Int): TextView =
        TextView(ctx).apply {
            this.text = text
            textSize = 12.5f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(textColor)
            setPadding(px(ctx, 14), px(ctx, 8), px(ctx, 14), px(ctx, 8))
            background = GradientDrawable().apply {
                setColor(fill)
                cornerRadius = px(ctx, 18).toFloat()
                setStroke(px(ctx, 2), stroke)
            }
        }

    private fun panelButton(ctx: Context, text: String, filled: Boolean, accent: Int, onClick: () -> Unit): Button =
        Button(ctx).apply {
            this.text = text
            isAllCaps = false
            textSize = 13f
            setTypeface(typeface, Typeface.BOLD)
            stateListAnimator = null
            minHeight = px(ctx, 40)
            minimumHeight = px(ctx, 40)
            setTextColor(if (filled) KobStyler.onColor(accent) else PANEL_TEXT)
            background = GradientDrawable().apply {
                cornerRadius = px(ctx, 12).toFloat()
                if (filled) setColor(accent) else {
                    setColor(Color.TRANSPARENT)
                    setStroke(px(ctx, 1), PANEL_SUB)
                }
            }
            setOnClickListener { onClick() }
        }

    private fun newPanelDialog(ctx: Context, widthDp: Int): Dialog {
        val d = Dialog(ctx)
        d.requestWindowFeature(Window.FEATURE_NO_TITLE)
        d.window?.apply {
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
            setLayout(px(ctx, widthDp), WindowManager.LayoutParams.WRAP_CONTENT)
            setGravity(Gravity.END or Gravity.CENTER_VERTICAL)
            setDimAmount(0.08f)
            attributes = attributes.apply { x = px(ctx, 10) }
        }
        return d
    }

    private fun panelBackground(ctx: Context) = GradientDrawable().apply {
        setColor(PANEL)
        cornerRadius = px(ctx, 20).toFloat()
        setStroke(px(ctx, 1), PANEL_LINE)
    }

    // Builds the whole color section inside [container] (a vertical
    // LinearLayout in the advanced panel). Rebuilt after every change so the
    // swatches and its own colors always match the active theme.
    fun build(ctx: Context, container: LinearLayout, theme: KobTheme, onChanged: () -> Unit) {
        container.removeAllViews()
        val textC = theme[Slot.TEXT]
        val subC = theme[Slot.SUB]

        fun changed(save: Boolean) {
            if (save) theme.save()
            onChanged()
            build(ctx, container, theme, onChanged)
        }

        // 1) Presets (4 per row)
        container.addView(TextView(ctx).apply {
            this.text = "ชุดสีสำเร็จรูป (${THEME_PRESETS.size} แบบ)"
            textSize = 12f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(theme[Slot.ACCENT])
            setPadding(0, 0, 0, px(ctx, 6))
        })
        val presetGrid = GridLayout(ctx).apply { columnCount = 4 }
        for (p in THEME_PRESETS) {
            val chip = makeChip(
                ctx, p.name, p.colors[Slot.CARD.ordinal], p.colors[Slot.ACCENT.ordinal], p.colors[Slot.TEXT.ordinal]
            )
            chip.gravity = Gravity.CENTER
            chip.maxLines = 1
            chip.textSize = 11.5f
            chip.setPadding(px(ctx, 6), px(ctx, 9), px(ctx, 6), px(ctx, 9))
            chip.setOnClickListener { theme.applyPreset(p); changed(false) }
            presetGrid.addView(chip, GridLayout.LayoutParams(
                GridLayout.spec(GridLayout.UNDEFINED, 1),
                GridLayout.spec(GridLayout.UNDEFINED, 1, 1f)
            ).apply {
                width = 0
                setMargins(px(ctx, 3), px(ctx, 3), px(ctx, 3), px(ctx, 3))
            })
        }
        container.addView(presetGrid)

        // 1b) RGB running effect
        fun toggleChip(label: String, selected: Boolean, onClick: () -> Unit): TextView {
            val fill = if (selected) theme[Slot.ACCENT] else theme.fieldBg
            return TextView(ctx).apply {
                this.text = label
                gravity = Gravity.CENTER
                textSize = 12.5f
                maxLines = 1
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(if (selected) KobStyler.onColor(fill) else textC)
                setPadding(px(ctx, 6), px(ctx, 10), px(ctx, 6), px(ctx, 10))
                background = GradientDrawable().apply {
                    setColor(fill)
                    cornerRadius = px(ctx, 12).toFloat()
                }
                setOnClickListener { onClick() }
            }
        }
        fun chipRow(labels: List<String>, current: Int, onPick: (Int) -> Unit): LinearLayout {
            val row = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
            labels.forEachIndexed { i, l ->
                row.addView(
                    toggleChip(l, i == current) { onPick(i) },
                    LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        if (i > 0) marginStart = px(ctx, 6)
                    }
                )
            }
            return row
        }

        val rgbBox = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(ctx, 12), px(ctx, 10), px(ctx, 12), px(ctx, 12))
            background = GradientDrawable().apply {
                setColor(theme.fieldBg)
                cornerRadius = px(ctx, 14).toFloat()
            }
        }
        rgbBox.addView(TextView(ctx).apply {
            this.text = "✨  เอฟเฟกต์ RGB วิ่ง"
            textSize = 12f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(theme[Slot.ACCENT])
        })
        rgbBox.addView(TextView(ctx).apply {
            this.text = "สีไล่เฉดวนเป็นสายรุ้งตลอดเวลา — เลือกได้หลายอย่างพร้อมกัน เช่น ขอบกล่อง = ไฟ RGB วิ่งรอบกล่องทุกอัน (ขณะเปิดอยู่ จะทับสีเน้น/สีแถบที่ตั้งไว้ ปิดแล้วกลับเป็นสีเดิม)"
            textSize = 11f
            setTextColor(subC)
            setPadding(0, px(ctx, 2), 0, px(ctx, 8))
        })
        val modeRow = LinearLayout(ctx).apply { orientation = LinearLayout.HORIZONTAL }
        val modeItems = listOf("ปิด" to 0, "สีเน้น/ปุ่ม" to 1, "แถบค่า" to 2, "ขอบกล่อง" to 4)
        modeItems.forEachIndexed { i, (label, bit) ->
            val selected = if (bit == 0) theme.rgbMode == 0 else (theme.rgbMode and bit) != 0
            modeRow.addView(
                toggleChip(label, selected) {
                    theme.rgbMode = if (bit == 0) 0 else theme.rgbMode xor bit
                    theme.saveRgb()
                    changed(false)
                },
                LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    if (i > 0) marginStart = px(ctx, 6)
                }
            )
        }
        rgbBox.addView(modeRow)
        rgbBox.addView(TextView(ctx).apply {
            this.text = "ความเร็ว"
            textSize = 11f
            setTextColor(subC)
            setPadding(0, px(ctx, 10), 0, px(ctx, 4))
        })
        rgbBox.addView(chipRow(
            listOf("ช้า", "ปานกลาง", "เร็ว"), theme.rgbSpeed
        ) { i ->
            theme.rgbSpeed = i
            theme.saveRgb()
            changed(false)
        })
        container.addView(rgbBox, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ).apply { topMargin = px(ctx, 12) })

        // 2) One box per category, side by side
        val cols = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, px(ctx, 14), 0, 0)
        }
        for (g in Slot.groupTitles.indices) {
            val box = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(px(ctx, 12), px(ctx, 10), px(ctx, 12), px(ctx, 8))
                background = GradientDrawable().apply {
                    setColor(theme.fieldBg)
                    cornerRadius = px(ctx, 14).toFloat()
                }
            }
            box.addView(TextView(ctx).apply {
                this.text = Slot.groupTitles[g]
                textSize = 12f
                setTypeface(typeface, Typeface.BOLD)
                setTextColor(theme[Slot.ACCENT])
                setPadding(0, 0, 0, px(ctx, 4))
            })
            for (s in Slot.values().filter { it.group == g }) {
                val cell = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, px(ctx, 6), 0, px(ctx, 6))
                }
                cell.addView(View(ctx).apply {
                    background = GradientDrawable().apply {
                        shape = GradientDrawable.OVAL
                        setColor(theme[s])
                        setStroke(px(ctx, 2), subC)
                    }
                    layoutParams = LinearLayout.LayoutParams(px(ctx, 28), px(ctx, 28)).apply {
                        marginEnd = px(ctx, 10)
                    }
                })
                val labels = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
                labels.addView(TextView(ctx).apply { this.text = s.label; textSize = 12.5f; setTextColor(textC) })
                labels.addView(TextView(ctx).apply { this.text = hex(theme[s]); textSize = 10.5f; setTextColor(subC) })
                cell.addView(labels)
                cell.setOnClickListener {
                    showColorPicker(ctx, s.label, theme[s]) { picked, done ->
                        theme.setLive(s, picked)
                        if (done) changed(true) else onChanged()
                    }
                }
                box.addView(cell)
            }
            cols.addView(box, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                if (g > 0) marginStart = px(ctx, 6)
                if (g < Slot.groupTitles.size - 1) marginEnd = px(ctx, 6)
            })
        }
        container.addView(cols)

        // 3) Reset
        container.addView(panelButton(ctx, "รีเซ็ตเป็นค่าเดิม (กระดาษ)", false, theme[Slot.ACCENT]) {
            theme.applyPreset(THEME_PRESETS[0]); changed(false)
        }.also { b ->
            b.setTextColor(textC)
            (b.background as? GradientDrawable)?.setStroke(px(ctx, 1), subC)
            b.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = px(ctx, 14) }
        })
    }

    // RGB sliders + hex field + quick swatches. onPick(color, done): done=true
    // when the user pressed OK (live drags report done=false).
    private fun showColorPicker(ctx: Context, title: String, initial: Int, onPick: (Int, Boolean) -> Unit) {
        val dialog = newPanelDialog(ctx, 400)
        var cur = initial or 0xFF000000.toInt()
        var updating = false

        val col = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(px(ctx, 18), px(ctx, 16), px(ctx, 18), px(ctx, 16))
            background = panelBackground(ctx)
        }
        col.addView(TextView(ctx).apply {
            text = title
            textSize = 16f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(PANEL_TEXT)
        })

        val previewRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, px(ctx, 10), 0, px(ctx, 6))
        }
        val preview = View(ctx)
        previewRow.addView(preview, LinearLayout.LayoutParams(px(ctx, 52), px(ctx, 52)).apply { marginEnd = px(ctx, 12) })
        val etHex = EditText(ctx).apply {
            setTextColor(PANEL_TEXT)
            textSize = 16f
            typeface = Typeface.MONOSPACE
            setSingleLine(true)
            inputType = android.text.InputType.TYPE_CLASS_TEXT or android.text.InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
            setPadding(px(ctx, 12), px(ctx, 8), px(ctx, 12), px(ctx, 8))
            background = GradientDrawable().apply { setColor(0xFF2A303A.toInt()); cornerRadius = px(ctx, 10).toFloat() }
        }
        previewRow.addView(etHex, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        col.addView(previewRow)

        val bars = arrayOfNulls<SeekBar>(3)
        val names = arrayOf("R", "G", "B")
        val tints = intArrayOf(0xFFFF5C5C.toInt(), 0xFF3DDC97.toInt(), 0xFF4DA3FF.toInt())

        fun refresh(fromHex: Boolean) {
            updating = true
            preview.background = GradientDrawable().apply {
                setColor(cur); cornerRadius = px(ctx, 12).toFloat(); setStroke(px(ctx, 1), PANEL_SUB)
            }
            if (!fromHex) {
                etHex.setText(hex(cur))
                etHex.setSelection(etHex.text.length)
            }
            bars[0]?.progress = Color.red(cur)
            bars[1]?.progress = Color.green(cur)
            bars[2]?.progress = Color.blue(cur)
            updating = false
        }

        for (i in 0..2) {
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            row.addView(TextView(ctx).apply {
                text = names[i]; textSize = 12f; setTextColor(PANEL_SUB)
            }, LinearLayout.LayoutParams(px(ctx, 18), ViewGroup.LayoutParams.WRAP_CONTENT))
            val sb = SeekBar(ctx).apply {
                max = 255
                progressTintList = ColorStateList.valueOf(tints[i])
                thumbTintList = ColorStateList.valueOf(tints[i])
                setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                    override fun onProgressChanged(s: SeekBar?, p: Int, fromUser: Boolean) {
                        if (updating || !fromUser) return
                        val r = bars[0]?.progress ?: 0
                        val g = bars[1]?.progress ?: 0
                        val b = bars[2]?.progress ?: 0
                        cur = Color.rgb(r, g, b)
                        refresh(false)
                        onPick(cur, false)
                    }
                    override fun onStartTrackingTouch(s: SeekBar?) {}
                    override fun onStopTrackingTouch(s: SeekBar?) {}
                })
            }
            bars[i] = sb
            row.addView(sb, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            col.addView(row)
        }

        etHex.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(e: Editable?) {
                if (updating) return
                val t = e.toString().trim().removePrefix("#")
                if (t.length == 6) {
                    val v = t.toIntOrNull(16) ?: return
                    cur = 0xFF000000.toInt() or v
                    refresh(true)
                    onPick(cur, false)
                }
            }
        })

        // Quick swatches
        val quick = intArrayOf(
            0xFFFFFFFF.toInt(), 0xFF000000.toInt(), 0xFFF44336.toInt(), 0xFFFF6A1A.toInt(),
            0xFFFFC400.toInt(), 0xFF4CAF50.toInt(), 0xFF00E5FF.toInt(), 0xFF2196F3.toInt(),
            0xFF7C4DFF.toInt(), 0xFFE91E63.toInt()
        )
        val swatchRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, px(ctx, 10), 0, px(ctx, 4))
        }
        for (q in quick) {
            swatchRow.addView(View(ctx).apply {
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL; setColor(q); setStroke(px(ctx, 1), PANEL_SUB)
                }
                setOnClickListener {
                    cur = q
                    refresh(false)
                    onPick(cur, false)
                }
            }, LinearLayout.LayoutParams(px(ctx, 26), px(ctx, 26)).apply { marginEnd = px(ctx, 8) })
        }
        col.addView(HorizontalScrollView(ctx).apply {
            isHorizontalScrollBarEnabled = false
            addView(swatchRow)
        })

        val btnRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, px(ctx, 12), 0, 0)
        }
        btnRow.addView(panelButton(ctx, "ยกเลิก", false, 0xFF3DDC97.toInt()) {
            onPick(initial, false)
            dialog.dismiss()
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginEnd = px(ctx, 6) })
        btnRow.addView(panelButton(ctx, "ตกลง", true, 0xFF3DDC97.toInt()) {
            onPick(cur, true)
            dialog.dismiss()
        }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply { marginStart = px(ctx, 6) })
        col.addView(btnRow)

        refresh(false)
        dialog.setContentView(col)
        dialog.show()
    }
}
