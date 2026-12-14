/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.renomerx.fsx.provider.itunes

import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dev.renomerx.fsx.core.provider.CatalogMetadataSource
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class ItunesProviderModule {

    @Binds
    @Singleton
    abstract fun bindCatalogMetadataSource(provider: ItunesMetadataProvider): CatalogMetadataSource
}
