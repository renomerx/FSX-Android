/*
 * Copyright (C) 2024 Renomerx
 * SPDX-License-Identifier: GPL-3.0-or-later
 */
package dev.renomerx.fsx.provider.typetube

import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import dev.renomerx.fsx.core.provider.MusicProvider
import dev.renomerx.fsx.core.provider.ProviderPlaybackDiagnosticsSink
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import javax.inject.Named
import javax.inject.Singleton

internal const val TYPE_TUBE_HTTP_CLIENT = "typeTubeHttpClient"

@Module
@InstallIn(SingletonComponent::class)
abstract class TypeTubeProviderBindings {
    @Binds
    @Singleton
    abstract fun bindTypeTubeCredentialStore(store: AndroidKeystoreTypeTubeCredentialStore): TypeTubeCredentialStore

    @Binds
    @IntoSet
    @Singleton
    abstract fun bindTypeTubeProvider(provider: TypeTubeProvider): MusicProvider

    @Binds
    @Singleton
    abstract fun bindTypeTubePlaybackDiagnostics(provider: TypeTubeProvider): ProviderPlaybackDiagnosticsSink
}

@Module
@InstallIn(SingletonComponent::class)
object TypeTubeHttpModule {
    @Provides
    @Singleton
    @Named(TYPE_TUBE_HTTP_CLIENT)
    fun provideTypeTubeHttpClient(): HttpClient = HttpClient(OkHttp) {
        expectSuccess = false
        followRedirects = false
        install(HttpTimeout) {
            connectTimeoutMillis = 8_000
            socketTimeoutMillis = 15_000
            requestTimeoutMillis = 20_000
        }
        engine {
            config {
                followRedirects(false)
                followSslRedirects(false)
                retryOnConnectionFailure(false)
            }
        }
    }
}
