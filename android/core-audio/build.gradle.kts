plugins {
    alias(libs.plugins.android.library)
}

android {
    namespace = "com.openradar.core.audio"
    compileSdk = 36

    defaultConfig {
        minSdk = 26
        consumerProguardFiles("consumer-rules.pro")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    api(project(":core-engine"))
    implementation(libs.kotlinx.coroutines.core)

    testImplementation(libs.junit)
}
