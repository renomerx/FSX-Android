/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.renomerx.fsx.provider.archive

import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.renomerx.fsx.core.provider.MusicProvider
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
abstract class ArchiveProviderModule {

    @Binds
    @IntoSet
    @Singleton
    abstract fun bindInternetArchiveProvider(provider: InternetArchiveProvider): MusicProvider
}
