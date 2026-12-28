// Der Kern von Bündel für Windows. Ergebnis: ../paket/kern.zip mit eigenem kleinen Java, llama.cpp, stable-diffusion.cpp und der Oberfläche.
plugins {
    id("org.jetbrains.kotlin.jvm")
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions { jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17) }
}

dependencies {
    implementation(project(":core"))
}

val laufzeit by tasks.registering(Exec::class) {
    description = "Schneidet aus dem JDK das heraus, was der Kern braucht."
    val jdk = providers.gradleProperty("buendel.jdk").get()
    val ziel = layout.buildDirectory.dir("laufzeit").get().asFile
    inputs.property("jdk", jdk)
    outputs.dir(ziel)
    doFirst { ziel.deleteRecursively() }
    commandLine(
        "$jdk/bin/jlink", "--add-modules", "java.base,jdk.management", "--strip-debug", "--no-header-files", "--no-man-pages",
        "--generate-cds-archive", "--output", ziel.path,
    )
}

tasks.register<Zip>("kern") {
    description = "Packt alles, was Buendel.exe beim ersten Start auspackt."
    from(laufzeit) { into("laufzeit") }
    from(tasks.jar) { into("lib") }
    from(configurations.runtimeClasspath) { into("lib") }
    from("../engine") { into("engine") }
    from("../bilder") { into("bilder") }
    from("../../android/app/src/main/assets/www") { into("www") }
    archiveFileName = "kern.zip"
    destinationDirectory = file("../paket")
    // Gleicher Inhalt ergibt dieselbe Datei. So packt die EXE nur aus, wenn sich wirklich etwas geändert hat.
    isPreserveFileTimestamps = false
    isReproducibleFileOrder = true
}
