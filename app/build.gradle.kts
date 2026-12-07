plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.nyxgame.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.nyxgame.app"
        minSdk = 24
        targetSdk = 35
        versionCode = 4
        versionName = "1.3.0"
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
        isCoreLibraryDesugaringEnabled = true
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("androidx.work:work-runtime-ktx:2.10.1")
    implementation("com.wireguard.android:tunnel:1.0.20260102")
    if (file("libs/libXray.aar").exists()) {
        implementation(files("libs/libXray.aar"))
    } else {
        logger.warn("libXray.aar is not present: Xray runtime will be unavailable in this local build.")
    }
    coreLibraryDesugaring("com.android.tools:desugar_jdk_libs:2.1.5")
}
