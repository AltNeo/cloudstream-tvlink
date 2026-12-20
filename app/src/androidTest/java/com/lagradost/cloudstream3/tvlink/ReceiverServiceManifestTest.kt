package com.lagradost.cloudstream3.tvlink

import android.content.ComponentName
import android.content.Context
import android.content.pm.ServiceInfo
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class ReceiverServiceManifestTest {
    @Test
    fun receiver_service_is_private_and_declares_connected_device_type() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val receiver = ComponentName(context.packageName, "com.lagradost.cloudstream3.tvlink.TvLinkService")
        @Suppress("DEPRECATION")
        val info = context.packageManager.getServiceInfo(receiver, 0)
        assertFalse(info.exported)
        if (Build.VERSION.SDK_INT >= 29) {
            assertTrue(info.foregroundServiceType and ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE != 0)
        }
    }
}
