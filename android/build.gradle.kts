buildscript {
    dependencies {
        // used by the Kotlin support of the Android plugin
        classpath(libs.kotlin.gradle.plugin)
    }
}

plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.compose.compiler) apply false
    alias(libs.plugins.protobuf) apply false
}
