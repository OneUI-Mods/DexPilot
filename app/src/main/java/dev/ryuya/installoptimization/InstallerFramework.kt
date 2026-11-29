package dev.ryuya.installoptimization

import android.os.Build
import java.io.File
import java.security.MessageDigest

/** The optimizations replace behavior, so a matching declaration alone is insufficient. */
internal object InstallerFramework {
    fun isReviewed(): Boolean {
        if (Build.VERSION.SDK_INT != 37 || Build.MODEL != "SM-S948Q") return false
        return Build.VERSION.INCREMENTAL in reviewedUpdates || reviewedBinary
    }

    private val reviewedUpdates = setOf("S948QOPU1BZI9", "S948QOPU1BZJC")
    private val reviewedDigests = setOf(
        "f91580934cb971715a117ac640be05c62668c8a30a7d9c1d25f17243a924bce7",
        "645e6fd5b434bae5303f0dec30cad217f598eaf4a13c141b4d8f6b83f00bc6e6",
    )
    private val reviewedBinary by lazy {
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
            digest.digest().joinToString("") { "%02x".format(it) } in reviewedDigests
        }.getOrDefault(false)
    }
}
