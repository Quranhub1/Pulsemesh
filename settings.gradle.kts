pluginManagement { repositories { google(); mavenCentral(); gradlePluginPortal() } }
dependencyResolutionManagement { repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS); repositories { google(); mavenCentral() } }
rootProject.name = "Pulsemesh"
include(":android-app:core-engine", ":android-app:app", ":android-app:app-ui", ":android-app:core-discovery", ":android-app:media-transfer", ":android-app:relay-cache", ":android-app:security-vault", ":android-app:transport-wifi", ":android-app:voice-engine", ":shared-protocol")
