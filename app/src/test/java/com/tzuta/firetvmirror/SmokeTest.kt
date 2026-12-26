package com.tzuta.firetvmirror

import android.widget.TextView
import com.tzuta.firetvmirror.ui.IdleActivity
import org.junit.Assert.assertEquals
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class SmokeTest {
    @Test
    fun idleActivityShowsTitle() {
        val activity = Robolectric.buildActivity(IdleActivity::class.java).setup().get()
        val title = activity.findViewById<TextView>(R.id.idle_title)
        assertEquals("Laura FireTV AirScreen", title.text.toString())
    }
}
