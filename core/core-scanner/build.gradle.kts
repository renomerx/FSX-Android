plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.hilt)
    alias(libs.plugins.ksp)
}

android {
    namespace  = "dev.renomerx.fsx.core.scanner"
    compileSdk = libs.versions.compileSdk.get().toInt()
    defaultConfig { minSdk = libs.versions.minSdk.get().toInt() }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
}

dependencies {
    implementation(project(":core:core-model"))
    implementation(project(":core:core-common"))
    implementation(project(":core:core-database"))
    implementation(project(":core:core-datastore"))
    implementation(project(":core:core-provider"))

    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)
    implementation(libs.workmanager)
    implementation(libs.bundles.ktor)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.timber)
    implementation(libs.bundles.room)
    implementation(libs.jump3r)

    testImplementation(libs.bundles.testing)
}