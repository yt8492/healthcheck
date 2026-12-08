import org.jetbrains.kotlin.gradle.targets.js.webpack.KotlinWebpackConfig

plugins {
    alias(libs.plugins.android.multiplatform)
    alias(libs.plugins.multiplatform)
    alias(libs.plugins.serialization)
    alias(libs.plugins.compose.compiler)
    alias(libs.plugins.compose.multiplatform)
}

@OptIn(org.jetbrains.kotlin.gradle.ExperimentalWasmDsl::class)
kotlin {
    android {
        namespace = "com.yt8492.healthcheck.frontend"
        compileSdk = libs.versions.compileSdk.get().toInt()
        minSdk = libs.versions.minSdk.get().toInt()
        androidResources.enable = true
        compilerOptions.jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
    wasmJs {
        outputModuleName.set("healthcheck")
        browser {
            commonWebpackConfig {
                outputFileName = "healthcheck.js"
                devServer = (devServer ?: KotlinWebpackConfig.DevServer()).apply {
                    port = 5173
                    open = false
                }
            }
            testTask {
                useKarma { useChromeHeadless() }
            }
        }
        binaries.executable()
    }
    sourceSets {
        commonMain.dependencies {
            implementation(project(":shared"))
            implementation("org.jetbrains.compose.runtime:runtime:${libs.versions.compose.get()}")
            implementation(libs.compose.foundation)
            implementation("org.jetbrains.compose.ui:ui:${libs.versions.compose.get()}")
            implementation("org.jetbrains.compose.components:components-resources:${libs.versions.compose.get()}")
            implementation(libs.compose.material3)
            implementation(libs.coroutines.core)
            implementation(libs.json)
            implementation(libs.datetime)
            implementation(libs.ktor.client.core)
        }
        androidMain.dependencies {
            implementation(libs.ktor.client.okhttp)
        }
        wasmJsMain {
            resources.srcDir("public")
            dependencies {
                implementation(libs.ktor.client.js)
            }
        }
        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.coroutines.test)
            implementation(libs.ktor.client.mock)
        }
    }
}

compose.resources {
    packageOfResClass = "healthcheck.resources"
}
