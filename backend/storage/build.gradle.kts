plugins {
    alias(libs.plugins.jvm)
    alias(libs.plugins.serialization)
    `java-library`
    `java-test-fixtures`
}

dependencies {
    api(project(":shared"))
    implementation(libs.json)
    implementation(platform(libs.google.bom))
    implementation(libs.google.firestore)
    testFixturesImplementation(kotlin("test-junit"))
    testFixturesImplementation(platform(libs.google.bom))
    testFixturesImplementation(libs.google.firestore)
    testImplementation(kotlin("test"))
    testRuntimeOnly(libs.slf4j.simple)
}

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
