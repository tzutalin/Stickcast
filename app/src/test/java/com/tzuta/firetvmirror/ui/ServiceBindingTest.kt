package com.tzuta.firetvmirror.ui

import android.app.Application
import android.content.ComponentName
import androidx.test.core.app.ApplicationProvider
import com.tzuta.firetvmirror.service.ReceiverService
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ServiceBindingTest {
    private val context: Application = ApplicationProvider.getApplicationContext()

    @Test
    fun connectionAfterUnbindIsIgnored() {
        var connected = 0
        val binding = ServiceBinding(context, onConnected = { connected++ })
        val service = Robolectric.buildService(ReceiverService::class.java).get()
        val binder = service.onBind(android.content.Intent())

        binding.bind()
        binding.unbind()
        binding.connectionForTest.onServiceConnected(ComponentName(context, ReceiverService::class.java), binder)

        assertFalse("connected after unbind", connected > 0)
        assertTrue(binding.service == null)
    }
}
