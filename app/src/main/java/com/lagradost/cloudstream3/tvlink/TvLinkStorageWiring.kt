package com.lagradost.cloudstream3.tvlink

import android.content.Context

/** Opens TV Link state under the application's no-backup directory. Call off the main thread. */
fun openTvLinkState(context: Context): TvLinkStateContract =
    throw NotImplementedError("TVLINK-RED:state_uses_no_backup_directory")
