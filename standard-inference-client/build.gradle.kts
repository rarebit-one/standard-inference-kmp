import com.android.build.api.dsl.KotlinMultiplatformAndroidLibraryTarget

plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.kotlinSerialization)
    `maven-publish`
}

description = "Kotlin Multiplatform client for a standard-inference router: chat streaming, jobs, typed errors and idempotent retries."

val hasAndroidSdk = extra["hasAndroidSdk"] as Boolean
if (hasAndroidSdk) apply(plugin = "com.android.kotlin.multiplatform.library")

kotlin {
    explicitApi()

    // The public API is dumped to api/ (jvm and android) and checked by `check`; run
    // updateKotlinAbi after an intended change. The dump layout depends on the target set, so
    // validation runs only where the android target exists (CI, or a machine with an SDK).
    // Without an SDK, take the regenerated dumps from the failed CI run's `abi-dumps` artifact.
    if (hasAndroidSdk) {
        @OptIn(org.jetbrains.kotlin.gradle.dsl.abi.ExperimentalAbiValidation::class)
        abiValidation()
    }

    jvm()

    if (hasAndroidSdk) {
        // Configured by type: the plugin is applied conditionally, so no `android { }` accessor.
        (this as ExtensionAware).extensions.configure<KotlinMultiplatformAndroidLibraryTarget> {
            namespace = "one.rarebit.standardinference"
            compileSdk = libs.versions.android.compileSdk.get().toInt()
            minSdk = libs.versions.android.minSdk.get().toInt()
            withHostTest {}
        }
    }

    sourceSets {
        commonMain.dependencies {
            api(libs.ktor.client.core)
            api(libs.kotlinx.coroutines.core)
            api(libs.kotlinx.serialization.json)
        }
        commonTest.dependencies {
            implementation(libs.kotlin.test)
            implementation(libs.kotlinx.coroutines.test)
            implementation(libs.ktor.client.mock)
        }
    }
}
