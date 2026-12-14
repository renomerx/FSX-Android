plugins {
    alias(libs.plugins.android.library)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.hilt)
    alias(libs.plugins.ksp)
}

android {
    namespace  = "dev.renomerx.fsx.core.media"
    compileSdk = libs.versions.compileSdk.get().toInt()

    defaultConfig {
        minSdk = libs.versions.minSdk.get().toInt()
    }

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
    implementation(project(":core:core-scanner"))

    implementation(libs.bundles.media3)
    implementation(libs.media3.datasource.okhttp)
    implementation(libs.bundles.ktor)
    implementation(libs.hilt.android)
    ksp(libs.hilt.compiler)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.lifecycle.service)
    implementation(libs.timber)
    implementation(libs.bundles.room)
    implementation(libs.datastore.preferences)
    implementation(libs.core.ktx)

    testImplementation(libs.bundles.testing)
}