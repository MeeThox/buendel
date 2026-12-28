plugins {
    id("org.jetbrains.kotlin.jvm")
    id("org.jetbrains.kotlin.plugin.serialization")
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
}

dependencies {
    api("org.jetbrains.kotlinx:kotlinx-serialization-json:1.7.3")
    testImplementation(kotlin("test"))
}

tasks.test {
    useJUnitPlatform()
    maxParallelForks = 4
}

// Legt alles für DevNode bereit: ein "Handy" als normaler PC-Prozess, zum Testen ohne Gerät.
tasks.register<Sync>("devNode") {
    from(sourceSets.main.get().output, sourceSets.test.get().output)
    into(layout.buildDirectory.dir("dev/classes"))
    val libs = configurations.testRuntimeClasspath.get()
    val target = layout.buildDirectory.dir("dev/lib")
    doLast { copy { from(libs); into(target) } }
}
