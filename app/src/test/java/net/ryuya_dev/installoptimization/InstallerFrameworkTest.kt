package net.ryuya_dev.installoptimization

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InstallerFrameworkTest {
    @Test
    fun enablesAllFeaturesOnAndroid17AndLaterWithoutDigestLock() {
        for (feature in InstallerFramework.Feature.entries) {
            assertTrue(InstallerFramework.supports(feature, 37, null))
            assertTrue(InstallerFramework.supports(feature, 37, "0".repeat(64)))
            assertTrue(InstallerFramework.supports(feature, 38, "future-digest"))
            assertFalse(InstallerFramework.supports(feature, 36, "any-digest"))
        }
    }
}
