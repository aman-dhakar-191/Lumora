plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
    id("com.google.gms.google-services")
}

// Release workflow supplies -PappVersionName from the vX.Y.Z tag.
// Pack versionCode so Android always sees a monotonically increasing integer.
val appVersionName = (findProperty("appVersionName") as String?)?.removePrefix("v") ?: "0.1.0"
val versionParts = appVersionName.substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }
val (majorVersion, minorVersion, patchVersion) = (versionParts + List(3) { 0 }).take(3)
val appVersionCode = majorVersion * 10_000 + minorVersion * 100 + patchVersion
val signingKeystore = System.getenv("SIGNING_KEYSTORE_PATH")

android {
    namespace = "com.aman.lumora"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.aman.lumora"
        minSdk = 26
        targetSdk = 36
        versionCode = appVersionCode
        versionName = appVersionName
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
    }

    signingConfigs {
        if (signingKeystore != null) {
            create("release") {
                storeFile = file(signingKeystore)
                storePassword = System.getenv("SIGNING_STORE_PASSWORD")
                keyAlias = System.getenv("SIGNING_KEY_ALIAS")
                keyPassword = System.getenv("SIGNING_KEY_PASSWORD")
                enableV2Signing = true
                enableV3Signing = true
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release")
        }
        debug { applicationIdSuffix = ".debug" }
    }

    // Two builds from one code base (src/main is shared):
    //  - insider: everything, under the app id Lumora has always had, released as vX.Y.Z.
    //  - stable:  the gallery only, installable beside insider, released as stable-vX.Y.Z. AI agents and MemoryBook
    //             live in src/insider and its dependencies, so this APK holds none of them
    //             (checked by scripts/check-stable-build.sh). src/stable has the empty counterparts.
    flavorDimensions += "channel"
    productFlavors {
        create("insider") { dimension = "channel" }
        create("stable") {
            dimension = "channel"
            applicationIdSuffix = ".stable"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }
    buildFeatures {
        compose = true
        buildConfig = true
    }
    packaging { resources.excludes += "/META-INF/{AL2.0,LGPL2.1}" }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2025.02.00"))
    implementation("androidx.activity:activity-compose:1.10.1")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.ui:ui-tooling-preview")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")
    implementation("androidx.lifecycle:lifecycle-runtime-compose:2.8.7")
    implementation("androidx.documentfile:documentfile:1.0.1")
    implementation("androidx.biometric:biometric:1.1.0")
    // biometric alone brings an old Fragment; both builds use the same newer one.
    implementation("androidx.fragment:fragment:1.5.7")
    implementation("io.coil-kt:coil-compose:2.7.0")
    implementation("io.coil-kt:coil-video:2.7.0")
    // AI agents (Settings > AI agents, off by default)
    "insiderImplementation"("aman-dhakar-191:agent-tools-sdk:0.17.0@aar")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.10.2")
    implementation("androidx.core:core-ktx:1.16.0")
    implementation("androidx.exifinterface:exifinterface:1.3.7")
    "insiderImplementation"("com.google.mlkit:text-recognition:16.0.1")
    // PC backup: scans the pairing code without a camera permission
    "insiderImplementation"("com.google.android.gms:play-services-code-scanner:16.1.0")
    // Google Drive backup: Google's permission screen and access tokens
    "insiderImplementation"("com.google.android.gms:play-services-auth:21.5.1")
    // MemoryBook: Google sign-in on MemoryBook's Firebase project, pages in Firestore
    "insiderImplementation"(platform("com.google.firebase:firebase-bom:33.7.0"))
    "insiderImplementation"("com.google.firebase:firebase-auth")
    "insiderImplementation"("com.google.firebase:firebase-firestore")
    "insiderImplementation"("androidx.credentials:credentials:1.3.0")
    "insiderImplementation"("androidx.credentials:credentials-play-services-auth:1.3.0")
    "insiderImplementation"("com.google.android.libraries.identity.googleid:googleid:1.1.1")
    "insiderImplementation"("org.jetbrains.kotlinx:kotlinx-coroutines-play-services:1.10.2")
    debugImplementation("androidx.compose.ui:ui-tooling")
    testImplementation("junit:junit:4.13.2")
    androidTestImplementation("androidx.test:runner:1.6.2")
    androidTestImplementation("androidx.test:core-ktx:1.6.1")
    androidTestImplementation("androidx.test.ext:junit:1.2.1")
    androidTestImplementation(platform("androidx.compose:compose-bom:2025.02.00"))
    androidTestImplementation("androidx.compose.ui:ui-test-junit4")
    debugImplementation("androidx.compose.ui:ui-test-manifest")
    // Android's org.json is only a stub on the JVM.
    testImplementation("org.json:json:20240303")
}

// google-services.json is for MemoryBook's Firebase project and only Insider uses it; Stable has no entry there.
tasks.configureEach {
    if (name.startsWith("processStable") && name.endsWith("GoogleServices")) enabled = false
}
