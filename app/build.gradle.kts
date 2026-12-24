plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

val releaseSigningVariables = listOf("KEYSTORE_PASSWORD", "KEY_ALIAS", "KEY_PASSWORD")
val releaseSigningValues = releaseSigningVariables.associateWith {
    providers.environmentVariable(it).orNull
}
val requireReleaseSigning = providers.gradleProperty("requireReleaseSigning").orNull == "true"
val useEnvironmentReleaseSigning = requireReleaseSigning ||
    (!providers.gradleProperty("android.injected.signing.store.file").isPresent &&
        releaseSigningValues.values.any { !it.isNullOrBlank() })

if (useEnvironmentReleaseSigning) {
    val missing = releaseSigningVariables.filter { releaseSigningValues[it].isNullOrBlank() }
    if (missing.isNotEmpty()) {
        throw GradleException(
            "Missing release signing environment variables: " + missing.joinToString(", ")
        )
    }
    if (requireReleaseSigning && !file("keystore.jks").isFile) {
        throw GradleException("Required release keystore not found at app/keystore.jks")
    }
}

android {
    ndkVersion = "29.0.14206865"
    compileSdk {
        version = release(37) {
            minorApiLevel = 1
        }
    }
    namespace = "org.nktnet.middor"

    defaultConfig {
        applicationId = "org.nktnet.middor"
        minSdk = 34
        targetSdk = 37
        versionCode = 12
        versionName = "0.3.0"
    }

    buildFeatures {
        compose = true
    }

    testOptions {
        unitTests.isIncludeAndroidResources = true
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_11
        targetCompatibility = JavaVersion.VERSION_11
    }

    dependenciesInfo {
        // https://gitlab.com/fdroid/fdroiddata/-/issues/3330
        includeInApk = false
        includeInBundle = false
    }

    packaging {
        // https://izzyondroid.org/docs/reproducibleBuilds/DebugFailedRBs/#native-library-stripping
        jniLibs.keepDebugSymbols.add("**/*.so")
    }

    signingConfigs {
        if (useEnvironmentReleaseSigning) {
            create("release") {
                storeFile = file("keystore.jks")
                storePassword = releaseSigningValues["KEYSTORE_PASSWORD"]
                keyAlias = releaseSigningValues["KEY_ALIAS"]
                keyPassword = releaseSigningValues["KEY_PASSWORD"]
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            if (useEnvironmentReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.datastore.preferences)
    implementation(libs.androidx.navigation.compose)
    debugImplementation(libs.androidx.compose.ui.tooling)
    testImplementation(libs.junit)
    testImplementation(libs.robolectric)
}
