import org.jetbrains.kotlin.gradle.dsl.JvmTarget

// Runs the agent server on a laptop with fake phone data and a test-pattern camera, for working on
// the web UI without a phone:  ./gradlew :devserver:run
plugins {
    id("org.jetbrains.kotlin.jvm")
    application
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions { jvmTarget.set(JvmTarget.JVM_17) }
}

dependencies {
    implementation(project(":core"))
    runtimeOnly(libs.slf4j.simple)
}

application {
    mainClass.set("dogwatch.dev.DevServerKt")
}

tasks.named<JavaExec>("run") {
    workingDir = rootProject.projectDir
}
