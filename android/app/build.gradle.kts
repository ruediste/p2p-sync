import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.compose.compiler)
}

// Only present where releases are signed, see doc/android.md
val keystore = Properties().apply {
    val file = rootProject.file("keystore.properties")
    if (file.exists())
        file.inputStream().use { load(it) }
}

android {
    namespace = "io.github.ruediste.p2psync"
    compileSdk {
        version = release(37) { minorApiLevel = 2 }
    }

    defaultConfig {
        applicationId = "io.github.ruediste.p2psync"
        minSdk = 34
        targetSdk = 37
        versionCode = 1
        versionName = "0.1.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        // all phones with Android 14, and the emulator
        ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
    }

    // the encoder for reduced photos. The result depends on the version, which F-Droid has to use too
    ndkVersion = "30.0.16248370"
    externalNativeBuild {
        cmake {
            path = file("../../native/CMakeLists.txt")
            version = "3.31.6"
        }
    }

    signingConfigs {
        if (!keystore.isEmpty)
            create("release") {
                storeFile = rootProject.file(keystore.getProperty("storeFile"))
                storePassword = keystore.getProperty("storePassword")
                keyAlias = keystore.getProperty("keyAlias")
                keyPassword = keystore.getProperty("keyPassword")
            }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release")
            // the Git state would differ for F-Droid
            vcsInfo.include = false
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    dependenciesInfo {
        // an encrypted block only Google can read, not accepted by F-Droid
        includeInApk = false
        includeInBundle = false
    }

    packaging {
        resources.excludes += setOf("google/protobuf/**", "META-INF/maven/**", "META-INF/versions/**", "org/bouncycastle/**", "*.proto")
    }

    lint {
        warningsAsErrors = false
        abortOnError = true
    }
}

dependencies {
    implementation(project(":core"))
    // the curves provided by Android are incomplete, see BouncyCastleCurves
    implementation(libs.bouncycastle)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.material3)
    implementation(libs.activity.compose)
    implementation(libs.lifecycle.viewmodel)
    implementation(libs.lifecycle.runtime)
    implementation(libs.navigation.compose)
    implementation(libs.core.ktx)
    implementation(libs.camera.camera2)
    implementation(libs.camera.view)
    // converts videos, and writes all supported codecs to MP4
    implementation(libs.media3.transformer)

    androidTestImplementation(platform(libs.compose.bom))
    androidTestImplementation(libs.compose.ui.test)
    androidTestImplementation(libs.test.runner)
    androidTestImplementation(libs.test.junit)
    debugImplementation(libs.compose.ui.test.manifest)
}

/** F-Droid only accepts free software. Fails if a proprietary library is added, also indirectly. */
val checkFreeDependencies = tasks.register("checkFreeDependencies") {
    val components = configurations.named("releaseRuntimeClasspath").flatMap { configuration ->
        configuration.incoming.resolutionResult.rootComponent.map { root ->
            val found = sortedSetOf<String>()
            fun visit(component: org.gradle.api.artifacts.result.ResolvedComponentResult) {
                if (found.add(component.id.displayName))
                    component.dependencies
                        .filterIsInstance<org.gradle.api.artifacts.result.ResolvedDependencyResult>()
                        .forEach { visit(it.selected) }
            }
            visit(root)
            found.toList()
        }
    }
    inputs.property("components", components)
    doLast {
        val forbidden = listOf("com.google.android.gms", "com.google.firebase", "com.google.android.play",
            "com.crashlytics", "com.google.mlkit")
        val problems = components.get().filter { component -> forbidden.any { component.startsWith(it) } }
        check(problems.isEmpty()) { "Dependencies not accepted by F-Droid: $problems" }
    }
}
tasks.named("check") { dependsOn(checkFreeDependencies) }
tasks.matching { it.name == "preReleaseBuild" }.configureEach { dependsOn(checkFreeDependencies) }

/** Creates the privacy policy shown in the app from the one of the web page, so there is only one source. */
abstract class PrivacyPolicyTask : DefaultTask() {
    @get:InputFile
    @get:PathSensitive(PathSensitivity.NONE)
    abstract val source: RegularFileProperty

    @get:OutputDirectory
    abstract val assets: DirectoryProperty

    @TaskAction
    fun convert() {
        val page = source.get().asFile.readText()
        val text = page.replace(Regex("\\A---\n.*?\n---\n", RegexOption.DOT_MATCHES_ALL), "")
            .replace(Regex("^#+ ", RegexOption.MULTILINE), "")
            .replace(Regex("^- ", RegexOption.MULTILINE), "• ")
            .replace(Regex("\\[([^]]+)]\\(([^)]+)\\)"), "$1 ($2)")
        check(!Regex("[*_`{}\\[\\]]|^---", RegexOption.MULTILINE).containsMatchIn(text)) {
            "The privacy policy uses formatting which is not converted to plain text"
        }
        assets.file("privacy.txt").get().asFile.writeText(text)
    }
}
val privacyPolicy = tasks.register<PrivacyPolicyTask>("privacyPolicy") {
    source = rootProject.file("../web/privacy.md")
}
androidComponents.onVariants { it.sources.assets?.addGeneratedSourceDirectory(privacyPolicy, PrivacyPolicyTask::assets) }
