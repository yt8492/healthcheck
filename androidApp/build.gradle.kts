plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.compose.compiler)
}

android {
    namespace = "com.yt8492.healthcheck"
    compileSdk = libs.versions.compileSdk.get().toInt()
    defaultConfig {
        applicationId = "com.yt8492.healthcheck"
        minSdk = libs.versions.minSdk.get().toInt()
        targetSdk = libs.versions.compileSdk.get().toInt()
        versionCode = 2
        versionName = "1.0.1"
        val site = "\"https://health.yt8492.com\""
        buildConfigField("String", "SITE_ORIGIN", site)
        buildConfigField("String", "API_ORIGIN", site)
    }
    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            // Local development uses adb reverse. Release builds always use HTTPS.
            providers.gradleProperty("healthcheck.localPort").orNull?.let {
                val port = it.toInt()
                require(port in 1..65535)
                applicationIdSuffix = ".local"
                buildConfigField("String", "API_ORIGIN", "\"http://127.0.0.1:$port\"")
            }
        }
    }
    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    buildFeatures {
        compose = true
        buildConfig = true
    }
}

dependencies {
    implementation(project(":frontend"))
    implementation(project(":shared"))
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.datastore)
    implementation(libs.androidx.work)
    implementation(libs.compose.foundation)
    implementation(libs.compose.material3)
    implementation(libs.coroutines.core)
    testImplementation(kotlin("test-junit"))
    testImplementation(libs.coroutines.test)
}
