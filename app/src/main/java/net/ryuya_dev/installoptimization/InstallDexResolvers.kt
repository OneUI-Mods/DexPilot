package net.ryuya_dev.installoptimization

import org.luckypray.dexkit.DexKitBridge

/**
 * install-optimization (DexPilot) の全 7 機能向け DexKit リゾルバー群。
 * services.jar および service-art.jar 内の対象クラスを機能単位で解決する。
 */
internal object InstallDexResolvers {
    const val FEATURE_INSTALL_DEXOPT = "install_dexopt"
    const val FEATURE_THERMAL_STANDBY = "thermal_standby"
    const val FEATURE_PACKAGE_LIST_GIDS = "package_list_gids"
    const val FEATURE_INTENT_RESOLVER_COPY = "intent_resolver_copy"
    const val FEATURE_INSTALL_SETTINGS_WRITE = "install_settings_write"
    const val FEATURE_REGISTRATION_BOOST = "registration_boost"
    const val FEATURE_ART_MANAGER = "art_manager"

    val SERVICES_FEATURES = setOf(
        FEATURE_INSTALL_DEXOPT,
        FEATURE_THERMAL_STANDBY,
        FEATURE_PACKAGE_LIST_GIDS,
        FEATURE_INTENT_RESOLVER_COPY,
        FEATURE_INSTALL_SETTINGS_WRITE,
        FEATURE_REGISTRATION_BOOST,
    )

    val ALL_FEATURES = SERVICES_FEATURES + FEATURE_ART_MANAGER

    fun jarPathFor(feature: String): String =
        if (feature == FEATURE_ART_MANAGER) DexFeatureCache.SERVICE_ART_JAR
        else DexFeatureCache.SERVICES_JAR

    data class InstallDexoptBindings(val requestClass: String, val helperClass: String)
    data class ThermalStandbyBindings(val utilityClass: String)
    data class PackageListGidsBindings(
        val settingsClass: String,
        val permissionManagerClass: String,
        val permissionInternalClass: String,
        val permissionServiceClass: String,
        val accessCheckingClass: String,
    )
    data class IntentResolverBindings(val baseClass: String)
    data class SettingsWriteBindings(val helperClass: String, val managerClass: String)
    data class RegistrationBindings(val sessionClass: String, val helperClass: String)
    data class ArtManagerBindings(val artClass: String, val dexoptParamsClass: String, val batchParamsClass: String, val artFlagsClass: String)

    fun resolveInstallDexopt(): InstallDexoptBindings? {
        val raw = DexFeatureCache.resolve(FEATURE_INSTALL_DEXOPT) ?: return null
        return InstallDexoptBindings(raw["request"] ?: return null, raw["helper"] ?: return null)
    }

    fun resolveThermalStandby(): ThermalStandbyBindings? {
        val raw = DexFeatureCache.resolve(FEATURE_THERMAL_STANDBY) ?: return null
        return ThermalStandbyBindings(raw["utility"] ?: return null)
    }

    fun resolvePackageListGids(): PackageListGidsBindings? {
        val raw = DexFeatureCache.resolve(FEATURE_PACKAGE_LIST_GIDS) ?: return null
        return PackageListGidsBindings(
            settingsClass = raw["settings"] ?: return null,
            permissionManagerClass = raw["permissionManager"] ?: return null,
            permissionInternalClass = raw["permissionInternal"] ?: return null,
            permissionServiceClass = raw["permissionService"] ?: return null,
            accessCheckingClass = raw["accessChecking"] ?: return null,
        )
    }

    fun resolveIntentResolverCopy(): IntentResolverBindings? {
        val raw = DexFeatureCache.resolve(FEATURE_INTENT_RESOLVER_COPY) ?: return null
        return IntentResolverBindings(raw["base"] ?: return null)
    }

    fun resolveSettingsWrite(): SettingsWriteBindings? {
        val raw = DexFeatureCache.resolve(FEATURE_INSTALL_SETTINGS_WRITE) ?: return null
        return SettingsWriteBindings(raw["helper"] ?: return null, raw["manager"] ?: return null)
    }

