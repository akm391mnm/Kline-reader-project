package com.kob.waveklinereader

import android.content.ComponentName
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Outline
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.GridLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.core.content.res.ResourcesCompat

// Lets the user pick the launcher icon from inside the app. Every icon in
// APP_ICONS is an <activity-alias> in the manifest; exactly one is enabled.
object AppIconPicker {
    private const val COLUMNS = 4

    private fun px(ctx: Context, dp: Int) = (dp * ctx.resources.displayMetrics.density).toInt()

    private fun component(ctx: Context, def: AppIconDef) =
        ComponentName(ctx.packageName, "com.kob.waveklinereader." + def.alias)

    // Index of the alias that is currently the launcher entry.
    fun currentIndex(ctx: Context): Int {
        val pm = ctx.packageManager
        for ((i, d) in APP_ICONS.withIndex()) {
            if (pm.getComponentEnabledSetting(component(ctx, d)) == PackageManager.COMPONENT_ENABLED_STATE_ENABLED) return i
        }
        // Nothing explicitly enabled yet: the manifest default (first alias) is active.
        return 0
    }

    // Enables the chosen alias first, then disables the rest, so there is
    // never a moment without a launcher entry.
    private fun select(ctx: Context, index: Int) {
        val pm = ctx.packageManager
        pm.setComponentEnabledSetting(
            component(ctx, APP_ICONS[index]),
            PackageManager.COMPONENT_ENABLED_STATE_ENABLED,
            PackageManager.DONT_KILL_APP
        )
        for ((i, d) in APP_ICONS.withIndex()) {
            if (i == index) continue
            pm.setComponentEnabledSetting(
                component(ctx, d),
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
                PackageManager.DONT_KILL_APP
            )
        }
    }

    fun build(ctx: Context, container: LinearLayout, theme: KobTheme) {
        container.removeAllViews()
        val current = currentIndex(ctx)
        val grid = GridLayout(ctx).apply { columnCount = COLUMNS }
        for ((i, def) in APP_ICONS.withIndex()) {
            val selected = i == current
            val cell = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER_HORIZONTAL
                setPadding(px(ctx, 4), px(ctx, 6), px(ctx, 4), px(ctx, 6))
                background = GradientDrawable().apply {
                    cornerRadius = px(ctx, 14).toFloat()
                    if (selected) {
                        setColor(theme.fieldBg)
                        setStroke(px(ctx, 2), theme[Slot.ACCENT])
                    } else {
                        setColor(android.graphics.Color.TRANSPARENT)
                    }
                }
            }
            val iv = ImageView(ctx).apply {
                setImageDrawable(ResourcesCompat.getDrawable(ctx.resources, def.mipmap, ctx.theme))
                scaleType = ImageView.ScaleType.FIT_CENTER
                clipToOutline = true
                outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(v: View, o: Outline) {
                        o.setRoundRect(0, 0, v.width, v.height, v.width * 0.24f)
                    }
                }
            }
            cell.addView(iv, LinearLayout.LayoutParams(px(ctx, 58), px(ctx, 58)))
            cell.addView(TextView(ctx).apply {
                text = def.label.substringAfter(" · ")
                textSize = 10.5f
                gravity = Gravity.CENTER
                maxLines = 1
                setTextColor(if (selected) theme[Slot.ACCENT] else theme[Slot.SUB])
                setPadding(0, px(ctx, 4), 0, 0)
            })
            cell.setOnClickListener {
                if (i == currentIndex(ctx)) return@setOnClickListener
                AlertDialog.Builder(ctx)
                    .setTitle("เปลี่ยนไอคอนแอป")
                    .setMessage("เปลี่ยนเป็นแบบ ${def.label}?\n\nบางเครื่องไอคอนบนหน้าจอโฮมจะเปลี่ยนช้าไม่กี่วินาที หรือแอปอาจปิดไปแวบหนึ่ง และอาจต้องลากไอคอนมาวางใหม่")
                    .setNegativeButton("ยกเลิก", null)
                    .setPositiveButton("เปลี่ยน") { _, _ ->
                        try {
                            select(ctx, i)
                            Toast.makeText(ctx, "เปลี่ยนไอคอนแล้ว", Toast.LENGTH_SHORT).show()
                            build(ctx, container, theme)
                        } catch (e: Exception) {
                            Toast.makeText(ctx, "เปลี่ยนไอคอนไม่สำเร็จ: ${e.message}", Toast.LENGTH_LONG).show()
                        }
                    }
                    .show()
            }
            grid.addView(cell, GridLayout.LayoutParams(
                GridLayout.spec(GridLayout.UNDEFINED, 1),
                GridLayout.spec(GridLayout.UNDEFINED, 1, 1f)
            ).apply {
                width = 0
                setMargins(px(ctx, 3), px(ctx, 3), px(ctx, 3), px(ctx, 3))
            })
        }
        container.addView(grid, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
    }
}
