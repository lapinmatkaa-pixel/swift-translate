plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.swifttranslate"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.swifttranslate"
        minSdk = 26
        targetSdk = 34
        versionCode = 1
        versionName = "1.0.0"

        // Üretimde wss:// olmalı. Değer gradle -PswiftTranslateEndpoint=... ile override edilir.
        val endpoint = (project.findProperty("swiftTranslateEndpoint") as String?)
            ?: "wss://swift-translate.example.workers.dev/ws"
        buildConfigField("String", "SWIFT_TRANSLATE_ENDPOINT", "\"$endpoint\"")
    }

    buildFeatures {
        buildConfig = true
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")

    testImplementation("junit:junit:4.13.2")
}
