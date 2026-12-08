package com.example.data.model

import java.text.Collator
import java.util.Locale

/**
 * Deterministic alphabetical sorting for Favorite Categories where Arabic titles always
 * precede English/Latin titles, and each script group is sorted alphabetically.
 */
object FavoriteCategorySort {

    private val arabicCollator: ThreadLocal<Collator> = ThreadLocal.withInitial {
        Collator.getInstance(Locale("ar")).apply {
            strength = Collator.SECONDARY
            decomposition = Collator.CANONICAL_DECOMPOSITION
        }
    }

    private val latinCollator: ThreadLocal<Collator> = ThreadLocal.withInitial {
        Collator.getInstance(Locale.US).apply {
            strength = Collator.SECONDARY
            decomposition = Collator.CANONICAL_DECOMPOSITION
        }
    }

    fun isArabicChar(ch: Char): Boolean {
        val code = ch.code
        return (code in 0x0600..0x06FF) ||
            (code in 0x0750..0x077F) ||
            (code in 0x08A0..0x08FF) ||
            (code in 0xFB50..0xFDFF) ||
            (code in 0xFE70..0xFEFF)
    }

    fun containsArabic(text: CharSequence?): Boolean {
        if (text.isNullOrEmpty()) return false
        for (i in 0 until text.length) {
            if (isArabicChar(text[i])) return true
        }
        return false
    }

    /**
     * Tier 0: Starts with Arabic script (ignoring leading numbers/symbols/whitespace)
     * Tier 1: Non-Arabic letters (English / Latin / etc.)
     * Tier 2: Purely numeric or symbol-only names
     */
    fun scriptTier(rawTitle: String): Int {
        val trimmed = rawTitle.trim()
        for (i in trimmed.indices) {
            val ch = trimmed[i]
            if (isArabicChar(ch)) return 0
            if (ch.isLetter()) return 1
        }
        return 2
    }

    fun compareTitles(a: String, b: String): Int {
        val tierA = scriptTier(a)
        val tierB = scriptTier(b)
        if (tierA != tierB) return tierA.compareTo(tierB)

        val cleanA = a.trim()
        val cleanB = b.trim()
        val cmp = when (tierA) {
            0 -> arabicCollator.get()?.compare(cleanA, cleanB) ?: cleanA.compareTo(cleanB)
            else -> {
                val baseCmp = latinCollator.get()?.compare(cleanA, cleanB)
                    ?: cleanA.compareTo(cleanB, ignoreCase = true)
                if (baseCmp != 0) baseCmp else cleanA.compareTo(cleanB, ignoreCase = true)
            }
        }
        return if (cmp != 0) cmp else cleanA.compareTo(cleanB)
    }
}
