import com.android.build.api.dsl.KotlinMultiplatformAndroidLibraryTarget

plugins {
    alias(libs.plugins.kotlinMultiplatform)
}

val hasAndroidSdk = extra["hasAndroidSdk"] as Boolean
if (hasAndroidSdk) apply(plugin = "com.android.kotlin.multiplatform.library")

kotlin {
    explicitApi()

    jvm()

    if (hasAndroidSdk) {
        (this as ExtensionAware).extensions.configure<KotlinMultiplatformAndroidLibraryTarget> {
            namespace = "one.rarebit.standardinference.voidwhichbinds"
            compileSdk = libs.versions.android.compileSdk.get().toInt()
            minSdk = libs.versions.android.minSdk.get().toInt()
            withHostTest {}
        }
    }

    sourceSets {
        commonMain.dependencies {
            api(projects.standardInferenceClient)
            api(libs.void.which.binds.client)
        }
        commonTest.dependencies {
            implementation(libs.kotlin.test)
            implementation(libs.kotlinx.coroutines.test)
        }
    }
}
