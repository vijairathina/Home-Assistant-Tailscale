package io.homeassistant.companion.android.di

import dagger.BindsOptionalOf
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import io.homeassistant.companion.android.common.data.servers.TailscaleConnectionStateProvider

@Module
@InstallIn(SingletonComponent::class)
abstract class TailscaleCommonModule {

    @BindsOptionalOf
    abstract fun bindOptionalTailscaleConnectionStateProvider(): TailscaleConnectionStateProvider
}
