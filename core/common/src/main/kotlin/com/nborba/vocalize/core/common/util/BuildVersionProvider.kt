package com.nborba.vocalize.core.common.util

import androidx.annotation.ChecksSdkIntAtLeast

interface BuildVersionProvider {
    fun currentVersion(): Int

    @ChecksSdkIntAtLeast(parameter = 0)
    fun isAtLeast(apiLevel: Int): Boolean = currentVersion() >= apiLevel
}
