plugins {
    alias(libs.plugins.jvm)
}

// モジュールをまたぐ結合テストだけがAPIと同期CLIの両方を参照する。
val integrationTest by sourceSets.creating
dependencies {
    "integrationTestImplementation"(project(":backend:api"))
    "integrationTestImplementation"(project(":backend:sync"))
    "integrationTestImplementation"(project(":backend:storage"))
    "integrationTestImplementation"(testFixtures(project(":backend:storage")))
    "integrationTestImplementation"(kotlin("test-junit"))
    "integrationTestImplementation"(libs.json)
    "integrationTestImplementation"(libs.ktor.server.test)
    "integrationTestImplementation"(libs.ktor.client.mock)
    "integrationTestRuntimeOnly"(libs.slf4j.simple)
}

tasks.test {
    dependsOn(":backend:api:test", ":backend:sync:test", ":backend:storage:test")
}

tasks.register<Test>("integrationTest") {
    group = "verification"
    dependsOn(":backend:storage:integrationTest")
    testClassesDirs = integrationTest.output.classesDirs
    classpath = integrationTest.runtimeClasspath
    outputs.upToDateWhen { false }
}

tasks.check { dependsOn(":backend:api:check", ":backend:sync:check", ":backend:storage:check") }
tasks.register("installDist") { dependsOn(":backend:api:installDist", ":backend:sync:installDist") }
tasks.register("seedEmulator") { dependsOn(":backend:storage:seedEmulator") }
tasks.register("checkOpenApi") { dependsOn(":backend:api:checkOpenApi") }
tasks.register("generateOpenApi") { dependsOn(":backend:api:generateOpenApi") }
