package com.lagradost.cloudstream3.tvlink

import android.system.Os
import android.system.OsConstants
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import android.content.Context
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class TvLinkStorageWiringTest {
    @Test
    fun state_uses_no_backup_directory_and_private_permissions() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val executor = Executors.newSingleThreadExecutor()
        try {
            val state = executor.submit<TvLinkStateContract> { openTvLinkState(context) }.get(10, TimeUnit.SECONDS)
            assertEquals(32, state.localPublicKey().size)
            val directory = File(context.noBackupFilesDir, "tvlink")
            val identity = File(directory, "identity.bin")
            assertTrue(identity.isFile)
            assertEquals(directory.canonicalFile, identity.canonicalFile.parentFile)
            assertEquals(0, Os.stat(identity.path).st_mode and (OsConstants.S_IRWXG or OsConstants.S_IRWXO))
            assertFalse(File(context.filesDir, "tvlink/identity.bin").exists())
        } finally {
            executor.shutdownNow()
        }
    }
}
