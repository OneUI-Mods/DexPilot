package net.ryuya_dev.installoptimization

internal data class LicenseEntry(
    val id: String,
    val title: String,
    val license: String,
    val body: String,
    val version: String = "",
) {
    val isApp get() = id == "project"

    fun matches(query: String): Boolean {
        val term = query.trim()
        if (listOf(title, id, license, version).any { it.contains(term, ignoreCase = true) }) return true

        // 本文では単語の先頭から照合し、「MIT」が「limited」などに一致するのを防ぐ。
        return Regex("""\b${Regex.escape(term)}""", RegexOption.IGNORE_CASE).containsMatchIn(body)
    }
}

internal fun parseLicenses(app: String, read: (String) -> String): List<LicenseEntry> {
    val apache = read("ui-licenses/apache.txt")
    val project = read("ui-licenses/project.txt")
    return listOf(
        LicenseEntry("project", app, "MIT", project),
        LicenseEntry("androidx", "AndroidX", "Apache-2.0", apache),
        LicenseEntry("com.google.android.material:material", "Material Components", "Apache-2.0", apache),
        LicenseEntry("io.github.libxposed:service", "libxposed Service", "Apache-2.0", apache),
        LicenseEntry(
            "org.luckypray:dexkit", "DexKit", "LGPL-3.0 / Apache-2.0",
            read("ui-licenses/dexkit.txt"), "2.3.1",
        ),
        LicenseEntry(
            "dev.rikka.ndk.thirdparty:cxx", "LLVM libc++", "Apache-2.0 WITH LLVM-exception",
            read("ui-licenses/libcxx.txt"), "1.2.0",
        ),
        LicenseEntry("com.google.flatbuffers:flatbuffers-java", "FlatBuffers", "Apache-2.0", apache, "23.5.26"),
        LicenseEntry(
            "org.jetbrains.kotlin:kotlin-stdlib", "Kotlin", "Apache-2.0",
            read("ui-licenses/kotlin.txt"), "2.5.0",
        ),
        LicenseEntry("dev.ryuya.xposedkit:xposed-runtime-kit", "xposed-runtime-kit", "MIT", project, "0.2.2"),
    )
}
