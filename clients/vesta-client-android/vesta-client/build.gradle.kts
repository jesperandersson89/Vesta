plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.maven.publish)
}

android {
    namespace = "io.github.jesperandersson89.vesta"
    compileSdk = 36

    defaultConfig {
        minSdk = 26
        consumerProguardFiles("consumer-rules.pro")
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        buildConfigField("String", "SDK_VERSION", "\"${providers.gradleProperty("VERSION_NAME").get()}\"")
    }

    buildFeatures {
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    testOptions {
        unitTests.isReturnDefaultValues = true
        unitTests.isIncludeAndroidResources = true
    }
}

kotlin {
    explicitApi()
    // Build against an older Kotlin API/stdlib so consuming apps are not forced onto a brand-new Kotlin compiler.
    coreLibrariesVersion = "2.2.21"
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
        languageVersion.set(org.jetbrains.kotlin.gradle.dsl.KotlinVersion.KOTLIN_2_2)
        apiVersion.set(org.jetbrains.kotlin.gradle.dsl.KotlinVersion.KOTLIN_2_2)
    }
}

mavenPublishing {
    coordinates(
        groupId = providers.gradleProperty("GROUP").get(),
        artifactId = providers.gradleProperty("POM_ARTIFACT_ID").get(),
        version = providers.gradleProperty("VERSION_NAME").get(),
    )

    pom {
        name.set("Vesta Client for Android")
        description.set("Kotlin/Android client library for the Vesta protocol: self-sovereign identity, signed events, offline-first sync against any Vesta relay.")
        inceptionYear.set("2026")
        url.set("https://github.com/jesperandersson89/Vesta")
        licenses {
            license {
                name.set("MIT License")
                url.set("https://opensource.org/licenses/MIT")
                distribution.set("repo")
            }
        }
        developers {
            developer {
                id.set("jesperandersson89")
                name.set("Jesper Andersson")
                url.set("https://github.com/jesperandersson89")
            }
        }
        scm {
            url.set("https://github.com/jesperandersson89/Vesta")
            connection.set("scm:git:git://github.com/jesperandersson89/Vesta.git")
            developerConnection.set("scm:git:ssh://git@github.com/jesperandersson89/Vesta.git")
        }
    }

    // Local `publishToMavenLocal` needs neither credentials nor a key; release.yml provides both.
    if (providers.gradleProperty("mavenCentralUsername").isPresent) publishToMavenCentral()
    if (providers.gradleProperty("signingInMemoryKey").isPresent) signAllPublications()
}

dependencies {
    api(libs.kotlinx.coroutines.core)
    api(libs.kotlinx.serialization.json)
    implementation(libs.okhttp)
    implementation(libs.bouncycastle)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(libs.okhttp.mockwebserver)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)

    // Instrumented tests: the Keystore only exists on a device or emulator (`connectedDebugAndroidTest`).
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.runner)
}
