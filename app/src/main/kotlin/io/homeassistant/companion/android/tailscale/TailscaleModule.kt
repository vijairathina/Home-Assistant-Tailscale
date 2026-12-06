package io.homeassistant.companion.android.tailscale

import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import io.homeassistant.companion.android.common.data.servers.TailscaleConnectionStateProvider
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class TailscaleModule {

    @Binds
    @Singleton
    abstract fun bindTailscaleConnectionStateProvider(
        impl: TailscaleManager,
    ): TailscaleConnectionStateProvider
}
