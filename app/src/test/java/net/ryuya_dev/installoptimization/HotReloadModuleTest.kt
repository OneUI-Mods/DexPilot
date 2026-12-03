package net.ryuya_dev.installoptimization

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class HotReloadModuleTest {
    @get:Rule val temporary = TemporaryFolder()

    @Test
    fun distinguishesAutomaticAndManualReloadFromOlderModules() {
        assertTrue(HotReloadModule.matches(apk("targetApiVersion: 101\nautoHotReload = TRUE")))
        assertTrue(HotReloadModule.matches(apk("targetApiVersion=102\nautoHotReload=false")))
        assertFalse(HotReloadModule.matches(apk("targetApiVersion=101\nautoHotReload=false")))
        assertFalse(HotReloadModule.matches(apk("targetApiVersion=100\nautoHotReload=true")))
    }

    @Test
    fun needsOneJavaEntrypointAndReadableMetadata() {
        assertTrue(HotReloadModule.matches(apk("targetApiVersion=102", "# comment\n\nfixture.Module\n")))
        assertFalse(HotReloadModule.matches(apk("targetApiVersion=102", "fixture.First\nfixture.Second")))
        assertFalse(HotReloadModule.matches(apk("targetApiVersion=102", null)))
        assertFalse(HotReloadModule.matches(apk("targetApiVersion=102\n" + "#".repeat(17_000))))
        assertFalse(HotReloadModule.matches(temporary.newFile()))
    }

    private fun apk(properties: String, entrypoints: String? = "fixture.Module"): File =
        temporary.newFile().also { file ->
            ZipOutputStream(file.outputStream()).use { zip ->
                fun metadata(name: String, text: String) {
                    zip.putNextEntry(ZipEntry("META-INF/xposed/$name"))
                    zip.write(text.toByteArray())
                    zip.closeEntry()
                }

                metadata("module.prop", properties)
                entrypoints?.let { metadata("java_init.list", it) }
            }
        }
}
