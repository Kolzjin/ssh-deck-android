plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.vibed.sshdeck"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.vibed.sshdeck"
        minSdk = 26
        targetSdk = 34
        versionCode = 18
        versionName = "0.9.18"
    }

    buildTypes {
        release {
            isMinifyEnabled = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    // sshj pulls in BouncyCastle (several multi-release jars): merge duplicates instead of failing the build.
    packaging {
        resources {
            excludes += setOf(
                "META-INF/versions/**",
                "META-INF/DEPENDENCIES",
                "META-INF/LICENSE*",
                "META-INF/NOTICE*",
                "META-INF/INDEX.LIST",
                "META-INF/{AL2.0,LGPL2.1}",
                "META-INF/BCKEY.SF",
                "META-INF/BCKEY.DSA",
                "META-INF/BC*.SF",
                "META-INF/BC*.DSA"
            )
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.4")
    implementation("com.hierynomus:sshj:0.38.0")
    implementation("org.bouncycastle:bcprov-jdk18on:1.78.1")
    implementation("org.bouncycastle:bcpkix-jdk18on:1.78.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    // JSON: Android's built-in org.json is used (adding org.json:json would duplicate platform classes).
}
