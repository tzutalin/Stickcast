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
}
