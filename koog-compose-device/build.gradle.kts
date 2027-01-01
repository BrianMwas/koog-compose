import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.androidLibrary)
    alias(libs.plugins.dokka)
    id("publish-convention")
}

kotlin {
    explicitApi()

    androidTarget {
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_17)
        }
    }

    sourceSets {
        commonMain.dependencies {
            api(project(":koog-compose-core"))
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.serialization.json)
        }
        commonTest.dependencies {
            implementation(libs.kotlin.test)
            implementation(libs.kotlinx.coroutines.test)
            implementation(project(":koog-compose-testing"))
        }
        val androidUnitTest by getting {
            dependencies {
                implementation(libs.robolectric)
            }
        }
        val androidMain by getting {
            dependencies {
                implementation(libs.play.services.location)
                implementation(libs.androidx.core.ktx)
                // api, not implementation: KoogCoroutineWorker is public API whose
                // supertype (CoroutineWorker) and constructor param (WorkerParameters)
                // leak through the API surface — consumers subclass it (e.g. RunCheckInWorker).
                api(libs.androidx.work.runtime.ktx)
            }
        }
    }
}

android {
    namespace = "io.github.koogcompose.device"
    compileSdk = libs.versions.android.compileSdk.get().toInt()
    defaultConfig {
        minSdk = libs.versions.android.minSdk.get().toInt()
    }
    // Robolectric needs the merged manifest and resources.
    testOptions.unitTests.isIncludeAndroidResources = true
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
