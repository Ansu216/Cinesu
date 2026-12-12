// Top-level build file. Plugin versions come from gradle/libs.versions.toml and are applied
// per module, so they are declared here with `apply false`.
plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.kotlin.android) apply false
    alias(libs.plugins.kotlin.compose) apply false
}

tasks.register("clean", Delete::class) {
    delete(rootProject.layout.buildDirectory)
}
