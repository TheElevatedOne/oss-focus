import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

val sdk = (findProperty("compileSdk") as String?)?.toInt() ?: 37

android {
    namespace = "red.elevated.ossfocus"
    compileSdk = sdk
    ndkVersion = "28.2.13676358"

    defaultConfig {
        applicationId = "red.elevated.ossfocus"
        minSdk = 26 // Android 8.0
        targetSdk = sdk
        versionCode = 3 // major * 10000 + minor * 100 + patch
        versionName = "0.0.3-alpha"

        ndk { abiFilters += listOf("arm64-v8a", "armeabi-v7a", "x86_64") }
        externalNativeBuild {
            cmake {
                cppFlags += listOf("-std=c++17", "-O3", "-fno-exceptions", "-fno-rtti")
                arguments += listOf("-DANDROID_STL=c++_static", "-DCMAKE_BUILD_TYPE=Release")
            }
        }
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
            version = "3.22.1"
        }
    }

    // The release key: OSSFOCUS_KEYSTORE and its passwords, else the file ~/.android/oss-focus/release.properties
    // (storeFile, storePassword, keyAlias, keyPassword) on a developer's machine. Releases signed with it install
    // over each other. Without either the release is signed with this machine's debug key.
    val keyFile = File(System.getProperty("user.home"), ".android/oss-focus/release.properties")
    val keyProps = Properties().apply { if (keyFile.isFile) keyFile.inputStream().use { load(it) } }
    fun key(env: String, prop: String): String? =
        System.getenv(env)?.takeIf { it.isNotBlank() } ?: keyProps.getProperty(prop)?.takeIf { it.isNotBlank() }
    val releaseKeystore = key("OSSFOCUS_KEYSTORE", "storeFile")?.let { file(it) }?.takeIf { it.exists() }
    signingConfigs {
        if (releaseKeystore != null) {
            create("release") {
                storeFile = releaseKeystore
                storePassword = key("OSSFOCUS_KEYSTORE_PASSWORD", "storePassword")
                keyAlias = key("OSSFOCUS_KEY_ALIAS", "keyAlias")
                keyPassword = key("OSSFOCUS_KEY_PASSWORD", "keyPassword") ?: key("OSSFOCUS_KEYSTORE_PASSWORD", "storePassword")
            }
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
            signingConfig = signingConfigs.getByName(if (releaseKeystore != null) "release" else "debug")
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

    packaging {
        resources.excludes += setOf("META-INF/{AL2.0,LGPL2.1}")
    }

    testOptions {
        // The planner tests run on the PC: Android classes they only pass through answer with defaults.
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.exifinterface)
    implementation(libs.kotlinx.coroutines.android)

    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.compose.material3)
    implementation(libs.compose.material.icons.extended)

    implementation(libs.zxing.core)

    testImplementation(libs.junit)
    // The real org.json: the one in android.jar is only a stub on the PC.
    testImplementation(libs.org.json)
}

// Test builds were handed out with code 100 before the first release: they keep it, so a new one installs over them.
androidComponents {
    onVariants(selector().withBuildType("debug")) { variant ->
        variant.outputs.forEach { it.versionCode.set(100) }
    }
}
