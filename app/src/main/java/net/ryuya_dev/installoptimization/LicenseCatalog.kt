package net.ryuya_dev.installoptimization

internal data class LicenseEntry(
    val id: String,
    val title: String,
    val license: String,
    val body: String,
    val version: String = "",
) {
    val isApp get() = id == "project"

    fun matches(query: String): Boolean =
        listOf(title, id, license, version).any { it.contains(query.trim(), ignoreCase = true) }
}

internal fun parseLicenses(app: String, read: (String) -> String): List<LicenseEntry> {
    val apache = read("ui-licenses/apache.txt")
    return listOf(
        LicenseEntry("project", app, "MIT", read("ui-licenses/project.txt")),
        LicenseEntry("androidx", "AndroidX", "Apache-2.0", apache),
        LicenseEntry("com.google.android.material:material", "Material Components", "Apache-2.0", apache),
        LicenseEntry("io.github.libxposed:service", "libxposed Service", "Apache-2.0", apache),
    )
}
