plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "app.twopin.duo"
    compileSdk {
        version = release(37)
    }

    defaultConfig {
        applicationId = "app.twopin.duo"
        minSdk = 26
        targetSdk = 37
        versionCode = 5
        versionName = "1.3"
    }

    buildTypes {
        release {
            // Private app, never published: signed with this Mac's debug key so the APK installs directly.
            // Updates must be built on the same Mac, or the old version has to be uninstalled first.
            signingConfig = signingConfigs.getByName("debug")
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }
    buildFeatures {
        compose = true
    }
}

dependencies {
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.material3)
    implementation(libs.activity.compose)
    implementation(libs.core.ktx)
    implementation(libs.lifecycle.runtime)
    implementation(libs.play.location)
    implementation(libs.maplibre)
    implementation(libs.coil.compose)
    implementation(libs.coil.gif)
    implementation(libs.coil.network)
    testImplementation(libs.junit)
    testImplementation(libs.json)
}
