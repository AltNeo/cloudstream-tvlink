package com.lagradost.cloudstream3.tvlink

/** Builds the same operations as the Context factory using the supplied platform calls. */
internal fun frameworkNsdOperations(driver: FrameworkNsdDriver): NsdOperations =
    FrameworkNsdOperations(driver)
