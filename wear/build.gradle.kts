import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
}

val signingProps = Properties().apply {
    rootProject.file("keystore.properties").takeIf { it.exists() }?.inputStream()?.use(::load)
}
fun signing(prop: String, env: String): String? = signingProps.getProperty(prop) ?: System.getenv(env)

android {
    namespace = "dev.ii.tools.wear"
    compileSdk = 37

    defaultConfig {
        // Must match :app's applicationId and signing certificate for Wear OS Data Layer.
        applicationId = "net.stelnet.tools"
        minSdk = 30
        targetSdk = 37
        versionCode = (findProperty("iiVersionCode") as String?)?.toIntOrNull() ?: 10701
        versionName = "1.7.1"
    }

    val releaseSigning = signing("storeFile", "II_KEYSTORE_FILE")?.let { file ->
        signingConfigs.create("release") {
            storeFile = file(file)
            storePassword = signing("storePassword", "II_KEYSTORE_PASSWORD")
            keyAlias = signing("keyAlias", "II_KEY_ALIAS")
            keyPassword = signing("keyPassword", "II_KEY_PASSWORD")
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
            signingConfig = releaseSigning ?: signingConfigs.getByName("debug")
        }
        create("dev") {
            initWith(getByName("debug"))
            applicationIdSuffix = ".dev"
            versionNameSuffix = "-dev"
            matchingFallbacks += "debug"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
    }
}

dependencies {
    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(platform(libs.compose.bom))
    implementation(libs.compose.ui)
    implementation(libs.wear.compose.foundation)
    implementation(libs.wear.compose.material)
    implementation(libs.wear.tiles)
    implementation(libs.wear.protolayout)
    implementation(libs.wear.protolayout.material)
    implementation(libs.wear.protolayout.expression)
    implementation(libs.guava)
    implementation(libs.play.services.wearable)
    implementation(libs.coroutines.play.services)
    testImplementation(libs.junit)
}
