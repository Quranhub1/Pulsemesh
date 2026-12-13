pluginManagement {
    repositories {
        google()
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

rootProject.name = "PulseMesh"

include(":app")
include(":shared-protocol")
include(":core-discovery")
include(":media-transfer")
include(":relay-cache")
include(":security-vault")
include(":transport-wifi")
include(":voice-engine")
include(":app-ui")

project(":app").projectDir = file("android-app/app")
project(":shared-protocol").projectDir = file("shared-protocol")
project(":core-discovery").projectDir = file("android-app/core-discovery")
project(":media-transfer").projectDir = file("android-app/media-transfer")
project(":relay-cache").projectDir = file("android-app/relay-cache")
project(":security-vault").projectDir = file("android-app/security-vault")
project(":transport-wifi").projectDir = file("android-app/transport-wifi")
project(":voice-engine").projectDir = file("android-app/voice-engine")
project(":app-ui").projectDir = file("android-app/app-ui")
