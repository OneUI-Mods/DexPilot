package net.ryuya_dev.installoptimization

import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LicenseCatalogTest {
    private fun loadCatalog() = parseLicenses("DexPilot") { path ->
        val asset = File("src/main/assets", path)
        assertTrue("ライセンスファイルがありません: $path", asset.isFile)
        asset.readText().also { assertTrue("ライセンス本文が空です: $path", it.isNotBlank()) }
    }

    @Test
    fun catalogKeepsExistingEntriesAndMapsDependenciesToTheirAssets() {
        // 本文の代わりにパスを返し、各項目の参照先を検証する。
        val entries = parseLicenses("DexPilot") { it }
        val expected = listOf(
            LicenseEntry("project", "DexPilot", "MIT", "ui-licenses/project.txt"),
            LicenseEntry("androidx", "AndroidX", "Apache-2.0", "ui-licenses/apache.txt"),
            LicenseEntry("com.google.android.material:material", "Material Components", "Apache-2.0", "ui-licenses/apache.txt"),
            LicenseEntry("io.github.libxposed:service", "libxposed Service", "Apache-2.0", "ui-licenses/apache.txt"),
            LicenseEntry("org.luckypray:dexkit", "DexKit", "LGPL-3.0 / Apache-2.0", "ui-licenses/dexkit.txt", "2.3.1"),
            LicenseEntry(
                "dev.rikka.ndk.thirdparty:cxx", "LLVM libc++", "Apache-2.0 WITH LLVM-exception",
                "ui-licenses/libcxx.txt", "1.2.0",
            ),
            LicenseEntry("com.google.flatbuffers:flatbuffers-java", "FlatBuffers", "Apache-2.0", "ui-licenses/apache.txt", "23.5.26"),
            LicenseEntry("org.jetbrains.kotlin:kotlin-stdlib", "Kotlin", "Apache-2.0", "ui-licenses/kotlin.txt", "2.5.0"),
            LicenseEntry("dev.ryuya.xposedkit:xposed-runtime-kit", "xposed-runtime-kit", "MIT", "ui-licenses/project.txt", "0.2.2"),
        )
        for (entry in expected) {
            assertEquals(entry, entries.single { it.id == entry.id })
        }
    }

    @Test
    fun readsAllAssetsAndIncludesBothGnuLicenseTextsForDexKit() {
        val body = loadCatalog().single { it.id == "org.luckypray:dexkit" }.body
        assertTrue(body.contains("Apache License"))
        assertTrue(body.contains("GNU LESSER GENERAL PUBLIC LICENSE"))
        assertTrue(body.contains("6. Revised Versions of the GNU Lesser General Public License."))
        assertTrue(body.contains("GNU GENERAL PUBLIC LICENSE"))
        assertTrue(body.contains("17. Interpretation of Sections 15 and 16."))
    }

    @Test
    fun searchesMetadataAndLicenseText() {
        val entries = loadCatalog()
        for (entry in entries) {
            assertTrue(entry.matches(entry.title))
            assertTrue(entry.matches(entry.id))
            assertTrue(entry.matches(entry.license))
            if (entry.version.isNotEmpty()) assertTrue(entry.matches(entry.version))
        }
        assertEquals("DexKit", entries.single { it.matches("  gnu general public license  ") }.title)
        assertEquals("LLVM libc++", entries.single { it.matches("LLVM Exceptions") }.title)
        assertEquals("Kotlin", entries.single { it.matches("Boost Software License") }.title)
        assertFalse(entries.single { it.id == "androidx" }.matches("MIT"))
    }
}