    fun resolveRegistration(): RegistrationBindings? {
        val raw = DexFeatureCache.resolve(FEATURE_REGISTRATION_BOOST) ?: return null
        return RegistrationBindings(raw["session"] ?: return null, raw["helper"] ?: return null)
    }

    fun resolveArtManager(): ArtManagerBindings? {
        val raw = DexFeatureCache.resolve(FEATURE_ART_MANAGER, DexFeatureCache.SERVICE_ART_JAR) ?: return null
        return ArtManagerBindings(
            artClass = raw["art"] ?: return null,
            dexoptParamsClass = raw["dexoptParams"] ?: return null,
            batchParamsClass = raw["batchParams"] ?: return null,
            artFlagsClass = raw["artFlags"] ?: return null,
        )
    }

    /** アプリプロセス側の DexKitProvider から呼び出される機能別スキャン実装。 */
    internal fun scanFeature(feature: String, bridge: DexKitBridge): Map<String, String>? =
        when (feature) {
            FEATURE_INSTALL_DEXOPT -> scanInstallDexopt(bridge)
            FEATURE_THERMAL_STANDBY -> scanThermalStandby(bridge)
            FEATURE_PACKAGE_LIST_GIDS -> scanPackageListGids(bridge)
            FEATURE_INTENT_RESOLVER_COPY -> scanIntentResolverCopy(bridge)
            FEATURE_INSTALL_SETTINGS_WRITE -> scanSettingsWrite(bridge)
            FEATURE_REGISTRATION_BOOST -> scanRegistration(bridge)
            FEATURE_ART_MANAGER -> scanArtManager(bridge)
            else -> null
        }

    private fun scanInstallDexopt(bridge: DexKitBridge): Map<String, String>? {
        val method = bridge.findMethod {
            searchPackages("com.android.server.pm")
            matcher {
                name = "getDexoptParamsByInstallRequest"
                paramCount = 1
            }
        }.singleOrNull() ?: return null
        val request = method.paramTypeNames.firstOrNull() ?: return null
        return mapOf("helper" to method.declaredClassName, "request" to request)
    }

    private fun scanThermalStandby(bridge: DexKitBridge): Map<String, String>? {
        val method = bridge.findMethod {
            searchPackages("com.samsung.android.server.pm")
            matcher {
                name = "getInstallDelayByThermal"
                paramTypes("int")
                returnType = "long"
            }
        }.singleOrNull() ?: return null
        return mapOf("utility" to method.declaredClassName)
    }

    private fun scanPackageListGids(bridge: DexKitBridge): Map<String, String>? {
        val settings = bridge.findMethod {
            searchPackages("com.android.server.pm")
            matcher {
                name = "writePackageListLPrInternal"
                paramTypes("int")
                returnType = "void"
            }
        }.singleOrNull()?.declaredClassName ?: return null

        val permManager = bridge.findClass {
            searchPackages("com.android.server.pm.permission")
            matcher {
                fields { add { name = "mPermissionManagerServiceImpl" } }
            }
        }.singleOrNull()?.name ?: return null

        val permInternal = bridge.findClass {
            searchPackages("com.android.server.pm.permission")
            matcher {
                fields { add { name = "this\$0"; type = permManager } }
                methods { add { name = "getGidsForUid"; paramTypes("int"); returnType = "int[]" } }
            }
        }.singleOrNull()?.name ?: return null

        val accessChecking = bridge.findClass {
            searchPackages("com.android.server.permission.access")
            matcher {
                fields {
                    add { name = "state"; type = "com.android.server.permission.access.AccessState" }
                    add { name = "systemConfig"; type = "com.android.server.SystemConfig" }
                }
            }
        }.singleOrNull()?.name ?: return null

        val permService = bridge.findClass {
            searchPackages("com.android.server.permission.access.permission")
            matcher {
                fields {
                    add { name = "service"; type = accessChecking }
                    add { name = "systemConfig" }
                }
            }
        }.singleOrNull()?.name ?: return null

        return mapOf(
            "settings" to settings,
            "permissionManager" to permManager,
            "permissionInternal" to permInternal,
            "permissionService" to permService,
            "accessChecking" to accessChecking,
        )
    }

