package com.khm.snippets.android.feature.settings

import com.khm.snippets.android.R

/** A licence whose text ships with the app. */
enum class OpenSourceLicense(val shortName: String, val textRes: Int) {
    Apache2("Apache-2.0", R.raw.license_apache_2_0),
    Mpl2("MPL-2.0", R.raw.license_mpl_2_0),
    Ofl11("OFL-1.1", R.raw.license_ofl_1_1),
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
val OpenSourceNotices: List<OpenSourceNotice> = listOf(
    OpenSourceNotice(
        "androidx", "AndroidX and Jetpack Compose", "Copyright The Android Open Source Project", OpenSourceLicense.Apache2, listOf("androidx"),
    ),
    OpenSourceNotice("guava", "Guava ListenableFuture", "Copyright The Guava Authors", OpenSourceLicense.Apache2, listOf("com.google.guava")),
    OpenSourceNotice(
        "jetbrains-mono", "JetBrains Mono", "Copyright 2020 The JetBrains Mono Project Authors", OpenSourceLicense.Ofl11,
    ),
    OpenSourceNotice("jspecify", "JSpecify", "Copyright The JSpecify Authors", OpenSourceLicense.Apache2, listOf("org.jspecify")),
    OpenSourceNotice(
        "kotlin", "Kotlin, kotlinx.coroutines and kotlinx.serialization", "Copyright JetBrains s.r.o. and contributors",
        OpenSourceLicense.Apache2, listOf("org.jetbrains"),
    ),
    OpenSourceNotice("material-symbols", "Material Symbols", "Copyright Google LLC", OpenSourceLicense.Apache2),
    OpenSourceNotice("okhttp", "OkHttp and Okio", "Copyright Square, Inc.", OpenSourceLicense.Apache2, listOf("com.squareup.okhttp3", "com.squareup.okio")),
    // OkHttp carries it as an asset.
    OpenSourceNotice("public-suffix-list", "Public Suffix List", "Mozilla Foundation, https://publicsuffix.org", OpenSourceLicense.Mpl2),
)
