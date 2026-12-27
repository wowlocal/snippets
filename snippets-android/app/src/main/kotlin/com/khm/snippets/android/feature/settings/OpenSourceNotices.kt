package com.khm.snippets.android.feature.settings

import android.content.res.Resources
import com.khm.snippets.android.R
import com.khm.snippets.android.platform.SCANNER_PARTS

/** A licence whose text ships with the app, as a raw resource or as an asset. */
enum class OpenSourceLicense(val shortName: String, private val textRes: Int = 0, private val asset: String? = null) {
    Apache2("Apache-2.0", R.raw.license_apache_2_0),
    Mpl2("MPL-2.0", R.raw.license_mpl_2_0),
    Ofl11("OFL-1.1", R.raw.license_ofl_1_1),

    // One file with the texts and copyright lines of JSch and of the two libraries inside it.
    JschBsd3("BSD-3-Clause", asset = "licenses/JSch-LICENSE.txt"),
    JschIsc("ISC", asset = "licenses/JSch-LICENSE.txt"),
    BouncyCastleMit("MIT", asset = "licenses/BouncyCastle-LICENSE.txt"),
    ;

    /** Blocks. */
    fun text(resources: Resources): String =
        (if (asset == null) resources.openRawResource(textRes) else resources.assets.open(asset)).bufferedReader().use { it.readText() }
}

/**
 * One entry of `Open-Source Notices`. Names and copyright lines are the projects' own and are not
 * translated, so they are not string resources.
 *
 * @param groups Maven groups this entry covers; `NoticesTest` fails when the app ships a library
 *   whose group no entry covers.
 */
class OpenSourceNotice(val id: String, val name: String, val copyright: String, val license: OpenSourceLicense, val groups: List<String> = emptyList())

/** Everything third-party inside the app. Add an entry together with the dependency. */
val OpenSourceNotices: List<OpenSourceNotice> = listOfNotNull(
    OpenSourceNotice(
        "androidx", "AndroidX and Jetpack Compose", "Copyright The Android Open Source Project", OpenSourceLicense.Apache2, listOf("androidx"),
    ),
    OpenSourceNotice(
        "bouncycastle", "Bouncy Castle", "Copyright 2000-2026 The Legion of the Bouncy Castle Inc.",
        OpenSourceLicense.BouncyCastleMit, listOf("org.bouncycastle"),
    ),
    SCANNER_PARTS?.let { OpenSourceNotice("google-scanner", it, "Copyright Google LLC", OpenSourceLicense.Apache2, listOf("com.google.android.gms")) },
    OpenSourceNotice("guava", "Guava ListenableFuture", "Copyright The Guava Authors", OpenSourceLicense.Apache2, listOf("com.google.guava")),
    OpenSourceNotice(
        "jetbrains-mono", "JetBrains Mono", "Copyright 2020 The JetBrains Mono Project Authors", OpenSourceLicense.Ofl11,
    ),
    // JZlib and jBCrypt come inside JSch, not as libraries of their own.
    OpenSourceNotice("jbcrypt", "jBCrypt", "Copyright 2006 Damien Miller", OpenSourceLicense.JschIsc),
    OpenSourceNotice("jsch", "JSch", "Copyright 2002-2018 ymnk, JCraft, Inc.", OpenSourceLicense.JschBsd3, listOf("com.github.mwiede")),
    OpenSourceNotice("jspecify", "JSpecify", "Copyright The JSpecify Authors", OpenSourceLicense.Apache2, listOf("org.jspecify")),
    OpenSourceNotice("jzlib", "JZlib", "Copyright 2000-2011 ymnk, JCraft, Inc.", OpenSourceLicense.JschBsd3),
    OpenSourceNotice(
        "kotlin", "Kotlin, kotlinx.coroutines and kotlinx.serialization", "Copyright JetBrains s.r.o. and contributors",
        OpenSourceLicense.Apache2, listOf("org.jetbrains"),
    ),
    OpenSourceNotice("material-symbols", "Material Symbols", "Copyright Google LLC", OpenSourceLicense.Apache2),
    OpenSourceNotice("okhttp", "OkHttp and Okio", "Copyright Square, Inc.", OpenSourceLicense.Apache2, listOf("com.squareup.okhttp3", "com.squareup.okio")),
    // OkHttp carries it as an asset.
    OpenSourceNotice("public-suffix-list", "Public Suffix List", "Mozilla Foundation, https://publicsuffix.org", OpenSourceLicense.Mpl2),
)
