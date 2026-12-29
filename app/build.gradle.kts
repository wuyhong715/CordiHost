plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "io.github.cordihost"
    compileSdk = 36
    val cordiVersionCode = providers.gradleProperty("cordiVersionCode").orElse("8").get().toInt()
    val cordiVersionName = providers.gradleProperty("cordiVersionName").orElse("0.7.2").get()
    val releaseStoreFile = providers.environmentVariable("CORDIHOST_RELEASE_KEYSTORE")
    val releaseStorePassword = providers.environmentVariable("CORDIHOST_RELEASE_STORE_PASSWORD")
    val releaseKeyAlias = providers.environmentVariable("CORDIHOST_RELEASE_KEY_ALIAS")
    val releaseKeyPassword = providers.environmentVariable("CORDIHOST_RELEASE_KEY_PASSWORD")
    val releaseSigningConfigured = listOf(
        releaseStoreFile,
        releaseStorePassword,
        releaseKeyAlias,
        releaseKeyPassword,
    ).all { it.isPresent }

    defaultConfig {
        applicationId = "io.github.cordihost"
        minSdk = 28
        targetSdk = 36
        versionCode = cordiVersionCode
        versionName = cordiVersionName
        ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
        testInstrumentationRunner = "io.github.cordihost.HostTestRunner"
    }

    signingConfigs {
        if (releaseSigningConfigured) {
            create("release") {
                storeFile = file(releaseStoreFile.get())
                storePassword = releaseStorePassword.get()
                keyAlias = releaseKeyAlias.get()
                keyPassword = releaseKeyPassword.get()
                // Keep the intermediate APK compatible with OEM installers
                // that still inspect the legacy JAR certificate. The release
                // workflow applies the final v1/v2 signing after AGP packaging.
                enableV1Signing = true
                enableV2Signing = true
                // The release workflow re-signs with v1/v2 for OEM installer
                // compatibility. Keep AGP from producing a v3-only interim APK.
                enableV3Signing = false
            }
        }
    }

    buildTypes {
        getByName("release") {
            // The release workflow supplies a persistent key. Local release
            // builds remain possible for inspection when no key is available.
            if (releaseSigningConfigured) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    buildFeatures {
        aidl = true
        buildConfig = true
        compose = true
    }
    sourceSets.named("main") {
        assets.directories.add("../dist/assets")
        jniLibs.directories.add("../dist/jniLibs")
    }
    packaging {
        jniLibs {
            useLegacyPackaging = true
            // Already stripped by the NDK linker or upstream. A second
            // llvm-strip can misalign patched 16 KiB LOAD segments.
            keepDebugSymbols += "**/*.so"
        }
    }
    androidResources { noCompress += "chz" }
    testOptions {
        unitTests.all {
            it.systemProperty("robolectric.dependency.repo.url", "https://repo.maven.apache.org/maven2")
        }
    }
    lint { abortOnError = true }
}

dependencies {
    implementation("androidx.activity:activity-compose:1.10.0")
    implementation("androidx.compose.ui:ui:1.7.6")
    implementation("androidx.compose.material3:material3:1.3.1")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.webkit:webkit:1.14.0")
    implementation("dev.rikka.shizuku:api:13.1.5")
    implementation("dev.rikka.shizuku:provider:13.1.5")

    testImplementation("junit:junit:4.13.2")
    testImplementation("org.json:json:20240303")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.compose.ui:ui-test-junit4:1.7.6")
    debugImplementation("androidx.compose.ui:ui-test-manifest:1.7.6")
}
