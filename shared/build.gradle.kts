plugins {
    alias(libs.plugins.multiplatform)
    alias(libs.plugins.serialization)
}

@OptIn(org.jetbrains.kotlin.gradle.ExperimentalWasmDsl::class)
kotlin {
    jvm()
    wasmJs {
        browser {
            testTask { useKarma { useChromeHeadless() } }
        }
    }
    sourceSets {
        commonMain.dependencies {
            implementation(libs.json)
            implementation(libs.datetime)
        }
        commonTest.dependencies { implementation(kotlin("test")) }
    }
}
