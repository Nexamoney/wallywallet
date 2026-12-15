// Thin Android application shell (AGP 9 does not allow com.android.application together
// with the Kotlin Multiplatform plugin in one module). All code and resources live in :shared.
val versionNumber = libs.versions.wallyApp.get()
val androidVersionCode = versionNumber.replace(".", "").toInt()

// Android SDK levels in gradle/libs.versions.toml may use dotted notation: "37.2" is API 37, minor API level 2.
fun androidSdkLevel(v: String): Pair<Int, Int> = v.trim().split(".").let { it[0].toInt() to (it.getOrNull(1)?.toInt() ?: 0) }
val androidTargetSdkLevel = androidSdkLevel(libs.versions.androidTargetSdk.get())
// compileSdk must be at least targetSdk; minor API levels only exist on compileSdk, so a dotted targetSdk raises it to that minor
val androidCompileSdkLevel = listOf(androidSdkLevel(libs.versions.androidSdk.get()), androidTargetSdkLevel).maxWith(compareBy({ it.first }, { it.second }))

plugins {
    alias(libs.plugins.android.application)
}

base {
    archivesName = "wally"
}

android {
    namespace = "info.bitcoinunlimited.www.wally.app"
    compileSdk {
        version = androidCompileSdkLevel.let { (major, minor) -> if (minor > 0) release(major) { minorApiLevel = minor } else release(major) }
    }
    defaultConfig {
        applicationId = "info.bitcoinunlimited.www.wally"
        minSdk = libs.versions.androidMinSdk.get().toInt()
        targetSdk = androidTargetSdkLevel.first  // the manifest's targetSdkVersion is a whole API level
        versionCode = androidVersionCode
        versionName = versionNumber
        // The launcher name.  Only the Play Store release is plain "Wally"; the builds that install alongside it are named (and their
        // icons tinted, see src/<build type>/res, made by contrib/tintLauncherIcon.py) so they can be told apart on the phone.
        manifestPlaceholders["appLabel"] = "@string/app_name"
    }
    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
    buildTypes {
        debug {
            // Lets a debug build be installed alongside the Play Store release on the same phone
            applicationIdSuffix = ".debug"
            manifestPlaceholders["appLabel"] = "Wally Debug"  // red icon
            isMinifyEnabled = false
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName("debug")
            ndk.debugSymbolLevel = "FULL"
        }
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.getByName("debug")
            ndk.debugSymbolLevel = "FULL"
        }
        // Identical to release (R8 minified) but installable alongside the Play Store build, to reproduce
        // release-only problems on a phone that has the production wallet installed.
        create("minified") {
            initWith(getByName("release"))
            applicationIdSuffix = ".minified"
            manifestPlaceholders["appLabel"] = "Wally Min"  // teal icon
            matchingFallbacks += listOf("release")
        }
    }
    lint {
        abortOnError = false // Prevents Lint from failing the build
        warningsAsErrors = false // Ensures warnings don't fail the build
    }
    testOptions {
        suites {
            create("journeysTest") {
                assets {
                }
                targets {
                    create("default") {
                    }
                }
                useJunitEngine {
                    inputs += listOf(com.android.build.api.dsl.AgpTestSuiteInputParameters.TESTED_APKS)
                    includeEngines += listOf("journeys-test-engine")
                    enginesDependencies(libs.junit.platform.launcher)
                    enginesDependencies(libs.junit.platform.engine)
                    enginesDependencies(libs.journeys.junit.engine)
                }
                targetVariants += listOf("debug")
            }
        }
    }
}

dependencies {
    implementation(project(":shared"))
    // LeakCanary: auto-watchers active in the debug APK.
    debugImplementation("com.squareup.leakcanary:leakcanary-android:2.14")
}

// This was added because ./gradlew build taskTree was failing with:
// - In plugin 'com.android.internal.version-check' type 'com.android.build.gradle.internal.tasks.ListingFileRedirectTask' property 'listingFile' specifies file '.../build/outputs/apk/debug/output-metadata.json' which doesn't exist.
// Now the ListingFileRedirectTask only runs if the .apk output file exists:
tasks.withType<com.android.build.gradle.internal.tasks.ListingFileRedirectTask>().configureEach {
    onlyIf { listingFile.get().asFile.exists() }
}
