import org.gradle.api.tasks.testing.logging.TestExceptionFormat
import org.gradle.api.tasks.testing.logging.TestLogEvent
import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlin.jvm)
    alias(libs.plugins.kotlin.serialization)
    alias(libs.plugins.animalsniffer)
}

java {
    sourceCompatibility = JavaVersion.VERSION_17
    targetCompatibility = JavaVersion.VERSION_17
}

kotlin {
    compilerOptions {
        jvmTarget = JvmTarget.JVM_17
        // Compile against the JDK 17 API whichever JDK runs Gradle.
        freeCompilerArgs.add("-Xjdk-release=17")
    }
}

// :core also runs on Android, so main code may only use JDK APIs that exist on API 28.
// `./gradlew :core:animalsnifferMain` (part of `check`) fails on anything else.
animalsniffer {
    sourceSets = listOf(project.sourceSets.main.get())
}

dependencies {
    signature(variantOf(libs.android.api28.signature) { artifactType("signature") })

    // Public API exposes Flow and StateFlow.
    api(libs.kotlinx.coroutines.core)
    implementation(libs.kotlinx.serialization.json)
    implementation(libs.okhttp)
    implementation(libs.jsch)
    // Only for JSch, which finds it by class name. Never registered as a security provider.
    runtimeOnly(libs.bouncycastle)

    testImplementation(libs.junit)
    testImplementation(libs.kotlin.test.junit)
    testImplementation(libs.kotlinx.coroutines.test)
}

tasks.withType<Test>().configureEach {
    // The suites are independent (own temp folders, own loopback ports). Two processes by
    // default, because several builds often share this machine; -PtestForks=4 when it is idle.
    maxParallelForks = providers.gradleProperty("testForks").orElse("2").get().toInt()
    // Long runs of the sync simulations: -Pengine.simulations=20000 -Pengine.threads=8.
    systemProperties(providers.gradlePropertiesPrefixedBy("engine.").get())
    // The Git push of 25 MB needs 200 to 300 MB of it for a moment, beside whatever the suites
    // before it left, and so does a library of 10,000 records: with two processes, each running
    // half of the suites, 1 GB was not always enough.
    maxHeapSize = "2g"
    // A failure on a build machine has to say what it was: the reports stay there.
    testLogging {
        exceptionFormat = TestExceptionFormat.FULL
        events(TestLogEvent.FAILED)
    }
}

// The tests that answer differently on another runtime (crypto providers, Unicode tables, number
// formatting), for `:app`'s instrumented tests: the same classes and fixtures, on a device.
val deviceTestJar by tasks.registering(Jar::class) {
    archiveClassifier = "device-tests"
    from(sourceSets.test.get().output) {
        include("com/khm/snippets/core/crypto/**")
        include("com/khm/snippets/core/canonical/**")
        include("com/khm/snippets/core/text/**")
        include("com/khm/snippets/core/review/crypto/**")
        include("com/khm/snippets/core/review/foundation/**")
        include("com/khm/snippets/core/json/SwiftVectors*")
        include("fixtures/foundation/**", "fixtures/linux/**", "fixtures/review-*/**", "vectors/swift/**")
        // Measures CPU time with java.lang.management, which Android does not have.
        exclude("com/khm/snippets/core/text/ForeignTextGrowthTest*")
        // Starts a second JVM.
        exclude("com/khm/snippets/core/review/foundation/TableStartup*")
        // Millions of cases, minutes on a device. They passed there once (API 35); the smaller
        // corpora over the same code stay.
        exclude("com/khm/snippets/core/review/crypto/SwiftDoubleMassTest*")
        exclude("com/khm/snippets/core/text/FoundationPrecomposedTest*")
        exclude("com/khm/snippets/core/text/FoundationTextCorpusTest*")
        exclude("com/khm/snippets/core/review/foundation/AtomicWriteAdversarialTest*")
    }
}

val deviceTests by configurations.creating {
    isCanBeConsumed = true
    isCanBeResolved = false
}

artifacts.add(deviceTests.name, deviceTestJar)

// The imitation of Apple's web service, for `:app`'s tests of linking a device.
val iCloudTestJar by tasks.registering(Jar::class) {
    archiveClassifier = "icloud-tests"
    from(sourceSets.test.get().output) { include("com/khm/snippets/core/icloud/testing/FakeCloudKit*") }
}

val iCloudTests by configurations.creating {
    isCanBeConsumed = true
    isCanBeResolved = false
}

artifacts.add(iCloudTests.name, iCloudTestJar)

// The imitation of the Snippets Cloud service and the real Git server, for `:app`'s tests of its screens. JVM only.
val cloudTestJar by tasks.registering(Jar::class) {
    archiveClassifier = "cloud-tests"
    from(sourceSets.test.get().output) {
        include("com/khm/snippets/core/cloud/testing/FakeCloudServer*", "com/khm/snippets/core/cloud/testing/CloudTestServer*")
        include("com/khm/snippets/core/cloud/JdkEd25519*")
        include("com/khm/snippets/core/git/testing/Git*", "com/khm/snippets/core/git/testing/ProcessGitSshConnector*")
    }
}

val cloudTests by configurations.creating {
    isCanBeConsumed = true
    isCanBeResolved = false
}

artifacts.add(cloudTests.name, cloudTestJar)
