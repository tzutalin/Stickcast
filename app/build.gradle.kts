import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
}

// Release signing: repo-root keystore.properties (gitignored), else the file named by
// FIRETVMIRROR_KEYSTORE_PROPS. With neither, release builds stay unsigned.
val keystoreProps: Properties? =
    (rootProject.file("keystore.properties").takeIf { it.isFile }
        ?: System.getenv("FIRETVMIRROR_KEYSTORE_PROPS")?.let(::File)?.takeIf { it.isFile })
        ?.let { f -> Properties().also { p -> f.inputStream().use(p::load) } }

android {
    namespace = "com.tzuta.firetvmirror"
    compileSdk = 36
    ndkVersion = "28.2.13676358"

    defaultConfig {
        applicationId = "com.tzuta.firetvmirror"
        minSdk = 25
        targetSdk = 34
        versionCode = 1
        versionName = "1.0.0"

        ndk {
            abiFilters += listOf("armeabi-v7a", "arm64-v8a")
        }
    }

    signingConfigs {
        keystoreProps?.let { props ->
            fun prop(key: String): String =
                requireNotNull(props.getProperty(key)?.takeIf { it.isNotBlank() }) { "keystore.properties is missing $key" }
            create("release") {
                // A relative storeFile resolves against the app/ module directory; prefer an absolute path.
                storeFile = file(prop("storeFile")).also { require(it.isFile) { "Keystore not found: $it" } }
                storePassword = prop("storePassword")
                keyAlias = prop("keyAlias")
                keyPassword = prop("keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfigs.findByName("release")?.let { signingConfig = it }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    externalNativeBuild {
        cmake {
            path = file("src/main/cpp/CMakeLists.txt")
        }
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.media3.exoplayer)
    implementation(libs.androidx.media3.exoplayer.hls)
    implementation(libs.androidx.media3.ui)
    implementation(libs.kotlinx.coroutines.core)

    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
    testImplementation(libs.androidx.test.core)
}
