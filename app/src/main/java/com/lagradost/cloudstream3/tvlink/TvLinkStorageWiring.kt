package com.lagradost.cloudstream3.tvlink

import android.content.Context
import java.io.File

/** Opens TV Link state under the application's no-backup directory. Call off the main thread. */
fun openTvLinkState(context: Context): TvLinkStateContract =
    TvLinkStateStore(File(context.applicationContext.noBackupFilesDir, "tvlink"))
