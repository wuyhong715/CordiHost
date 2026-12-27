plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "io.github.cordihost"
    compileSdk = 36
    defaultConfig {
        applicationId = "io.github.cordihost"
        minSdk = 28
        targetSdk = 36
        versionCode = 6
        versionName = "0.6.0"
        ndk { abiFilters += listOf("arm64-v8a", "x86_64") }
        testInstrumentationRunner = "io.github.cordihost.HostTestRunner"
    }

    buildFeatures {
        aidl = true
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
