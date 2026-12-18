pluginManagement {
    repositories {
        google {
            content {
                includeGroupByRegex("com\\.android.*")
                includeGroupByRegex("com\\.google.*")
                includeGroupByRegex("androidx.*")
            }
        }
        mavenCentral()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        mavenCentral()
    }
}

rootProject.name = "FSX"

include(":app")

include(":core:core-common")
include(":core:core-model")
include(":core:core-ui")
include(":core:core-database")
include(":core:core-datastore")
include(":core:core-media")
include(":core:core-provider")
include(":core:core-extractor")
include(":core:core-scanner")
include(":core:core-search")
include(":core:core-testing")

include(":feature:feature-home")
include(":feature:feature-library")
include(":feature:feature-player")
include(":feature:feature-queue")
include(":feature:feature-search")
include(":feature:feature-playlists")
include(":feature:feature-lyrics")
include(":feature:feature-equalizer")
include(":feature:feature-tageditor")
include(":feature:feature-settings")
include(":feature:feature-import")
include(":feature:feature-statistics")
include(":feature:feature-diagnostics")
include(":feature:feature-widget")

include(":provider:provider-lyrics-lrclib")
include(":provider:provider-scrobble-lastfm")
include(":provider:provider-scrobble-listenbrainz")
include(":provider:provider-jamendo")
include(":provider:provider-spotify-meta")
include(":provider:provider-itunes")
include(":provider:provider-archive")
include(":provider:provider-direct")
include(":provider:provider-typetube")