    private fun scanIntentResolverCopy(bridge: DexKitBridge): Map<String, String>? {
        val base = bridge.findClass {
            searchPackages("com.android.server")
            matcher {
                fields {
                    add { name = "mFilters"; type = "android.util.ArraySet" }
                    add { name = "mTypeToFilter"; type = "android.util.ArrayMap" }
                    add { name = "mActionToFilter"; type = "android.util.ArrayMap" }
                }
                methods {
                    add {
                        name = "copyInto"
                        paramTypes("android.util.ArrayMap", "android.util.ArrayMap")
                        returnType = "void"
                    }
                    add { name = "copyFrom"; paramCount = 1; returnType = "void" }
                }
            }
        }.singleOrNull()?.name ?: return null
        return mapOf("base" to base)
    }

    private fun scanSettingsWrite(bridge: DexKitBridge): Map<String, String>? {
        val helper = bridge.findMethod {
            searchPackages("com.android.server.pm")
            matcher {
                name = "commitPackagesLocked"
                paramTypes("java.util.List", "int[]")
                returnType = "void"
            }
        }.singleOrNull()?.declaredClassName ?: return null

        val manager = bridge.findClass {
            searchPackages("com.android.server.pm")
            matcher {
                fields {
                    add { name = "mLock" }
                    add { name = "mHandler" }
                }
                methods {
                    add { name = "writeSettingsLPrTEMP"; paramTypes("boolean"); returnType = "void" }
                    add { name = "writeSettings"; paramTypes("boolean"); returnType = "void" }
                }
            }
        }.singleOrNull()?.name ?: return null

        return mapOf("helper" to helper, "manager" to manager)
    }

    private fun scanRegistration(bridge: DexKitBridge): Map<String, String>? {
        val session = bridge.findClass {
            searchPackages("com.android.server.pm")
            matcher {
                fields {
                    add { name = "sessionId"; type = "int" }
                    add { name = "mCommitted"; type = "java.util.concurrent.atomic.AtomicBoolean" }
                }
                methods {
                    add {
                        name = "commit"
                        paramTypes("android.content.IntentSender", "boolean")
                        returnType = "void"
                    }
                    add { name = "streamValidateAndCommit"; returnType = "boolean"; paramCount = 0 }
                }
            }
        }.singleOrNull()?.name ?: return null

        val helper = bridge.findMethod {
            searchPackages("com.android.server.pm")
            matcher {
                name = "commitPackagesLocked"
                paramTypes("java.util.List", "int[]")
                returnType = "void"
            }
        }.singleOrNull()?.declaredClassName ?: return null

        return mapOf("session" to session, "helper" to helper)
    }

    private fun scanArtManager(bridge: DexKitBridge): Map<String, String>? {
        val batchMethod = bridge.findMethod {
            searchPackages("com.android.server.art")
            matcher {
                name = "getBatchDexoptParams"
                paramCount = 3
            }
        }.singleOrNull() ?: return null

        val art = batchMethod.declaredClassName
        val batchParams = batchMethod.returnTypeName
        val dexoptMethod = bridge.findMethod {
            searchPackages("com.android.server.art")
            matcher {
                declaredClass = art
                name = "dexoptPackage"
                paramCount = 3
            }
        }.singleOrNull() ?: return null
        val dexoptParams = dexoptMethod.paramTypeNames.getOrNull(2) ?: return null

        val artFlags = bridge.findClass {
            searchPackages("com.android.server.art.model")
            matcher {
                fields {
                    add { name = "FLAG_FOR_PRIMARY_DEX"; type = "int" }
                    add { name = "PRIORITY_BACKGROUND"; type = "int" }
                }
            }
        }.singleOrNull()?.name ?: return null

        return mapOf(
            "art" to art,
            "dexoptParams" to dexoptParams,
            "batchParams" to batchParams,
            "artFlags" to artFlags,
        )
    }
}
