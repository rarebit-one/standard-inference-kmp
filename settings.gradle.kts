rootProject.name = "standard-inference-kmp"

enableFeaturePreview("TYPESAFE_PROJECT_ACCESSORS")

pluginManagement {
    repositories {
        mavenCentral()
        google()
        gradlePluginPortal()
    }
}

dependencyResolutionManagement {
    repositories {
        mavenCentral()
        google()

        // void-which-binds-client is published to GitHub Packages, which needs a token with
        // `read:packages` even for public packages. Only :standard-inference-voidwhichbinds
        // uses it; the client module resolves from Maven Central alone.
        //   - CI: GITHUB_ACTOR / GITHUB_TOKEN (the workflow token with `packages: read`).
        //   - Locally: `gpr.user` / `gpr.token` in ~/.gradle/gradle.properties, or the env
        //     vars, e.g. `GITHUB_ACTOR=<login> GITHUB_TOKEN=$(gh auth token) ./gradlew …`.
        // Scoped to the void-which-binds group so no other dependency probes this repository.
        maven {
            name = "GitHubPackagesVoidWhichBinds"
            url = uri("https://maven.pkg.github.com/rarebit-one/*")
            credentials {
                username = providers.gradleProperty("gpr.user").orNull ?: System.getenv("GITHUB_ACTOR")
                password = providers.gradleProperty("gpr.token").orNull ?: System.getenv("GITHUB_TOKEN")
            }
            content { includeGroup("one.rarebit.voidwhichbinds") }
        }
    }
}

include(":standard-inference-client")
include(":standard-inference-voidwhichbinds")

// The Android-KMP library plugin demands an SDK at configuration time, so the android target
// is configured only when one is present (CI, or a machine with the SDK). Detected once here;
// every project reads the result as the `hasAndroidSdk` extra property.
val hasAndroidSdk =
    System.getenv("ANDROID_HOME") != null ||
        System.getenv("ANDROID_SDK_ROOT") != null ||
        file("local.properties").takeIf { it.exists() }?.readText()?.contains("sdk.dir") == true
gradle.beforeProject { extensions.extraProperties["hasAndroidSdk"] = hasAndroidSdk }
