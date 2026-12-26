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

// Safari 27.2 corrupts float arguments on JS tail calls from Kotlin/Wasm into Skia.
// Keep a JS frame even after minification. https://youtrack.jetbrains.com/issue/CMP-10986
tasks.withType<Copy>().matching { it.name == "processSkikoRuntimeForKWasm" }.configureEach {
    doLast {
        val skiko = destinationDir.resolve("skiko.mjs")
        val source = skiko.readText()
        val forwarder = Regex("""=> (\(\w+ = loadedWasm\._\["\w+"\]\)\(\.\.\.a\))""")
        val patched = forwarder.replace(source, "=> { try { return $1 } finally {} }")
        check(patched != source) { "Skiko forwarders changed. Revisit the Safari 27.2 workaround (CMP-10986)." }
        skiko.writeText(patched)
    }
}
