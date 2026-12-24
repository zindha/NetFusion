import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

// Release signing reads keystore.properties at the repo root (gitignored).
// Override with -Pnetfusion.signingProps=/path/to/file for CI.
val signingPropsFile: File = (project.findProperty("netfusion.signingProps") as String?)
    ?.let(::File)
    ?: rootProject.file("keystore.properties")
val signingProps = Properties().apply {
    if (signingPropsFile.exists()) signingPropsFile.inputStream().use(::load)
}
fun signingProp(key: String): String? = signingProps.getProperty(key)
    ?.trim()
    ?.takeIf { it.isNotEmpty() }

android {
    namespace = "com.dzynova.netfusion"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.dzynova.netfusion"
        minSdk = 26
        targetSdk = 36
        versionCode = 5
        versionName = "1.1.0"

        vectorDrawables {
            useSupportLibrary = true
        }
    }

    signingConfigs {
        if (signingProp("storeFile") != null && rootProject.file(signingProp("storeFile")!!).exists()) {
            create("release") {
                storeFile = rootProject.file(signingProp("storeFile")!!)
                storePassword = signingProp("storePassword")
                keyAlias = signingProp("keyAlias")
                keyPassword = signingProp("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            // Bundle native debug symbols (symtab) so Play can symbolicate crashes from
            // bundled .so files like androidx.graphics.
            ndk { debugSymbolLevel = "SYMBOL_TABLE" }
            // Sign with the upload key when the (out-of-repo) keystore is present; the
            // Play Store requires a signed AAB, so a missing keystore fails the release
            // build rather than silently producing a debug-signed artifact.
            if (signingConfigs.findByName("release") != null) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
        debug {
            applicationIdSuffix = ".debug"
            versionNameSuffix = "-debug"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        // Settings reads BuildConfig.VERSION_NAME so the version is declared once.
        buildConfig = true
    }

    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }

    sourceSets {
        // JVM microbenchmarks: compiled with the unit tests so `gradlew test` runs them.
        getByName("test") {
            java.srcDir("src/benchmark/kotlin")
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(project(":core:model"))
    implementation(project(":core:net"))
    implementation(project(":core:download"))

    implementation("androidx.core:core-ktx:1.18.0")
    implementation("androidx.core:core-splashscreen:1.0.1")
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.10.0")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.10.0")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.10.0")

    implementation(platform("androidx.compose:compose-bom:2025.01.00"))
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.compose.material:material-icons-extended")

    debugImplementation("androidx.compose.ui:ui-tooling")

    testImplementation("junit:junit:4.13.2")
}
