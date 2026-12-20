package com.lagradost.cloudstream3.tvlink

import android.content.Context
import android.system.Os
import android.system.OsConstants
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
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
            val publicKey = executor.submit<ByteArray> {
                val state = openTvLinkState(context)
                state.trustPeer(TvLinkPeer("tv-1", "Living Room TV", ByteArray(32) { 7 }))
                state.localPublicKey()
            }.get(10, TimeUnit.SECONDS)
            assertEquals(32, publicKey.size)
            val directory = File(context.noBackupFilesDir, "tvlink")
            val identity = File(directory, "identity.bin")
            val noBackupPath = context.noBackupFilesDir.canonicalPath + File.separator
            assertTrue(identity.canonicalPath.startsWith(noBackupPath))
            assertEquals(0, Os.stat(directory.path).st_mode and (OsConstants.S_IRWXG or OsConstants.S_IRWXO))
            assertTrue(identity.isFile)
            assertEquals(directory.canonicalFile, identity.canonicalFile.parentFile)
            assertEquals(0, Os.stat(identity.path).st_mode and (OsConstants.S_IRWXG or OsConstants.S_IRWXO))
            val trust = File(directory, "trust.bin")
            assertTrue(trust.isFile)
            listOf(trust, File(directory, "trust.bin.new"), File(directory, "trust.bin.bak"))
                .filter { it == trust || it.exists() }
                .forEach { file ->
                    assertEquals(directory.canonicalFile, file.canonicalFile.parentFile)
                    assertEquals(
                        OsConstants.S_IRUSR or OsConstants.S_IWUSR,
                        Os.stat(file.path).st_mode and
                            (OsConstants.S_IRWXU or OsConstants.S_IRWXG or OsConstants.S_IRWXO),
                    )
                }
            assertFalse(File(context.filesDir, "tvlink/identity.bin").exists())
            assertFalse(File(context.filesDir, "tvlink/trust.bin").exists())
        } finally {
            executor.shutdownNow()
        }
    }
}
