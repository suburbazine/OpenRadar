import java.io.File
import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

fun resolveGoogleMapsApiKey(): String {
    // Explicit override (for personal/local builds ONLY — never set in public release builds!)
    System.getenv("OPENRADAR_GOOGLE_MAPS_API_KEY")?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }

    val includePrivate = (project.findProperty("includePrivateGoogleMapsKey") as String?)
        ?.equals("true", ignoreCase = true) == true ||
        System.getenv("OPENRADAR_INCLUDE_PRIVATE_MAPS_KEY")?.trim() == "1"

    if (includePrivate) {
        val homeKeyFile = File(System.getProperty("user.home"), ".openradar/google-maps-api-key.txt")
        if (homeKeyFile.exists()) {
            homeKeyFile.readText().trim().takeIf { it.isNotEmpty() }?.let { return it }
        }
    }

    val localPropsFile = rootProject.file("local.properties")
    if (localPropsFile.exists()) {
        val props = Properties()
        localPropsFile.inputStream().use { props.load(it) }
        props.getProperty("MAPS_API_KEY")?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
    }

    // Default keyless for public/distributed APKs so private keys can never leak
    return ""
}

val resolvedGoogleMapsApiKey = resolveGoogleMapsApiKey()
val escapedGoogleMapsApiKey = resolvedGoogleMapsApiKey.replace("\\", "\\\\").replace("\"", "\\\"")

android {
    namespace = "com.openradar.app"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.openradar.app"
        minSdk = 26
        targetSdk = 36
        versionCode = 18
        versionName = "1.3.10"
        manifestPlaceholders["googleMapsApiKey"] = resolvedGoogleMapsApiKey
        buildConfigField("String", "GOOGLE_MAPS_API_KEY", "\"$escapedGoogleMapsApiKey\"")
        buildConfigField("boolean", "GOOGLE_MAPS_CONFIGURED", resolvedGoogleMapsApiKey.isNotBlank().toString())
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
        }
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }

    androidResources {
        noCompress += listOf("tflite")
    }
}

dependencies {
    implementation(project(":core-engine"))
    implementation(project(":core-gps"))
    implementation(project(":core-radar"))
    implementation(project(":core-data"))
    implementation(project(":core-audio"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.fragment.ktx)
    implementation(libs.androidx.car.app)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material.icons.extended)

    implementation(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.maplibre.opengl)
    implementation(libs.play.services.maps)
    implementation(libs.okhttp)
    implementation(libs.litert)
    implementation(libs.mlkit.text.recognition)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
}
