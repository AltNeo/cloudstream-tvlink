package com.lagradost.cloudstream3.tvlink

import android.content.Context

/** Returns the Android NSD and multicast operations backed by application context. */
internal fun frameworkNsdOperations(context: Context): NsdOperations =
    throw NotImplementedError("TVLINK-RED:android_framework_browse_resolves_registered_service")
