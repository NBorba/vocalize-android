package com.nborba.vocalize.core.common.di

import com.nborba.vocalize.core.common.util.BuildVersionProvider
import com.nborba.vocalize.core.common.util.DefaultBuildVersionProvider
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
internal object BuildVersionProviderModule {
    @Singleton
    @Provides
    fun provideBuildVersionProvider(): BuildVersionProvider = DefaultBuildVersionProvider()
}
