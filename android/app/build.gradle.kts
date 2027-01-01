plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "website.ctrlaltorion.opengriffies"
    compileSdk = 35

    defaultConfig {
        applicationId = "website.ctrlaltorion.opengriffies"
        minSdk = 26
        targetSdk = 35
        versionCode = 6
        versionName = "0.4.0"
    }

    val releaseKeystore = file(System.getenv("OPENGRIFFIES_KEYSTORE") ?: "/Users/ec2-user/android-tools/opengriffies-release.jks")
    val hasReleaseKeystore = releaseKeystore.exists()

    signingConfigs {
        if (hasReleaseKeystore) {
            create("release") {
                storeFile = releaseKeystore
                storePassword = System.getenv("OPENGRIFFIES_KEYSTORE_PASSWORD") ?: "opengriffies-release"
                keyAlias = "opengriffies"
                keyPassword = System.getenv("OPENGRIFFIES_KEY_PASSWORD") ?: "opengriffies-release"
            }
        }
    }

    flavorDimensions += "store"
    productFlavors {
        create("standard") {
            dimension = "store"
        }
        create("fdroid") {
            dimension = "store"
            // Separate app: installs next to the normal build. App name is in src/fdroid/res.
            applicationIdSuffix = ".fdroid"
            versionNameSuffix = "-fdroid"
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            // No keystore here (for example on the F-Droid build server): build unsigned,
            // F-Droid signs it. Builds with a keystore still get signed.
            signingConfig = if (hasReleaseKeystore) signingConfigs.getByName("release") else null
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        compose = true
    }
    packaging {
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

dependencies {
    implementation(platform("androidx.compose:compose-bom:2024.12.01"))
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.ui:ui-graphics")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-core")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.9.0")
    implementation("io.coil-kt:coil-compose:2.7.0")
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    testImplementation("junit:junit:4.13.2")
}
