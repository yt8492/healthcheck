plugins {
    alias(libs.plugins.jvm)
    alias(libs.plugins.serialization)
    application
}

dependencies {
    implementation(project(":backend:storage"))
    implementation(libs.json)
    implementation(libs.coroutines.core)
    implementation(libs.ktor.client.java)
    implementation(platform(libs.google.bom))
    implementation(libs.google.secrets)
    implementation(libs.google.auth)
    runtimeOnly(libs.slf4j.simple)
    testImplementation(kotlin("test"))
    testImplementation(libs.ktor.client.mock)
}

application { mainClass.set("healthcheck.sync.SyncMainKt") }
tasks.named<JavaExec>("run") { workingDir(rootDir) }
