// SPDX-License-Identifier: MPL-2.0
import java.util.Properties

plugins {
    // AGP 9 compiles Kotlin itself (built-in Kotlin): there is no separate
    // org.jetbrains.kotlin.android plugin, and the Kotlin JVM target
    // follows compileOptions.targetCompatibility below.
    id("com.android.application")
}

// The Play upload key stays out of the repo: a properties file (storeFile,
// storePassword, keyAlias, keyPassword), ~/.config/uvpn/upload.properties
// unless -Puvpn.uploadProperties=<file> (relative to the repo root) names
// another; an empty value builds an unsigned release on purpose.  Without
// the default file release builds are left unsigned.
val uploadPropsArg = findProperty("uvpn.uploadProperties") as String?
val uploadPropsFile: File? = when {
    uploadPropsArg == null ->
        File(System.getProperty("user.home"), ".config/uvpn/upload.properties")
            .takeIf { it.isFile }
    uploadPropsArg.isEmpty() -> null
    else -> rootProject.file(uploadPropsArg).also {
        if (!it.isFile) throw GradleException("uvpn.uploadProperties: no such file: $it")
    }
}
val uploadProps = Properties().apply { uploadPropsFile?.inputStream()?.use { load(it) } }
val uploadKeys = listOf("storeFile", "storePassword", "keyAlias", "keyPassword")
val uploadMissing = uploadKeys.filter { uploadProps.getProperty(it).isNullOrBlank() }
fun uploadProp(key: String): String = uploadProps.getProperty(key).trim()

// An incomplete key file must only stop release builds, not debug ones.
if (uploadPropsFile != null && uploadMissing.isNotEmpty()) {
    gradle.taskGraph.whenReady {
        if (allTasks.any { it.project == project && it.name.contains("Release") })
            throw GradleException("$uploadPropsFile: missing ${uploadMissing.joinToString()}")
    }
}
val canSign = uploadPropsFile != null && uploadMissing.isEmpty()

// The flavour: the build's name, package, colours, icon, logo and mode
// (buildSrc's Flavour.kt), from the folder -Pflavour=<dir> names
// (relative to the repo root); uvpn's own, flavour/uvpn, by default.
val flavourFolder = rootProject.file(
    (findProperty("flavour") as String?)?.takeIf { it.isNotEmpty() } ?: "flavour/uvpn")
val flavour = Flavour.load(flavourFolder)
val flavourRes = tasks.register<FlavourResTask>("flavourRes") {
    flavourDir.set(flavourFolder)
    outputDir.set(layout.buildDirectory.dir("generated/flavour/res"))
}
val flavourCode = tasks.register<FlavourCodeTask>("flavourCode") {
    flavourDir.set(flavourFolder)
    outputDir.set(layout.buildDirectory.dir("generated/flavour/kotlin"))
}

android {
    namespace = "io.uvpn.android"
    compileSdk = 36

    defaultConfig {
        applicationId = flavour.packageName
        minSdk = 24
        targetSdk = 36
        versionCode = 3
        versionName = "0.1.2"
        ndk {
            abiFilters += listOf("arm64-v8a", "x86_64")
        }
        buildConfigField("String", "FLAVOUR_ID", "\"${flavour.id}\"")
        buildConfigField("boolean", "FLAVOUR_MANAGED", "${flavour.managed}")
        buildConfigField("String", "FLAVOUR_SUPPORT", "\"${flavour.support ?: ""}\"")
        externalNativeBuild {
            cmake {
                // the flavour's native code, linked into libuvpn.so; "" for none
                arguments += "-DFLAVOUR_NATIVE=${flavour.native?.let { File(flavourFolder, it).absolutePath } ?: ""}"
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        viewBinding = true
        buildConfig = true
    }

    signingConfigs {
        if (canSign) {
            create("upload") {
                storeFile = uploadPropsFile!!.parentFile.resolve(uploadProp("storeFile"))
                storePassword = uploadProp("storePassword")
                keyAlias = uploadProp("keyAlias")
                keyPassword = uploadProp("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // native symbols for Play's crash and ANR reports
            ndk.debugSymbolLevel = "SYMBOL_TABLE"
            if (canSign) signingConfig = signingConfigs.getByName("upload")
        }
    }
}

androidComponents {
    onVariants { variant ->
        variant.sources.res?.addGeneratedSourceDirectory(flavourRes, FlavourResTask::outputDir)
        variant.sources.kotlin?.addGeneratedSourceDirectory(flavourCode, FlavourCodeTask::outputDir)
        // the flavour's provider (managed mode), compiled in
        flavour.sources?.let {
            variant.sources.kotlin?.addStaticSourceDirectory(File(flavourFolder, it).absolutePath)
        }
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.constraintlayout:constraintlayout:2.2.0")
    implementation("androidx.recyclerview:recyclerview:1.3.2")
    implementation("androidx.viewpager2:viewpager2:1.1.0")
    implementation("androidx.fragment:fragment-ktx:1.8.5")
    implementation("androidx.lifecycle:lifecycle-livedata-ktx:2.8.7")
    testImplementation("junit:junit:4.13.2")
    // the contract's vectors: android.jar's org.json is a stub in JVM tests
    testImplementation("org.json:json:20240303")
}
