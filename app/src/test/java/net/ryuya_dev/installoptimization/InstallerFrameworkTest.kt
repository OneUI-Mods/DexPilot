package net.ryuya_dev.installoptimization

import net.ryuya_dev.installoptimization.InstallerFramework.Feature.GID_HISTORY
import net.ryuya_dev.installoptimization.InstallerFramework.Feature.SETTINGS_WRITE
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class InstallerFrameworkTest {
    @Test
    fun distinguishesTheReviewedSettingsAndPermissionImplementations() {
        val bzjc = "645e6fd5b434bae5303f0dec30cad217f598eaf4a13c141b4d8f6b83f00bc6e6"
        val bzk6 = "4b269398e98e0fa037b45a22cdd72f2c51fd3c7db3b4c594f6fae1d7e2602765"
        assertTrue(InstallerFramework.supports(SETTINGS_WRITE, 37, bzjc))
        assertTrue(InstallerFramework.supports(GID_HISTORY, 37, bzjc))
        assertTrue(InstallerFramework.supports(SETTINGS_WRITE, 37, bzk6))
        assertFalse(InstallerFramework.supports(GID_HISTORY, 37, bzk6))
    }

    @Test
    fun rejectsOtherOsVersionsAndUnreviewedServices() {
        val known = "f91580934cb971715a117ac640be05c62668c8a30a7d9c1d25f17243a924bce7"
        for (feature in InstallerFramework.Feature.entries) {
            assertTrue(InstallerFramework.supports(feature, 37, known))
            assertFalse(InstallerFramework.supports(feature, 36, known))
            assertFalse(InstallerFramework.supports(feature, 38, known))
            assertFalse(InstallerFramework.supports(feature, 37, null))
            assertFalse(InstallerFramework.supports(feature, 37, "0".repeat(64)))
        }
    }
}
