plugins { id("com.android.library"); id("org.jetbrains.kotlin.android") }
android { namespace = "com.wavelink.media"; compileSdk = 35; defaultConfig { minSdk = 26 }; compileOptions { sourceCompatibility = JavaVersion.VERSION_17; targetCompatibility = JavaVersion.VERSION_17 }; kotlinOptions { jvmTarget = "17" } }
dependencies { implementation(project(":shared-protocol")); implementation(project(":android-app:security-vault")); implementation("org.bouncycastle:bcprov-jdk18on:1.77"); implementation("org.bouncycastle:bcpkix-jdk18on:1.77"); testImplementation("junit:junit:4.13.2") }
