import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

val localProperties = Properties().apply {
    rootProject.file("local.properties").takeIf { it.isFile }?.inputStream()?.use(::load)
}

/**
 * The CloudKit API token of one environment (`docs/spec/05-icloud.md` §3.2), or an empty text: the
 * build then has no iCloud at all. `local.properties`, else the environment (`SNIPPETS_ICLOUD_API_TOKEN_…`).
 */
fun iCloudToken(environment: String): String =
    (localProperties.getProperty("snippets.icloud.apiToken.$environment")
        ?: providers.environmentVariable("SNIPPETS_ICLOUD_API_TOKEN_${environment.uppercase()}").orNull)?.trim().orEmpty()

fun com.android.build.api.dsl.ApplicationBuildType.iCloud(environment: String, callbackHost: String) {
    val token = iCloudToken(environment)
    require(token.all { it in '!'..'~' && it != '"' && it != '\\' }) { "snippets.icloud.apiToken.$environment is not a token" }
    buildConfigField("String", "ICLOUD_API_TOKEN", "\"$token\"")
    buildConfigField("String", "ICLOUD_ENVIRONMENT", "\"$environment\"")
    manifestPlaceholders["hasICloud"] = token.isNotEmpty().toString()
    // Both builds can be installed: each claims an address of its own.
    manifestPlaceholders["iCloudCallbackHost"] = callbackHost
}

android {
    namespace = "com.khm.snippets.android"
    compileSdk = 36

    defaultConfig {
        applicationId = "com.khm.snippets.android"
        minSdk = 28
        targetSdk = 36
        versionCode = 1
        versionName = "0.2.0"
        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        buildConfigField("boolean", "SNIPPETS_CLOUD", (localProperties.getProperty("snippets.cloud") == "true").toString())
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            iCloud("development", callbackHost = "signed-in-dev")
        }
        release {
            iCloud("production", callbackHost = "signed-in")
            isMinifyEnabled = true
            isShrinkResources = true
            proguardFiles(getDefaultProguardFile("proguard-android-optimize.txt"), "proguard-rules.pro")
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

dependencies {
    implementation(project(":core"))

    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material3.adaptive)
    implementation(libs.androidx.compose.material3.adaptive.layout)
    implementation(libs.androidx.compose.material3.adaptive.navigation)
    // `@Preview` lives in src/debug: sample text has no place in a release build.
    debugImplementation(libs.androidx.compose.ui.tooling.preview)
    debugImplementation(libs.androidx.compose.ui.tooling)

    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.navigation3)
    implementation(libs.androidx.navigation3.runtime)
    implementation(libs.androidx.navigation3.ui)
    implementation(libs.androidx.biometric)
    implementation(libs.androidx.browser)
    implementation(libs.androidx.work.runtime)
    implementation(libs.androidx.core.splashscreen)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(project(path = ":core", configuration = "iCloudTests"))

    androidTestImplementation(platform(libs.androidx.compose.bom))
    androidTestImplementation(libs.androidx.compose.ui.test.junit4)
    androidTestImplementation(libs.androidx.test.ext.junit)
    androidTestImplementation(libs.androidx.test.runner)
    // The crypto and Unicode tests of `:core`, run on the device's own providers.
    androidTestImplementation(project(path = ":core", configuration = "deviceTests"))
    androidTestImplementation(libs.kotlin.test.junit)
    androidTestImplementation(libs.kotlinx.coroutines.test)
    debugImplementation(libs.androidx.compose.ui.test.manifest)
}
