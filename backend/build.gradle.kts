plugins {
    alias(libs.plugins.jvm)
    alias(libs.plugins.serialization)
    application
}

dependencies {
    implementation(project(":shared"))
    implementation(libs.json)
    implementation(libs.coroutines.core)
    implementation(libs.ktor.server.cio)
    implementation(libs.ktor.server.content)
    implementation(libs.ktor.server.status)
    implementation(libs.ktor.server.compression)
    implementation(libs.ktor.server.routing.openapi)
    implementation(libs.ktor.server.swagger)
    implementation(libs.ktor.json)
    implementation(libs.ktor.client.java)
    implementation(platform(libs.google.bom))
    implementation(libs.google.firestore)
    implementation(libs.google.secrets)
    implementation(libs.google.auth)
    runtimeOnly(libs.slf4j.simple)
    testImplementation(kotlin("test"))
    testImplementation(libs.ktor.server.test)
    testImplementation(libs.ktor.client.mock)
    testImplementation(libs.coroutines.test)
}

application { mainClass.set("healthcheck.ApplicationKt") }
tasks.named<JavaExec>("run") { workingDir(rootDir) }

val spec = rootProject.file("docs/openapi.json")
tasks.processResources { from(spec) }

fun registerSpecTask(name: String, mode: String) = tasks.register<JavaExec>(name) {
    group = "documentation"
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("healthcheck.OpenApiToolKt")
    args(mode, spec.absolutePath)
}
registerSpecTask("generateOpenApi", "generate")
val checkOpenApi = registerSpecTask("checkOpenApi", "check")
tasks.check { dependsOn(checkOpenApi) }

tasks.test { exclude("**/FirestoreIntegrationTest*") }
tasks.register<Test>("integrationTest") {
    group = "verification"
    testClassesDirs = sourceSets.test.get().output.classesDirs
    classpath = sourceSets.test.get().runtimeClasspath
    include("**/FirestoreIntegrationTest*")
    outputs.upToDateWhen { false }
}

tasks.register<JavaExec>("seedEmulator") {
    group = "verification"
    classpath = sourceSets.test.get().runtimeClasspath
    mainClass.set("healthcheck.SeedEmulatorKt")
}
