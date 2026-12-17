plugins {
    // this is necessary to avoid the plugins to be loaded multiple times
    // in each subproject's classloader
    alias(libs.plugins.androidApplication) apply false
    alias(libs.plugins.androidLibrary) apply false
    alias(libs.plugins.composeHotReload) apply false
    alias(libs.plugins.composeMultiplatform) apply false
    alias(libs.plugins.composeCompiler) apply false
    alias(libs.plugins.kotlinMultiplatform) apply false
    alias(libs.plugins.kotlinJvm) apply false
    alias(libs.plugins.ktor) apply false
    alias(libs.plugins.kover) apply false
    alias(libs.plugins.sonarqube) apply false
    // Applied only by :androidApp, but must resolve here too: ktor's plugin puts an old google-auth
    // on this parent classloader, which shadows the newer one the publisher needs and fails the
    // Play Store upload with NoSuchMethodError (v3.5.0).
    alias(libs.plugins.playPublisher) apply false
}