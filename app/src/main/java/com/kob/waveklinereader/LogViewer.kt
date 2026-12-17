package com.kob.waveklinereader

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/**
 * Full-screen viewer for the advanced-mode communication log (v1.35).
 *
 * Opened by tapping the small log box (or its "ขยาย" button). It shows the
 * same text as MainActivity.tvLog in a big, scrollable, selectable TextView and
 * is kept live: MainActivity.log() forwards every new line to [append], and
 * the viewer only auto-follows the newest line if the user is already at the
 * bottom (so scrolling up to read old lines is never interrupted).
 * The system Back button closes it.
 */
class LogViewer(
    private val ctx: Context,
    private val theme: KobTheme,
    initialText: CharSequence,
    private val onCopy: () -> Unit,
    private val onClear: () -> Unit,
    private val onClosed: () -> Unit
) {
    private val dialog = Dialog(ctx, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
    private val scroll = ScrollView(ctx)
    private val tv = TextView(ctx)

    val isShowing: Boolean get() = dialog.isShowing

    private fun px(dp: Int) = (dp * ctx.resources.displayMetrics.density).toInt()

    private fun button(text: String, filled: Boolean, onClick: () -> Unit): Button {
        val accent = theme[Slot.ACCENT]
        return Button(ctx).apply {
            this.text = text
            isAllCaps = false
            textSize = 12.5f
            setTypeface(typeface, Typeface.BOLD)
            stateListAnimator = null
            minHeight = px(36)
            minimumHeight = px(36)
            minWidth = 0
            minimumWidth = 0
            setPadding(px(14), 0, px(14), 0)
            setTextColor(if (filled) KobStyler.onColor(accent) else 0xFFE8EAED.toInt())
            background = GradientDrawable().apply {
                cornerRadius = px(10).toFloat()
                if (filled) setColor(accent) else {
                    setColor(Color.TRANSPARENT)
                    setStroke(px(1), 0xFF8B95A1.toInt())
                }
            }
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = px(8) }
            setOnClickListener { onClick() }
        }
    }

    init {
        dialog.requestWindowFeature(Window.FEATURE_NO_TITLE)

        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF0B0E13.toInt())
            fitsSystemWindows = true
            setPadding(px(12), px(8), px(12), px(8))
        }

        val header = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(0, 0, 0, px(8))
        }
        header.addView(TextView(ctx).apply {
            text = "Log การสื่อสาร (hex)"
            textSize = 15f
            setTypeface(typeface, Typeface.BOLD)
            setTextColor(0xFFE8EAED.toInt())
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        })
        header.addView(button("↓ ล่างสุด", false) { scrollToBottom() })
        header.addView(button("คัดลอก", false) { onCopy() })
        header.addView(button("ล้าง", false) { onClear() })
        header.addView(button("ปิด", true) { dialog.dismiss() })
        root.addView(header)

        tv.apply {
            typeface = Typeface.MONOSPACE
            textSize = 13f
            setTextColor(0xFF8FDC9A.toInt())
            setTextIsSelectable(true)
            text = initialText
        }
        scroll.apply {
            isVerticalScrollBarEnabled = true
            isFillViewport = true
            setPadding(px(12), px(10), px(12), px(10))
            background = GradientDrawable().apply {
                setColor(0xFF0B0E13.toInt())
                cornerRadius = px(10).toFloat()
                setStroke(px(1), 0xFF343B46.toInt())
            }
            addView(tv, ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
            ))
        }
        root.addView(scroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
        ))

        dialog.setContentView(root)
        dialog.window?.setLayout(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        )
        dialog.window?.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        dialog.setOnDismissListener { onClosed() }
    }

    fun show() {
        dialog.show()
        scrollToBottom()
    }

    fun dismiss() {
        if (dialog.isShowing) dialog.dismiss()
    }

    fun scrollToBottom() {
        scroll.post { scroll.fullScroll(View.FOCUS_DOWN) }
    }

    /** Mirrors one new log line; [fullText] is only used when the main log was trimmed. */
    fun append(line: String, trimmed: Boolean, fullText: CharSequence) {
        val wasNearBottom = !scroll.canScrollVertically(1)
        if (trimmed) tv.text = fullText else tv.append("\n$line")
        if (wasNearBottom) scrollToBottom()
    }

    fun setText(text: CharSequence) {
        tv.text = text
    }
}
