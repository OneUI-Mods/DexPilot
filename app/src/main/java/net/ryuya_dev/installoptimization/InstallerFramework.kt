package net.ryuya_dev.installoptimization

import android.os.Build
import java.io.File
import java.security.MessageDigest

/** The optimizations replace behavior, so matching declarations alone are insufficient. */
internal object InstallerFramework {
    enum class Feature { SETTINGS_WRITE, GID_HISTORY }

    fun supports(feature: Feature): Boolean {
        val sdk = Build.VERSION.SDK_INT
        return sdk == 37 && supports(feature, sdk, servicesDigest)
    }

    internal fun supports(feature: Feature, sdk: Int, servicesDigest: String?): Boolean {
        if (sdk != 37) return false
        return when (feature) {
            Feature.SETTINGS_WRITE -> servicesDigest in reviewedSettings
            Feature.GID_HISTORY -> servicesDigest in reviewedGidHistory
        }
    }

    // Cross-save GID reuse depends on the reviewed permission snapshot semantics.
    private val reviewedGidHistory = setOf(
        "f91580934cb971715a117ac640be05c62668c8a30a7d9c1d25f17243a924bce7", // S26 Ultra BZI9
        "645e6fd5b434bae5303f0dec30cad217f598eaf4a13c141b4d8f6b83f00bc6e6", // S26 Ultra BZJC
    )

    // The stock settings queue, write wrapper and intent-index copy match the reviewed behavior.
    private val reviewedSettings = reviewedGidHistory + setOf(
        "6815d428c848860b601c372c22e522319998c067077d6bc6f5fb98bf7b91126b", // a25
        "6587d209eb723abcd5c6a4f10e9fe24488c28edbd2d21011b300761204d2daa6", // a36
        "3fb08242819dfb81a56b3c8bfc13a53830bf731698b92366db450ee0b38c6b4d", // a57
        "551c5fe6d643c5102bc6137a938395ed23e6cea795686f72364b2b401a5f9c6e", // flip5
        "756541c91133c7431098a4865ff853e26b015c37fb8aa3b1ce1dcffdf57160f0", // flip6
        "f1817c302b89a3517932a6ed89eaf0eea39d1d277f51740c0828d699aadbc323", // flip7
        "9dd3ec37a71582178529d2039858bbfff227a3123ca9495546bb4a2eea1fba5d", // flip8
        "030775d4548774b2d97d88aa38d38b5192b69bd6dda20f9f79386b491090f682", // fold5
        "559eda28909ab4559e40ba96c014e60beebaed71cda372cb91370165fc7ba167", // fold6
        "9372b3bfbf91c15f3b356ab4d8714d8dd5d93e0985d5e18a88491a4329da0a9c", // fold7
        "00361ffd6408929b0d0c54d5762c315789c2879c318eb4546189efb1883e93dd", // fold8
        "445c1af2173c7630da8090c1ef49ba003b77da047fe9c359e7d77051921f0254", // fold8u
        "9e3414a5da6246703753c22530898b9b2d2ed9dce46a957e89f318c8dc1eaeea", // s23u
        "3be18c8236c6bf70eaa4617777abf376a83c359a38bc4da7ee9dc4cf67af2ab5", // s24
        "35a7c158feb9a6a16d49ea745a0420e563859a8a5e5b965474783956ad240b6e", // s24-base
        "d145f322032253c9dbb60948696d09eb27f0ef420d73910f5c24d89fbbb7314e", // s24fe
        "dbd24294382cca776fd78c7c487a3be953529bc31f8617d758c30516499022bf", // s25
        "d60fa621a3df00d9792143b4c98a64382ab3fe3a90c34b1f5272207023376af5", // s25-base
        "fef42876daab0e19a1294cb317db07cad93fc66a4694dfd52e6c449e2cb4ecd2", // s26-base
        "daf994ae83922817104d5dcec5df41e9f9295e9d5940f1e151910568c2bb771a", // s26-plus
        "4b269398e98e0fa037b45a22cdd72f2c51fd3c7db3b4c594f6fae1d7e2602765", // s26-ultra-bzk6
    )

    private val servicesDigest by lazy {
        runCatching {
            val digest = MessageDigest.getInstance("SHA-256")
            File("/system/framework/services.jar").inputStream().use { stream ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val count = stream.read(buffer)
                    if (count < 0) break
                    digest.update(buffer, 0, count)
                }
            }
            digest.digest().joinToString("") { "%02x".format(it) }
        }.getOrNull()
    }
}
