package com.nborba.vocalize.core.common.util

import android.os.Build
import javax.inject.Inject

class DefaultBuildVersionProvider
    @Inject
    constructor() : BuildVersionProvider {
        override fun currentVersion(): Int = Build.VERSION.SDK_INT
    }
