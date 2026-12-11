// OPS-002. The plugin classpath is the one that runs code on this machine, so it is locked
// too: the catalog pins AGP and Kotlin themselves, and this pins everything they drag in.
buildscript {
    dependencyLocking {
        lockAllConfigurations()
    }
}

plugins {
    alias(libs.plugins.android.application) apply false
    alias(libs.plugins.kotlin.android) apply false
    alias(libs.plugins.kotlin.serialization) apply false
}
