import java.util.Properties

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
    id("org.jetbrains.kotlin.plugin.compose")
}

android {
    namespace = "com.z63.sync"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.z63.sync"
        minSdk = 29
        targetSdk = 34
        versionCode = (System.getenv("VERSION_CODE") ?: "1").toInt()
        versionName = System.getenv("VERSION_NAME") ?: "0.9.2"
        // Log receiver (server/log-worker). The token only allows uploads, not reading.
        val logProps = Properties().apply {
            val f = File(System.getProperty("user.home"), ".android/zsync-release.properties")
            if (f.exists()) f.inputStream().use { load(it) }
        }
        val logUrl = System.getenv("ZSYNC_LOG_URL") ?: logProps.getProperty("logUrl") ?: "https://zsync.zkx.ca"
        val logToken = System.getenv("ZSYNC_LOG_TOKEN") ?: logProps.getProperty("logToken") ?: ""
        buildConfigField("String", "LOG_URL", "\"$logUrl\"")
        buildConfigField("String", "LOG_TOKEN", "\"$logToken\"")
    }

    // Release signing: CI passes ZSYNC_* env vars; locally ~/.android/zsync-release.properties.
    // A fixed key matters: re-signing with a new key forces an uninstall, which wipes the
    // client GUID the camera trusts.
    val signProps = Properties().apply {
        val f = File(System.getProperty("user.home"), ".android/zsync-release.properties")
        if (f.exists()) f.inputStream().use { load(it) }
    }
    fun sign(env: String, key: String): String? = System.getenv(env) ?: signProps.getProperty(key)
    val storePath = sign("ZSYNC_KEYSTORE", "storeFile")
    signingConfigs {
        if (storePath != null && File(storePath).exists()) {
            create("release") {
                storeFile = File(storePath)
                storePassword = sign("ZSYNC_KEYSTORE_PASSWORD", "storePassword")
                keyAlias = sign("ZSYNC_KEY_ALIAS", "keyAlias")
                keyPassword = sign("ZSYNC_KEY_PASSWORD", "keyPassword")
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = signingConfigs.findByName("release") ?: signingConfigs.getByName("debug")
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
        buildConfig = true
    }
    testOptions {
        unitTests.isReturnDefaultValues = true
    }
}

dependencies {
    val composeBom = platform("androidx.compose:compose-bom:2024.09.03")
    implementation(composeBom)
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.activity:activity-compose:1.9.3")
    implementation("androidx.lifecycle:lifecycle-runtime-ktx:2.8.7")
    implementation("androidx.lifecycle:lifecycle-viewmodel-compose:2.8.7")
    implementation("androidx.lifecycle:lifecycle-service:2.8.7")
    implementation("androidx.datastore:datastore-preferences:1.1.1")
    implementation("androidx.exifinterface:exifinterface:1.3.7")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    implementation("androidx.compose.ui:ui")
    implementation("androidx.compose.foundation:foundation")
    implementation("androidx.compose.material3:material3")
    implementation("androidx.compose.material:material-icons-extended")

    testImplementation("junit:junit:4.13.2")
}
