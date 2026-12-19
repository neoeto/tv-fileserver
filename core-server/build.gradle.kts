import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    id("org.jetbrains.kotlin.jvm")
}

java {
    sourceCompatibility = JavaVersion.VERSION_11
    targetCompatibility = JavaVersion.VERSION_11
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_11)
    }
}

dependencies {
    testImplementation("junit:junit:4.13.2")
}

tasks.register<JavaExec>("runDevServer") {
    group = "application"
    description = "Run a standalone local HTTP server serving app/src/main/assets/web for browser testing"
    classpath = sourceSets["test"].runtimeClasspath
    mainClass.set("com.tvfileserver.server.DevServerMainKt")
    args(
        project.findProperty("port")?.toString() ?: "18080",
        file("../app/src/main/assets/web").absolutePath,
        file("../build/dev-uploads").absolutePath
    )
}
