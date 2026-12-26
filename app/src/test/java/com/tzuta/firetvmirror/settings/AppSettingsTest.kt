package com.tzuta.firetvmirror.settings

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.tzuta.firetvmirror.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class AppSettingsTest {
    private val context: Application = ApplicationProvider.getApplicationContext()
    private val fallback = "Fallback"

    @Before
    fun clear() {
        context.getSharedPreferences(AppSettings.PREFS_NAME, 0).edit().clear().commit()
    }

    private fun s(raw: String) = AppSettings.sanitizeName(raw, fallback)
    private fun bytes(s: String) = s.toByteArray(Charsets.UTF_8).size

    @Test
    fun defaultNameUsesAppName() {
        assertEquals(context.getString(R.string.app_name), AppSettings.from(context).receiverName)
    }

    @Test
    fun startOnBootDefaultTrue() {
        assertTrue(AppSettings.from(context).startOnBoot)
    }

    @Test
    fun sanitizeNameKeepsUnicode() {
        assertEquals("客廳 TV", s("客廳 TV"))
        assertEquals("TV 📺", s("TV 📺"))
    }

    @Test
    fun sanitizeNameStripsDotsAndControl() {
        assertEquals("ab", s("a.b\n"))
        assertEquals("a b", s("a\tb")) // tab is whitespace first: it separates words
        assertEquals("a b", s("a\u0000 \u007fb"))
    }

    @Test
    fun sanitizeNameCollapsesWhitespace() {
        assertEquals("a b c", s("  a   b \t\n c  "))
    }

    @Test
    fun sanitizeNameCollapsesUnicodeSpaces() {
        assertEquals("a b", s("a\u00A0\u3000\u2028 b")) // NBSP, ideographic space, line separator
        assertEquals(fallback, s("\u00A0\u00A0"))
        assertEquals(fallback, s("\u3000"))
    }

    @Test
    fun sanitizeNameDropsFormatAndInvisibleChars() {
        assertEquals(fallback, s("\u200B")) // zero-width space only
        assertEquals(fallback, s("\u200B\u200E\uFEFF"))
        assertEquals("abc", s("a\u202Ebc")) // RTL override removed
        assertEquals("ab", s("a\u2066b\u2069"))
        assertEquals("ab", s("a\uE000b")) // private use
        assertEquals("ab", s("a\u0378b")) // unassigned
        assertEquals("ab", s("a\uD800b")) // lone surrogate
        assertEquals("ab", s("a\uDC00b"))
    }

    @Test
    fun sanitizeNameKeepsZwjEmojiSequences() {
        val family = "\uD83D\uDC68\u200D\uD83D\uDC69\u200D\uD83D\uDC67" // man ZWJ woman ZWJ girl
        assertEquals(family, s(family))
        assertEquals("TV $family", s("TV $family"))
        val heart = "\u2764\uFE0F"
        assertEquals("$heart TV", s("$heart TV"))
    }

    @Test
    fun sanitizeNameDropsStrayJoiners() {
        assertEquals(fallback, s("\u200D"))
        assertEquals(fallback, s("\uFE0F"))
        assertEquals("a\u200Db", s("a\u200Db")) // between two kept chars: preserved
        assertEquals("a b", s("a \u200D b")) // joiner next to a space joins nothing
        assertEquals("a", s("a\u200D"))
        assertEquals("a", s("\u200Da"))
        assertEquals("a b", s("a \uFE0F b"))
        assertEquals("a", s("a\u200D\u200D"))
    }

    @Test
    fun limitIs50BytesForRaopPrefix() {
        assertEquals(50, AppSettings.MAX_NAME_BYTES)
        assertEquals(63, AppSettings.MAX_NAME_BYTES + AppSettings.RAOP_PREFIX_BYTES) // DNS label limit
        assertEquals("a".repeat(50), s("a".repeat(50)))
        assertEquals("a".repeat(50), s("a".repeat(51)))
        assertEquals("a".repeat(50), s("a".repeat(63)))
        assertEquals(50, bytes(s("a".repeat(100))))
    }

    @Test
    fun sanitizeNameTruncatesMultibyteTo50Bytes() {
        val r = s("\u5BA2".repeat(40)) // 3 bytes each: 16 fit (48)
        assertEquals("\u5BA2".repeat(16), r)
        assertTrue(bytes(r) <= 50)
    }

    @Test
    fun sanitizeNameTruncatesEmojiAtBoundary() {
        val emoji = "\uD83D\uDE00" // 4 bytes, surrogate pair
        // 49 ASCII bytes + emoji would be 53: dropped whole, never split.
        assertEquals("a".repeat(49), s("a".repeat(49) + emoji))
        // 47 + emoji = 51: dropped.
        assertEquals("a".repeat(47), s("a".repeat(47) + emoji))
        // 46 + emoji = 50 fits exactly.
        assertEquals("a".repeat(46) + emoji, s("a".repeat(46) + emoji + "b"))
    }

    @Test
    fun sanitizeNameRetrimsAfterTruncation() {
        assertEquals("a".repeat(49), s("a".repeat(49) + " b"))
    }

    @Test
    fun truncationNeverLeavesTrailingJoiner() {
        val man = "\uD83D\uDC68"
        // 46 ASCII + man (4) = 50, the ZWJ and woman are cut: no dangling ZWJ.
        assertEquals("a".repeat(46) + man, s("a".repeat(46) + man + "\u200D\uD83D\uDC69"))
    }

    @Test
    fun sanitizeNameEmptyFallsBack() {
        assertEquals(fallback, s("  "))
        assertEquals(fallback, s(".\n."))
        assertEquals(fallback, s(""))
    }

    @Test
    fun fallbackNeverEmpty() {
        assertEquals("Fire TV", AppSettings.sanitizeName("", ""))
        assertEquals("Fire TV", AppSettings.sanitizeName(" ", "..."))
    }

    @Test
    fun setterSanitizes() {
        val settings = AppSettings.from(context)
        settings.receiverName = "  Living.Room\n TV "
        assertEquals("LivingRoom TV", settings.receiverName)
        assertEquals("LivingRoom TV", AppSettings.from(context).receiverName)
    }

    @Test
    fun getterSanitizesLegacyStoredValue() {
        context.getSharedPreferences(AppSettings.PREFS_NAME, 0).edit().putString(AppSettings.KEY_RECEIVER_NAME, "x.y").commit()
        assertEquals("xy", AppSettings.from(context).receiverName)
    }
}
