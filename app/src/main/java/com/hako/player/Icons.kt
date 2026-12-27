package com.hako.player

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.drawable.Drawable
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ReplacementSpan
import android.util.AttributeSet
import androidx.appcompat.widget.AppCompatTextView
import androidx.core.content.ContextCompat

/** Emoji yerine vektör simgeler: her cihazda aynı görünür, boyutu ve rengi yazıyı izler */
object Icons {
    fun text(ctx: Context, res: Int, label: CharSequence): CharSequence =
        ContextCompat.getDrawable(ctx, res)?.let { text(it, label) } ?: label

    fun text(icon: Drawable, label: CharSequence): CharSequence = SpannableStringBuilder("\uFFFC").append(label).apply {
        setSpan(IconSpan(icon.mutate(), if (label.isEmpty()) 0f else 0.5f), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    }

    private class IconSpan(val icon: Drawable, val gap: Float) : ReplacementSpan() {
        private fun size(p: Paint) = (p.textSize * 1.2f).toInt()
        override fun getSize(p: Paint, t: CharSequence?, s: Int, e: Int, fm: Paint.FontMetricsInt?): Int {
            if (fm != null) p.getFontMetricsInt(fm)
            return size(p) + (p.textSize * gap).toInt()
        }
        override fun draw(c: Canvas, t: CharSequence?, s: Int, e: Int, x: Float, top: Int, y: Int, bottom: Int, p: Paint) {
            val z = size(p)
            val m = p.fontMetrics
            icon.setBounds(0, 0, z, z)
            icon.setTint(p.color)
            c.save()
            c.translate(x, y + (m.ascent + m.descent) / 2 - z / 2f)
            icon.draw(c)
            c.restore()
        }
    }
}

/** android:drawableStart simgesini yazının hemen yanına koyar (ortalanmış düğmelerde kenara yapışmaz) */
class IconTextView(ctx: Context, attrs: AttributeSet?) : AppCompatTextView(ctx, attrs) {
    private var icon: Drawable? = null

    init {
        icon = compoundDrawablesRelative[0]
        setCompoundDrawablesRelative(null, null, null, null)
        text = text
    }

    override fun setText(t: CharSequence?, type: BufferType?) {
        val i = icon
        super.setText(if (i == null) t else Icons.text(i, t ?: ""), type)
    }
}
