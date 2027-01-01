plugins {
    alias(libs.plugins.android)
    alias(libs.plugins.kotlin)
    alias(libs.plugins.compose)
}

android {
    namespace = "dev.dell.rsv"
    compileSdk = 36
    defaultConfig {
        applicationId = "dev.dell.rsv"
        minSdk = 26
        targetSdk = 36
        versionCode = 4
        versionName = "2.2"
    }
    buildFeatures { compose = true }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}
kotlin {
    compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
}
dependencies {
    implementation(platform(libs.bom))
    implementation(libs.material)
    implementation(libs.activity)
    implementation(libs.lifecycle)
    implementation(libs.preferences)
    implementation(libs.okhttp)
    testImplementation("junit:junit:4.13.2")
}
