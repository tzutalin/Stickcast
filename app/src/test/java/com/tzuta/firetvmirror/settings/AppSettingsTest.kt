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
        assertEquals("ab", s("a\tb"))
        assertEquals("a b", s("a\u0000 \u007fb"))
    }

    @Test
    fun sanitizeNameCollapsesWhitespace() {
        assertEquals("a b c", s("  a   b \t\n c  "))
    }

    @Test
    fun sanitizeNameTruncatesTo63Utf8Bytes() {
        val r = s("客".repeat(40)) // 3 bytes each: 21 fit
        assertEquals("客".repeat(21), r)
        assertTrue(bytes(r) <= 63)
        assertEquals(63, bytes(s("a".repeat(100))))
    }

    @Test
    fun sanitizeNameTruncatesEmojiAtBoundary() {
        // 61 ASCII bytes + a 4-byte emoji would be 65: the emoji must be dropped whole, not split.
        val r = s("a".repeat(61) + "😀")
        assertEquals("a".repeat(61), r)
        // 59 + emoji = 63 fits exactly.
        assertEquals("a".repeat(59) + "😀", s("a".repeat(59) + "😀" + "b"))
    }

    @Test
    fun sanitizeNameRetrimsAfterTruncation() {
        assertEquals("a".repeat(62), s("a".repeat(62) + " b"))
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
