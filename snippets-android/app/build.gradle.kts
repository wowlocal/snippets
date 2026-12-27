import java.util.Properties

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.baselineprofile)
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

fun com.android.build.api.dsl.ApplicationBuildType.iCloud(environment: String) {
    val token = iCloudToken(environment)
    require(token.all { it in '!'..'~' && it != '"' && it != '\\' }) { "snippets.icloud.apiToken.$environment is not a token" }
    buildConfigField("String", "ICLOUD_API_TOKEN", "\"$token\"")
    buildConfigField("String", "ICLOUD_ENVIRONMENT", "\"$environment\"")
    manifestPlaceholders["hasICloud"] = token.isNotEmpty().toString()
}

/**
 * Snippets Cloud (`docs/spec/04-snippets-cloud.md` §2), off by default: `snippets.cloud=true` puts it
 * into the app and `snippets.cloud.url` names the one server it may ever talk to. Without both,
 * nothing in the app can reach the service.
 */
val hasSnippetsCloud = localProperties.getProperty("snippets.cloud") == "true"
val snippetsCloudUrl = localProperties.getProperty("snippets.cloud.url")?.trim().orEmpty()
require(snippetsCloudUrl.isEmpty() || Regex("https://[A-Za-z0-9.\\-\\[\\]:]+").matches(snippetsCloudUrl)) {
    "snippets.cloud.url is not of the form https://host[:port]"
}

/**
 * Whether a build with the iCloud of [environment] contains Google's code scanner: it does when it
 * has something to scan, which is iCloud's link code or an invitation of Snippets Cloud.
 * `snippets.scanner=false` leaves the scanner out all the same: codes are then typed or pasted, and
 * no screen offers to scan.
 */
fun hasCodeScanner(environment: String): Boolean =
    localProperties.getProperty("snippets.scanner")?.trim() != "false" && (hasSnippetsCloud || iCloudToken(environment).isNotEmpty())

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
        buildConfigField("boolean", "SNIPPETS_CLOUD", hasSnippetsCloud.toString())
        buildConfigField("String", "SNIPPETS_CLOUD_URL", "\"$snippetsCloudUrl\"")
    }

    buildTypes {
        debug {
            applicationIdSuffix = ".debug"
            iCloud("development")
        }
        release {
            iCloud("production")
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

    packaging {
        resources {
            // JSch and Bouncy Castle both have these, for OSGi.
            excludes += "META-INF/versions/*/OSGI-INF/MANIFEST.MF"
            // Bouncy Castle is used by JSch's key exchange alone and must not be found as a
            // security provider; its other files are the texts of a certificate checker.
            excludes += "META-INF/services/java.security.Provider"
            excludes += "org/bouncycastle/**"
        }
    }
}

// The token decides per build type, so the scanner does too (also in the build types of the baseline
// profile, which are made from `release`).
androidComponents {
    onVariants { variant ->
        val hasScanner = hasCodeScanner(if (variant.buildType == "debug") "development" else "production")
        variant.sources.kotlin?.addStaticSourceDirectory("src/scanner/${if (hasScanner) "google" else "none"}/kotlin")
        if (hasScanner) {
            variant.sources.manifests.addStaticManifestFile("src/scanner/google/AndroidManifest.xml")
            variant.proguardFiles.add(layout.projectDirectory.file("src/scanner/google/proguard-rules.pro"))
        }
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
    if (hasCodeScanner("development")) debugImplementation(libs.play.services.code.scanner)
    if (hasCodeScanner("production")) releaseImplementation(libs.play.services.code.scanner)
    // Hands the baseline profile to the system on devices where the store does not.
    implementation(libs.androidx.profileinstaller)
    baselineProfile(project(":baselineprofile"))

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
    testImplementation(project(path = ":core", configuration = "iCloudTests"))
    testImplementation(project(path = ":core", configuration = "cloudTests"))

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
