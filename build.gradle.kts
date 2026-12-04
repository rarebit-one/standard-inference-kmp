plugins {
    base
    alias(libs.plugins.kotlinMultiplatform) apply false
    alias(libs.plugins.kotlinSerialization) apply false
    alias(libs.plugins.androidKmpLibrary) apply false
}

subprojects {
    group = providers.gradleProperty("GROUP").get()
    version = providers.gradleProperty("VERSION_NAME").get()

    // JVM 17 bytecode: void-which-binds-client targets 17, so nothing here can go lower.
    tasks.withType<org.jetbrains.kotlin.gradle.tasks.KotlinJvmCompile>().configureEach {
        compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
    tasks.withType<JavaCompile>().configureEach {
        options.release.set(17)
    }

    // ── Publishing: GitHub Packages ─────────────────────────────────────────────────────
    // Each module applies `maven-publish`; the Kotlin Multiplatform plugin then creates one
    // publication per target, so for each module M:
    //   one.rarebit.standardinference:M          (root Gradle module metadata; depend on this)
    //   one.rarebit.standardinference:M-jvm
    //   one.rarebit.standardinference:M-android  (only when built with an Android SDK)
    // The release workflow (.github/workflows/release.yml) runs on a `v*` tag with an SDK and
    // `packages: write`; it fails unless the tag equals VERSION_NAME in gradle.properties.
    plugins.withId("maven-publish") {
        extensions.configure<PublishingExtension> {
            publications.withType<MavenPublication>().configureEach {
                pom {
                    name.set(project.name)
                    description.set(provider { project.description })
                    url.set("https://github.com/rarebit-one/standard-inference-kmp")
                    licenses {
                        license {
                            name.set("The Apache Software License, Version 2.0")
                            url.set("https://www.apache.org/licenses/LICENSE-2.0.txt")
                        }
                    }
                    scm {
                        url.set("https://github.com/rarebit-one/standard-inference-kmp")
                        connection.set("scm:git:https://github.com/rarebit-one/standard-inference-kmp.git")
                    }
                }
            }
            repositories {
                maven {
                    name = "GitHubPackages"
                    url = uri("https://maven.pkg.github.com/rarebit-one/standard-inference-kmp")
                    credentials {
                        // CI: the workflow token. Locally: gpr.user / gpr.token, as in settings.
                        username = System.getenv("GITHUB_ACTOR") ?: findProperty("gpr.user") as String?
                        password = System.getenv("GITHUB_TOKEN") ?: findProperty("gpr.token") as String?
                    }
                }
            }
        }
    }
}
