plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "io.github.jesperandersson89.vestatodo"
    compileSdk = 36

    defaultConfig {
        applicationId = "io.github.jesperandersson89.vestatodo"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "1.0"
    }

    buildTypes {
        debug {
            // The Android emulator reaches the host machine at 10.0.2.2: `docker compose up` on the host.
            buildConfigField("String", "DEFAULT_RELAY", "\"ws://10.0.2.2:5150/ws\"")
        }
        release {
            // Real relays are wss:// (Android blocks cleartext to public hosts); replace with your relay.
            buildConfigField("String", "DEFAULT_RELAY", "\"wss://relay.example.com/ws\"")
            isMinifyEnabled = false
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(libs.vesta.client)

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.material3)
    implementation(libs.compose.icons.core)
    implementation(libs.compose.ui.tooling.preview)

    testImplementation(libs.junit)
}
