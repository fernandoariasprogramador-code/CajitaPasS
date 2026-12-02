import java.io.File

plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

fun resolveConfigValue(propName: String, envName: String): String {
    val prop = project.findProperty(propName)?.toString()?.trim()
    if (!prop.isNullOrEmpty()) return prop
    return System.getenv(envName)?.trim().orEmpty()
}

val resolvedVersionCode = (
    resolveConfigValue("cpsVersionCode", "CPS_VERSION_CODE").toIntOrNull()
        ?: System.getenv("GITHUB_RUN_NUMBER")?.trim()?.toIntOrNull()
        ?: 1
    ).coerceAtLeast(1)

val resolvedVersionName = resolveConfigValue("cpsVersionName", "CPS_VERSION_NAME")
    .ifEmpty { "1.0.$resolvedVersionCode" }

val keystorePath = resolveConfigValue("cpsKeystorePath", "CPS_KEYSTORE_PATH")
val keystorePassword = resolveConfigValue("cpsKeystorePassword", "CPS_KEYSTORE_PASSWORD")
val keyAlias = resolveConfigValue("cpsKeyAlias", "CPS_KEY_ALIAS")
val keyPassword = resolveConfigValue("cpsKeyPassword", "CPS_KEY_PASSWORD")
val hasReleaseSigning = keystorePath.isNotEmpty() &&
    File(keystorePath).exists() &&
    keystorePassword.isNotEmpty() &&
    keyAlias.isNotEmpty() &&
    keyPassword.isNotEmpty()

android {
    namespace = "com.cajitapaas"
    compileSdk = 34

    defaultConfig {
        applicationId = "com.cajitapaas"
        minSdk = 28
        targetSdk = 34
        versionCode = resolvedVersionCode
        versionName = resolvedVersionName

        buildConfigField(
            "String",
            "UPDATE_MANIFEST_URL",
            "\"https://github.com/fernandoariasprogramador-code/CajitaPasS/releases/latest/download/version.json\""
        )

        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    buildFeatures {
        buildConfig = true
    }

    signingConfigs {
        create("release") {
            if (hasReleaseSigning) {
                storeFile = file(keystorePath)
                storePassword = keystorePassword
                this.keyAlias = keyAlias
                this.keyPassword = keyPassword
            }
        }
    }

    buildTypes {
        release {
            isMinifyEnabled = false
            if (hasReleaseSigning) {
                signingConfig = signingConfigs.getByName("release")
            }
        }
    }

    packaging {
        jniLibs {
            useLegacyPackaging = true
            keepDebugSymbols += listOf("**/*.so")
        }
    }

    androidResources {
        noCompress += listOf("xz", "tar", "zst", "zip")
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    kotlinOptions {
        jvmTarget = "17"
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.security:security-crypto:1.0.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
}
