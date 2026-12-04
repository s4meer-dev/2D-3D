plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

android {
    namespace = "dev.capturekit.sample"
    compileSdk = 37
    ndkVersion = "30.0.16248370"   // needed to strip the native libraries

    defaultConfig {
        applicationId = "dev.capturekit.sample"
        minSdk = 26
        targetSdk = 37
        versionCode = 2
        versionName = "1.0.0"
    }

    testOptions {
        unitTests {
            isIncludeAndroidResources = true
            all {
                // Native graphics (needed only for screenshots) aborts the test JVM on the Linux CI runner
                // ("JniConstants: Class not found: java/nio/FloatBuffer"); CI checks the screens in legacy mode.
                val ci = System.getenv("CI") != null
                it.systemProperty("robolectric.graphicsMode", if (ci) "LEGACY" else "NATIVE")
                it.systemProperty("robolectric.pixelCopyRenderMode", "hardware")
                if (!ci) it.systemProperty("ck.shots", layout.buildDirectory.dir("screenshots").get().asFile.path)
                it.systemProperty("ck.results", System.getenv("CK_RESULTS") ?: "")
                it.environment("CK_BUNDLE", System.getenv("CK_BUNDLE") ?: "")
                it.testLogging.showStandardStreams = true
            }
        }
    }

    buildFeatures {
        buildConfig = true
        compose = true
    }

    buildTypes {
        release {
            ndk { abiFilters += "arm64-v8a" }   // ARCore phones are 64-bit; debug builds also carry x86_64 for the emulator
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            // Signed with the debug key until the owner has a release key: installs over a debug build and keeps its scans.
            signingConfig = signingConfigs.getByName("debug")
        }
    }

    flavorDimensions += "mode"
    productFlavors {
        create("standard") {
            dimension = "mode"
        }
        create("field") {
            dimension = "mode"
            applicationIdSuffix = ".field"
            fun esc(s: String) = s.replace("\\", "\\\\").replace("\"", "\\\"")
            // Empty DSN = Sentry off. Telemetry.kt additionally requires telemetry consent.
            val sentryDsn = esc((project.findProperty("SENTRY_DSN") as String?) ?: "")
            buildConfigField("String", "SENTRY_DSN", "\"$sentryDsn\"")
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
}

dependencies {
    implementation(project(":capturekit"))
    // Video to 3D recording with live highlights (ADR 0042)
    implementation(libs.camerax.core)
    implementation(libs.camerax.camera2)
    implementation(libs.camerax.lifecycle)
    implementation(libs.camerax.video)
    implementation(libs.camerax.view)
    debugImplementation(libs.litert)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.foundation)
    implementation(libs.compose.material3)
    implementation(libs.compose.animation)
    implementation(libs.activity.compose)
    implementation(libs.lifecycle.compose)
    implementation(libs.splash)
    // Crash reports exist only in the field flavour: the standard build has no Sentry classes.
    "fieldImplementation"(libs.sentry.android)
    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(platform(libs.compose.bom))
    testImplementation(libs.compose.test)
    debugImplementation(libs.compose.test.manifest)
}
