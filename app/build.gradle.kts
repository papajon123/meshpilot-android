plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "ru.papajon.meshcentralmobile"
    compileSdk = 37
    buildToolsVersion = "36.0.0"

    defaultConfig {
        applicationId = "io.github.papajon123.meshcentral"
        minSdk = 26
        targetSdk = 36
        versionCode = 57
        versionName = "0.16.0"
        // Keep dependency-only locales from taking precedence over a supported system fallback.
        resourceConfigurations.addAll(listOf(
            "en", "ru", "zh", "b+zh+Hans", "b+zh+Hant", "es", "fr", "pt", "de", "ar", "hi", "bn", "ur",
            "ja", "ko", "in", "tr", "vi", "th", "it", "fa", "ta", "te", "mr",
        ))

        // Donation page shown in Settings; an empty value hides the card (e.g. for a store with payment rules).
        buildConfigField("String", "SUPPORT_URL", "\"https://boosty.to/papajon123\"")
        buildConfigField("boolean", "EXTERNAL_UPDATES_ENABLED", "true")

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        testInstrumentationRunnerArguments["clearPackageData"] = "true"
    }

    flavorDimensions += "distribution"
    productFlavors {
        create("direct") {
            dimension = "distribution"
            isDefault = true
        }
        // Store distributions deliver updates through their store: no GitHub update check and no
        // support link. They differ only in the bundled privacy policy naming the store.
        listOf("play", "rustore").forEach { store ->
            create(store) {
                dimension = "distribution"
                buildConfigField("boolean", "EXTERNAL_UPDATES_ENABLED", "false")
                buildConfigField("String", "SUPPORT_URL", "\"\"")
            }
        }
    }

    val releaseKeystoreFile = System.getenv("ANDROID_RELEASE_KEYSTORE_FILE")
    val releasePassword = System.getenv("ANDROID_RELEASE_PASSWORD")
    if (!releaseKeystoreFile.isNullOrBlank() && !releasePassword.isNullOrBlank()) {
        signingConfigs {
            create("releaseLine") {
                storeFile = file(releaseKeystoreFile)
                storePassword = releasePassword
                keyAlias = System.getenv("ANDROID_RELEASE_KEY_ALIAS") ?: "meshcentral_release"
                keyPassword = releasePassword
                storeType = "PKCS12"
            }
        }
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
        }
        release {
            isMinifyEnabled = false
            isDebuggable = false
            signingConfig = signingConfigs.findByName("releaseLine")
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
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
}

kotlin {
    compilerOptions {
        jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17
    }
}

dependencies {
    implementation("androidx.biometric:biometric:1.4.0")
    // MainActivity uses FragmentActivity directly for biometric prompts and Activity Result callbacks.
    implementation("androidx.fragment:fragment:1.9.2")
    implementation("com.google.zxing:core:3.6.0")
    implementation(platform("androidx.compose:compose-bom:2026.09.00"))
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.work:work-runtime-ktx:2.12.0")
    implementation("com.squareup.okhttp3:okhttp:5.5.1")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.11.0")

    debugImplementation("androidx.compose.ui:ui-tooling")
    debugImplementation("androidx.compose.ui:ui-test-manifest")

    testImplementation("junit:junit:4.13.2")
    testImplementation("com.squareup.okhttp3:okhttp-tls:5.5.1")
    testImplementation("org.json:json:20261213")
    testImplementation("com.squareup.okhttp3:mockwebserver:5.5.1")
    androidTestImplementation(platform("androidx.compose:compose-bom:2026.09.00"))
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    androidTestImplementation("androidx.test.ext:junit:1.3.0")
    androidTestImplementation("androidx.test.espresso:espresso-core:3.7.0")
    androidTestImplementation("androidx.test.espresso:espresso-intents:3.7.0")
    androidTestImplementation("com.squareup.okhttp3:mockwebserver:5.5.1")
    androidTestImplementation("com.squareup.okhttp3:okhttp-tls:5.5.1")
    androidTestImplementation("org.conscrypt:conscrypt-android:2.10.0")
}
