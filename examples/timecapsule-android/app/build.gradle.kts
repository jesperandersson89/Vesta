plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

// THE RELAY IS A DEVELOPER DECISION, NOT A USER ONE. Every install of this app talks to the one relay you build it
// with, and users never see or choose it. Pass it as a Gradle property: `-PvestaRelay=wss://relay.example.com/ws`
// (or put `vestaRelay=...` in ~/.gradle/gradle.properties). Without it, debug builds use the emulator's route to a
// relay on your own machine and release builds refuse to build, so a placeholder can never ship by accident.
val vestaRelay: Provider<String> = providers.gradleProperty("vestaRelay")

gradle.taskGraph.whenReady {
    val buildingRelease: Boolean = allTasks.any { it.project == project && it.name.matches(Regex("(assemble|bundle)Release")) }
    if (buildingRelease && !vestaRelay.isPresent) {
        throw GradleException("A release build needs the relay it will talk to: pass -PvestaRelay=wss://your-relay/ws (see README: Choose your relay).")
    }
}

android {
    namespace = "io.github.jesperandersson89.timecapsule"
    compileSdk = 36

    defaultConfig {
        applicationId = "io.github.jesperandersson89.timecapsule"
        minSdk = 26
        targetSdk = 36
        versionCode = 1
        versionName = "1.0"
    }

    buildTypes {
        debug {
            // The Android emulator reaches the host machine at 10.0.2.2: `docker compose up` on the host.
            buildConfigField("String", "RELAY_URL", "\"${vestaRelay.getOrElse("ws://10.0.2.2:5150/ws")}\"")
        }
        release {
            // Real relays are wss:// (Android blocks cleartext to public hosts).
            val relay: String = vestaRelay.getOrElse("wss://unset.invalid/ws") // a release build without it fails above
            buildConfigField("String", "RELAY_URL", "\"$relay\"")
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
    implementation(libs.androidx.work.runtime)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.material3)
    implementation(libs.compose.icons.core)
    implementation(libs.compose.ui.tooling.preview)
    implementation(libs.zxing.core)
    implementation(libs.zxing.embedded)

    testImplementation(libs.junit)
}
