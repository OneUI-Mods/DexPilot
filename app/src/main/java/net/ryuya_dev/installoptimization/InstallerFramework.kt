package net.ryuya_dev.installoptimization

import android.os.Build

/**
 * インストール最適化フックのプラットフォーム対応判定。
 * ビルド番号や services.jar の SHA-256 ハッシュ縛りは廃止し、Android 17+ と各機能の DexKit／契約検証で判定する。
 */
internal object InstallerFramework {
    enum class Feature { SETTINGS_WRITE, GID_HISTORY }

    fun supports(feature: Feature): Boolean = supports(feature, Build.VERSION.SDK_INT, null)

    internal fun supports(feature: Feature, sdk: Int, servicesDigest: String?): Boolean {
        return sdk >= 37
    }
}
