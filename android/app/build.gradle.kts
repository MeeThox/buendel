plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "de.buendel.app"
    compileSdk = 35

    defaultConfig {
        applicationId = "de.buendel.app"
        minSdk = 28
        targetSdk = 35
        versionCode = 10
        versionName = "2.7"
        ndk { abiFilters += "arm64-v8a" }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }

    packaging {
        jniLibs {
            // llama.cpp und das Bildprogramm laufen als eigene Prozesse. Dafür müssen die Dateien entpackt auf dem Handy liegen.
            useLegacyPackaging = true
            // Sie sind schon verkleinert, das NDK ist zum Bauen nicht nötig.
            keepDebugSymbols += "**/*.so"
        }
    }
}

/** Schreibt die Fassung in die APK. Das CDN liest sie dort und weiß so, ob es etwas Neueres hat. */
abstract class VersionFile : DefaultTask() {
    @get:Input abstract val code: Property<Int>
    @get:Input abstract val version: Property<String>
    @get:OutputDirectory abstract val folder: DirectoryProperty

    @TaskAction
    fun write() = folder.file("buendel.json").get().asFile.writeText("""{"code":${code.get()},"version":"${version.get()}"}""")
}

androidComponents.onVariants { variant ->
    val task = tasks.register<VersionFile>("${variant.name}VersionFile") {
        code = android.defaultConfig.versionCode
        version = android.defaultConfig.versionName
    }
    variant.sources.assets?.addGeneratedSourceDirectory(task, VersionFile::folder)
}

dependencies {
    implementation(project(":core"))
    implementation("androidx.core:core-ktx:1.15.0")
    implementation("androidx.appcompat:appcompat:1.7.0")
}
