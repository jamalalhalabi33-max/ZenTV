package com.example.ui.util

import android.content.Context
import android.graphics.Typeface
import android.widget.TextView
import androidx.annotation.StringRes
import androidx.core.content.res.ResourcesCompat
import com.example.R
import com.example.data.model.FavoriteCategorySort
import java.util.Locale

/**
 * Automatically switches TextViews containing Arabic text to the high-legibility Cairo font
 * (Cairo 700 Bold for headings/cards, Cairo 400 Regular for secondary text) while keeping
 * Space Grotesk / Unbounded intact for Latin/English/Turkish text — with zero repeated allocations.
 */
object ArabicTypography {

    @Volatile
    private var cairoRegular: Typeface? = null

    @Volatile
    private var cairoBold: Typeface? = null

    fun getCairoRegular(context: Context): Typeface? {
        cairoRegular?.let { return it }
        return runCatching { ResourcesCompat.getFont(context, R.font.cairo) }.getOrNull()?.also {
            cairoRegular = it
        }
    }

    fun getCairoBold(context: Context): Typeface? {
        cairoBold?.let { return it }
        return runCatching { ResourcesCompat.getFont(context, R.font.cairo_bold) }.getOrNull()?.also {
            cairoBold = it
        }
    }

    fun containsArabic(text: CharSequence?): Boolean = FavoriteCategorySort.containsArabic(text)

    fun setText(tv: TextView, text: CharSequence?, bold: Boolean = true) {
        if (tv.text != text) {
            tv.text = text
        }
        syncTypeface(tv, text, bold)
    }

    fun syncTypeface(tv: TextView, text: CharSequence?, bold: Boolean = true) {
        var orig = tv.getTag(R.id.tag_non_arabic_typeface) as? Typeface
        if (orig == null) {
            orig = tv.typeface ?: Typeface.DEFAULT
            tv.setTag(R.id.tag_non_arabic_typeface, orig)
        }
        if (containsArabic(text)) {
            val target = if (bold) {
                getCairoBold(tv.context) ?: getCairoRegular(tv.context)
            } else {
                getCairoRegular(tv.context) ?: getCairoBold(tv.context)
            }
            if (target != null && tv.typeface !== target) {
                tv.typeface = target
            }
        } else if (tv.typeface !== orig) {
            tv.typeface = orig
        }
    }

    /**
     * Formats string resources with [Locale.US] so numeric `%d` placeholders always render as
     * Western Latin digits (0-9) even when the device OS locale is Arabic.
     */
    fun formatLatin(context: Context, @StringRes resId: Int, vararg args: Any): String {
        return String.format(Locale.US, context.getString(resId), *args)
    }
}
