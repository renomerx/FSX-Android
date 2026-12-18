/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.renomerx.fsx.di

import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.renomerx.fsx.core.datastore.FsxPreferences
import dev.renomerx.fsx.core.provider.CatalogMetadataSource
import dev.renomerx.fsx.core.provider.CompositeTrackResolver
import dev.renomerx.fsx.core.provider.FsxPrecisionMusicEngine
import dev.renomerx.fsx.core.provider.MusicProvider
import dev.renomerx.fsx.core.provider.PermittedExtractionAdapter
import dev.renomerx.fsx.core.provider.ProviderRegistry
import dev.renomerx.fsx.core.provider.ProviderType
import dev.renomerx.fsx.provider.jamendo.JamendoProvider
import dev.renomerx.fsx.provider.typetube.TypeTubeProvider
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import javax.inject.Singleton

@Singleton
class RuntimeProviderPreferencesHolder {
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
    fun provideProviderRegistry(
        providers: Set<@JvmSuppressWildcards MusicProvider>,
        preferences: FsxPreferences,
        holder: RuntimeProviderPreferencesHolder,
        jamendoProvider: JamendoProvider,
        typeTubeProvider: TypeTubeProvider,
    ): ProviderRegistry {
        val registry = ProviderRegistry(providers.toList())
        jamendoProvider.setClientIdProvider { holder.jamendoClientId }

        val syncScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        syncScope.launch {
            runCatching { preferences.migrateLegacyAcquisitionPreferences() }
            combine(
                preferences.jamendoClientId,
                preferences.preferredProvider,
                preferences.disabledProviders,
                preferences.typeTubeEnabled,
            ) { jamendoId, preferredName, disabledNames, typeTubeEnabled ->
                holder.jamendoClientId = jamendoId
                typeTubeProvider.setFeatureEnabled(typeTubeEnabled)
                val prefType = ProviderType.fromStoredName(preferredName)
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
        catalogSource: CatalogMetadataSource,
        extractionAdapter: PermittedExtractionAdapter,
    ): CompositeTrackResolver = CompositeTrackResolver(
        registry = registry,
        catalogSource = catalogSource,
        extractionAdapter = extractionAdapter,
    )

    @Provides
    @Singleton
    fun provideFsxPrecisionMusicEngine(
        resolver: CompositeTrackResolver,
    ): FsxPrecisionMusicEngine = resolver.engine
}
