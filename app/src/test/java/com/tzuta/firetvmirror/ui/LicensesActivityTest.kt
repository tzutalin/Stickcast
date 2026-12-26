package com.tzuta.firetvmirror.ui

import android.widget.TextView
import com.tzuta.firetvmirror.R
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class LicensesActivityTest {
    @Test
    fun loadsLicenseText() {
        val a = Robolectric.buildActivity(LicensesActivity::class.java).create().start().resume().get()
        val text = a.findViewById<TextView>(R.id.licenses_text)
        val s = text.text.toString()
        assertTrue(s.isNotBlank())
        listOf("UxPlay", "OpenSSL", "libplist", "llhttp", "Media3", "GPL-3.0").forEach { assertTrue(it, s.contains(it)) }
        assertTrue(text.isFocusable)
        assertTrue(a.findViewById<android.view.View>(R.id.licenses_scroll).isFocusable)
    }

    private fun text(): String {
        val a = Robolectric.buildActivity(LicensesActivity::class.java).create().start().resume().get()
        return a.findViewById<TextView>(R.id.licenses_text).text.toString()
    }

    @Test
    fun includesFullLicenseTexts() {
        val s = text()
        assertTrue(s.contains("GNU GENERAL PUBLIC LICENSE") && s.contains("Version 3, 29 June 2007"))
        assertTrue(s.contains("GNU LESSER GENERAL PUBLIC LICENSE") && s.contains("Version 2.1, February 1999"))
        assertTrue(s.contains("Apache License") && s.contains("Version 2.0, January 2004"))
        // The notices come first, then the full texts.
        assertTrue(s.indexOf("UxPlay") < s.indexOf("Version 3, 29 June 2007"))
    }

    @Test
    fun marksSourceOfferAsPlaceholder() {
        assertTrue(text().contains("[SOURCE OFFER \u2013 to be completed before release]"))
    }

    @Test
    fun scrollViewShowsFocusIndicator() {
        val a = Robolectric.buildActivity(LicensesActivity::class.java).create().start().resume().get()
        assertTrue(a.findViewById<android.view.View>(R.id.licenses_scroll).foreground != null)
    }
}
