plugins { id("com.android.application"); id("org.jetbrains.kotlin.android"); id("org.jetbrains.kotlin.plugin.compose") }

fun releaseEnvironment(name: String): String? =
    providers.environmentVariable(name).orNull?.takeIf { it.isNotBlank() }

val releaseStoreFile = releaseEnvironment("PULSEMESH_RELEASE_STORE_FILE")?.let { rootProject.file(it) }
val releaseStorePassword = releaseEnvironment("PULSEMESH_RELEASE_STORE_PASSWORD")
val releaseKeyAlias = releaseEnvironment("PULSEMESH_RELEASE_KEY_ALIAS")
val releaseKeyPassword = releaseEnvironment("PULSEMESH_RELEASE_KEY_PASSWORD")

if (releaseStoreFile != null &&
    (releaseStorePassword == null || releaseKeyAlias == null || releaseKeyPassword == null)
) {
    error("PULSEMESH_RELEASE_STORE_FILE requires PULSEMESH_RELEASE_STORE_PASSWORD, PULSEMESH_RELEASE_KEY_ALIAS, and PULSEMESH_RELEASE_KEY_PASSWORD to be non-blank")
}

android {
 namespace = "com.wavelink.pulsemesh"; compileSdk = 35
 defaultConfig { applicationId = "com.wavelink.pulsemesh"; minSdk = 26; targetSdk = 35; versionCode = 1; versionName = "1.0.0"; testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner" }
 signingConfigs {
  create("release") {
   if (releaseStoreFile != null) {
    storeFile = releaseStoreFile
    storePassword = releaseStorePassword
    keyAlias = releaseKeyAlias
    keyPassword = releaseKeyPassword
   }
  }
 }
 buildTypes {
  release {
   isMinifyEnabled = true; proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
   if (releaseStoreFile != null) signingConfig = signingConfigs.getByName("release")
  }
  debug { applicationIdSuffix = ".debug" }
 }
 compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }
 kotlinOptions { jvmTarget = "17" }; buildFeatures { compose = true }
}
dependencies {
 implementation(project(":android-app:core-discovery")); implementation(project(":android-app:core-engine")); implementation(project(":android-app:media-transfer")); implementation(project(":android-app:relay-cache")); implementation(project(":android-app:security-vault")); implementation(project(":android-app:transport-wifi")); implementation(project(":android-app:voice-engine")); implementation(project(":shared-protocol"))
 implementation(platform("androidx.compose:compose-bom:2024.12.01")); implementation("androidx.activity:activity-compose:1.9.3"); implementation("androidx.fragment:fragment-ktx:1.8.5"); implementation("androidx.compose.foundation:foundation"); implementation("androidx.compose.material3:material3"); implementation("androidx.compose.ui:ui"); implementation("androidx.core:core-ktx:1.15.0"); implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7"); implementation("androidx.camera:camera-camera2:1.4.1"); implementation("androidx.camera:camera-lifecycle:1.4.1"); implementation("androidx.camera:camera-view:1.4.1"); implementation("com.google.mlkit:barcode-scanning:17.3.0"); implementation("com.google.android.gms:play-services-nearby:19.3.0"); implementation("androidx.work:work-runtime:2.12.0"); implementation("com.google.zxing:core:3.5.3"); testImplementation("junit:junit:4.13.2")
}
