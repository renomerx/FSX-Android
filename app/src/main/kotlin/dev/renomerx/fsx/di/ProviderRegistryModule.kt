/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.renomerx.fsx.di

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.renomerx.fsx.core.datastore.FsxPreferences
import dev.renomerx.fsx.core.provider.CompositeTrackResolver
import dev.renomerx.fsx.core.provider.MusicProvider
import dev.renomerx.fsx.core.provider.ProviderRegistry
import dev.renomerx.fsx.core.provider.ProviderType
import dev.renomerx.fsx.core.provider.SpotiDownCandidateConfig
import dev.renomerx.fsx.core.provider.SpotiDownCandidateProvider
import dev.renomerx.fsx.provider.jamendo.JamendoProvider
import dev.renomerx.fsx.provider.spotidown.HttpSpotiDownGateway
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import javax.inject.Singleton

@Singleton
class RuntimeProviderPreferencesHolder {
    @Volatile var spotidownEnabled: Boolean = false
    @Volatile var spotidownGatewayUrl: String = ""
    @Volatile var spotidownProbePublicSite: Boolean = false
    @Volatile var jamendoClientId: String = ""
}

@Module
@InstallIn(SingletonComponent::class)
object ProviderRegistryModule {

    @Provides
    @Singleton
    fun provideRuntimeProviderPreferencesHolder(): RuntimeProviderPreferencesHolder =
        RuntimeProviderPreferencesHolder()

    @Provides
    @Singleton
    fun provideHttpSpotiDownGateway(
        holder: RuntimeProviderPreferencesHolder,
    ): HttpSpotiDownGateway = HttpSpotiDownGateway(
        configProvider = {
            SpotiDownCandidateConfig(
                enabled = holder.spotidownEnabled,
                authorizedEndpointBaseUrl = holder.spotidownGatewayUrl.takeIf { it.isNotBlank() },
                probePublicSiteWhenNoGateway = holder.spotidownProbePublicSite,
            )
        }
    )

    @Provides
    @IntoSet
    @Singleton
    fun provideSpotiDownCandidateProvider(
        holder: RuntimeProviderPreferencesHolder,
        gateway: HttpSpotiDownGateway,
    ): MusicProvider = SpotiDownCandidateProvider(
        configProvider = {
            SpotiDownCandidateConfig(
                enabled = holder.spotidownEnabled,
                authorizedEndpointBaseUrl = holder.spotidownGatewayUrl.takeIf { it.isNotBlank() },
                probePublicSiteWhenNoGateway = holder.spotidownProbePublicSite,
            )
        },
        gateway = gateway,
    )

    @Provides
    @Singleton
    fun provideProviderRegistry(
        providers: Set<@JvmSuppressWildcards MusicProvider>,
        preferences: FsxPreferences,
        holder: RuntimeProviderPreferencesHolder,
        jamendoProvider: JamendoProvider,
    ): ProviderRegistry {
        val registry = ProviderRegistry(providers.toList())
        jamendoProvider.setClientIdProvider { holder.jamendoClientId }

        val syncScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        syncScope.launch {
            combine(
                preferences.spotidownCandidateEnabled,
                preferences.spotidownGatewayUrl,
                preferences.spotidownProbePublicSite,
                preferences.jamendoClientId,
                preferences.preferredProvider,
                preferences.disabledProviders,
            ) { values ->
                val sdEnabled = values[0] as Boolean
                val sdUrl = values[1] as String
                val sdProbe = values[2] as Boolean
                val jamendoId = values[3] as String
                val preferredName = values[4] as String
                @Suppress("UNCHECKED_CAST")
                val disabledNames = values[5] as Set<String>

                holder.spotidownEnabled = sdEnabled
                holder.spotidownGatewayUrl = sdUrl
                holder.spotidownProbePublicSite = sdProbe
                holder.jamendoClientId = jamendoId

                val prefType = runCatching { ProviderType.valueOf(preferredName) }.getOrNull()
                    ?: ProviderType.SPOTIDOWN
                registry.setPreferredProvider(prefType)

                ProviderType.entries.forEach { pType ->
                    registry.setProviderEnabled(pType, pType.name !in disabledNames)
                }
            }.collect {}
        }

        return registry
    }

    @Provides
    @Singleton
    fun provideCompositeTrackResolver(
        registry: ProviderRegistry,
    ): CompositeTrackResolver = CompositeTrackResolver(registry)
}
