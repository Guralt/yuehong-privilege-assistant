package roro.stellar.server

import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.IBinder
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import rikka.hidden.compat.ActivityManagerApis
import rikka.hidden.compat.PackageManagerApis
import rikka.hidden.compat.UserManagerApis
import roro.stellar.StellarApiConstants.PERMISSIONS
import roro.stellar.StellarApiConstants.PERMISSION_KEY
import roro.stellar.StellarApiConstants.PERMISSION_STELLAR
import roro.stellar.server.StellarConfig.PackageEntry
import roro.stellar.server.api.IContentProviderUtils
import roro.stellar.server.ktx.workerHandler
import roro.stellar.server.shizuku.ShizukuApiConstants
import roro.stellar.server.util.Logger
import roro.stellar.server.util.ProviderDiscovery
import roro.stellar.server.util.UserHandleCompat

class ConfigManager {

    private val mWriteRunner: Runnable = Runnable { saveToManager(config) }

    private val config: StellarConfig
    private val configLoadedFromManager: Boolean
    val packages: MutableMap<Int, PackageEntry>
        get() = LinkedHashMap(config.packages)

    init {
        val loadResult = loadFromManagerWithStatus()
        this.config = loadResult.first
        this.configLoadedFromManager = loadResult.second

        var changed = false

        for (entry in LinkedHashMap(config.packages)) {

            val packages = PackageManagerApis.getPackagesForUidNoThrow(entry.key)
            if (packages.isEmpty()) {
                LOGGER.i("remove config for uid %d since it has gone", entry.key)
                config.packages.remove(entry.key)
                changed = true
                continue
            }

            var needRemoving = true

            for (packageName in entry.value.packages) {
                if (packages.contains(packageName)) {
                    needRemoving = false
                    break
                }
            }

            val rawSize = entry.value.packages.size
            val s = LinkedHashSet(entry.value.packages)
            entry.value.packages.clear()
            entry.value.packages.addAll(s)
            val shrunkSize = entry.value.packages.size
            if (shrunkSize < rawSize) {
                LOGGER.w("entry.packages has duplicate! Shrunk. (%d -> %d)", rawSize, shrunkSize)
            }

            if (needRemoving) {
                LOGGER.i("remove config for uid %d since the packages for it changed", entry.key)
                config.packages.remove(entry.key)
                changed = true
            }
        }

        for (userId in UserManagerApis.getUserIdsNoThrow()) {
            for (pi in PackageManagerApis.getInstalledPackagesNoThrow(
                (PackageManager.GET_META_DATA or PackageManager.GET_PROVIDERS).toLong(),
                userId
            )) {
                if (
                    pi == null ||
                    pi.applicationInfo == null ||
                    (
                        pi.applicationInfo!!.metaData
                            ?.getString(PERMISSION_KEY, "")
                            ?.split(",")
                            ?.map { it.trim() }
                            ?.any { PERMISSIONS.contains(it) } != true &&
                            !ProviderDiscovery.hasStellarProvider(pi)
                    ) ||
                    pi.packageName == ServerConstants.MANAGER_APPLICATION_ID
                ) {
                    continue
                }

                val uid = pi.applicationInfo!!.uid

                val packages = ArrayList<String>()
                packages.add(pi.packageName)

                updateLocked(uid, packages)
                changed = true
            }
        }

        for (entry in LinkedHashMap(config.packages)) {
            val permissions = LinkedHashSet<String>()
            val packages = PackageManagerApis.getPackagesForUidNoThrow(entry.key)
            for (packageName in packages) {
                val applicationInfo = PackageManagerApis.getApplicationInfoNoThrow(
                    packageName, PackageManager.GET_META_DATA.toLong(),
                    UserHandleCompat.getUserId(entry.key)
                ) ?: continue
                for (permission in (applicationInfo.metaData?.getString(PERMISSION_KEY, "")
                    ?: "").split(",").map { it.trim() }) {
                    if (PERMISSIONS.contains(permission)) {
                        permissions.add(permission)
                    }
                }
                val packageInfo = PackageManagerApis.getPackageInfoNoThrow(
                    packageName,
                    (PackageManager.GET_META_DATA or PackageManager.GET_PROVIDERS).toLong(),
                    UserHandleCompat.getUserId(entry.key)
                )
                if (
                    applicationInfo.metaData?.getBoolean(ShizukuApiConstants.META_DATA_KEY, false) == true ||
                    packageInfo?.let { ProviderDiscovery.hasShizukuProvider(it) } == true
                ) {
                    permissions.add("shizuku")
                }
            }
            val packageEntry = findLocked(entry.key)!!
            val permissionsToRemove = mutableListOf<String>()
            for (permission in entry.value.permissions) {
                if (!permissions.contains(permission.key)) {
                    permissionsToRemove.add(permission.key)
                }
            }
            for (permissionKey in permissionsToRemove) {
                packageEntry.permissions.remove(permissionKey)
                changed = true
            }
            for (permission in permissions) {
                if (packageEntry.permissions[permission] == null) {
                    packageEntry.permissions[permission] = FLAG_DENIED
                    changed = true
                }
            }
        }

        if (changed && configLoadedFromManager) {
            scheduleWriteLocked()
        }
    }

    private fun scheduleWriteLocked() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            if (workerHandler.hasCallbacks(mWriteRunner)) {
                return
            }
        } else {
            workerHandler.removeCallbacks(mWriteRunner)
        }
        workerHandler.postDelayed(mWriteRunner, WRITE_DELAY)
    }

    private fun findLocked(uid: Int): PackageEntry? {
        return config.packages[uid]
    }

    fun find(uid: Int): PackageEntry? {
        synchronized(this) {
            return findLocked(uid)
        }
    }

    fun getPermissionFlag(uid: Int, permission: String): Int {
        synchronized(this) {
            return findLocked(uid)?.permissions?.get(permission) ?: FLAG_DENIED
        }
    }

    fun findOldConfigByPackageName(currentUid: Int, packageName: String): Pair<Int, PackageEntry>? {
        synchronized(this) {
            for ((uid, entry) in config.packages) {
                if (uid == currentUid) {
                    continue
                }
                if (entry.packages.contains(packageName)) {
                    return Pair(uid, entry)
                }
            }
            return null
        }
    }

    fun createConfigWithAllPermissions(uid: Int, packageName: String) {
        synchronized(this) {
            val userId = UserHandleCompat.getUserId(uid)
            val applicationInfo = PackageManagerApis.getApplicationInfoNoThrow(
                packageName,
                PackageManager.GET_META_DATA.toLong(),
                userId
            )

            if (applicationInfo == null) {
                LOGGER.w("Failed to get app info: %s, using default permissions", packageName)
                val packages = mutableListOf(packageName)
                updateLocked(uid, packages)
                return
            }

            val declaredPermissions = LinkedHashSet<String>()
            val metaDataPermissions = applicationInfo.metaData?.getString(PERMISSION_KEY, "") ?: ""
            for (permission in metaDataPermissions.split(",").map { it.trim() }) {
                if (PERMISSIONS.contains(permission)) {
                    declaredPermissions.add(permission)
                }
            }

            LOGGER.i("Permissions declared by app %s: %s", packageName, declaredPermissions.toString())

            val entry = PackageEntry()
            entry.packages.add(packageName)

            for (permission in declaredPermissions) {
                entry.permissions[permission] = FLAG_DENIED
            }

            if (entry.permissions.isEmpty()) {
                entry.permissions[PERMISSION_STELLAR] = FLAG_DENIED
            }

            config.packages[uid] = entry
            scheduleWriteLocked()

            LOGGER.i("Created config: uid=%d, package=%s, permissions=%s",
                uid, packageName, entry.permissions.toString())
        }
    }

    private fun updateLocked(
        uid: Int,
        packages: MutableList<String>?
    ) {
        var entry = findLocked(uid)
        if (entry == null) {
            entry = PackageEntry()
            entry.permissions[PERMISSION_STELLAR] = FLAG_DENIED
            config.packages[uid] = entry
        }
        if (packages != null) {
            for (packageName in packages) {
                if (entry.packages.contains(packageName)) {
                    continue
                }
                entry.packages.add(packageName)
            }
        }
        scheduleWriteLocked()
    }

    fun update(
        uid: Int,
        packages: MutableList<String>?
    ) {
        synchronized(this) {
            updateLocked(uid, packages)
        }
    }

    private fun updatePermissionLocked(uid: Int, permission: String, newFlag: Int) {
        var entry = findLocked(uid)
        if (entry == null) {
            entry = PackageEntry()
            val packages = PackageManagerApis.getPackagesForUidNoThrow(uid)
            entry.packages.addAll(packages)
            config.packages[uid] = entry
            LOGGER.i("Created new config for uid=%d to save permission %s", uid, permission)
        } else if (entry.packages.isEmpty()) {
            entry.packages.addAll(PackageManagerApis.getPackagesForUidNoThrow(uid))
            LOGGER.i("Filled in package name for uid=%d permission config: %s", uid, entry.packages.toString())
        }
        entry.permissions[permission] = newFlag
        scheduleWriteLocked()
    }

    fun updatePermission(uid: Int, permission: String, newFlag: Int) {
        synchronized(this) {
            updatePermissionLocked(uid, permission, newFlag)
        }
    }

    private fun removeLocked(uid: Int) {
        config.packages.remove(uid)
        scheduleWriteLocked()
    }

    fun remove(uid: Int) {
        synchronized(this) {
            removeLocked(uid)
        }
    }

    fun isShizukuCompatEnabled(): Boolean {
        synchronized(this) {
            return config.shizukuCompatEnabled
        }
    }

    fun setShizukuCompatEnabled(enabled: Boolean) {
        synchronized(this) {
            if (config.shizukuCompatEnabled != enabled) {
                config.shizukuCompatEnabled = enabled
                LOGGER.i("Shizuku compatibility layer state changed: %s", if (enabled) "enabled" else "disabled")
                scheduleWriteLocked()
            }
        }
    }

    fun isAccessibilityAutoStartEnabled(): Boolean {
        return try {
            val freshConfig = loadFromManager()
            freshConfig.accessibilityAutoStart
        } catch (_: Throwable) {
            false
        }
    }

    fun isDaemonEnabled(): Boolean {
        synchronized(this) {
            return config.daemonEnabled
        }
    }

    fun setDaemonEnabled(enabled: Boolean) {
        synchronized(this) {
            if (config.daemonEnabled != enabled) {
                config.daemonEnabled = enabled
                LOGGER.i("Process daemon state changed: %s", if (enabled) "enabled" else "disabled")
                scheduleWriteLocked()
            }
        }
    }

    companion object {
        private val LOGGER: Logger = Logger("ConfigManager")

        const val FLAG_ASK: Int = 0
        const val FLAG_GRANTED: Int = 1
        const val FLAG_DENIED: Int = 2

        private val GSON_IN: Gson = GsonBuilder().create()
        private val GSON_OUT: Gson = GsonBuilder()
            .setVersion(StellarConfig.LATEST_VERSION.toDouble())
            .create()

        private const val WRITE_DELAY = 1000L
        private const val MANAGER_PROVIDER = "${ServerConstants.MANAGER_APPLICATION_ID}.yuehong"

        private fun callProvider(method: String, extras: Bundle?): Bundle? {
            val token: IBinder? = null
            var provider: android.content.IContentProvider? = null
            return try {
                provider = ActivityManagerApis.getContentProviderExternal(MANAGER_PROVIDER, 0, token, MANAGER_PROVIDER)
                    ?: return null
                IContentProviderUtils.callCompat(provider, null, MANAGER_PROVIDER, method, null, extras ?: Bundle())
            } catch (tr: Throwable) {
                LOGGER.e(tr, "ContentProvider call failed: %s", method)
                null
            } finally {
                if (provider != null) {
                    try { ActivityManagerApis.removeContentProviderExternal(MANAGER_PROVIDER, token) } catch (_: Throwable) {}
                }
            }
        }

        fun loadFromManagerWithStatus(): Pair<StellarConfig, Boolean> {
            return try {
                val reply = callProvider("loadConfig", null)
                if (reply == null) {
                    LOGGER.w("Failed to load config from manager: returned null, using defaults and skipping initial write")
                    return Pair(StellarConfig(), false)
                }
                val json = reply.getString("configJson")
                if (json != null) {
                    val config = GSON_IN.fromJson(json, StellarConfig::class.java) ?: StellarConfig()
                    Pair(config, true)
                } else {
                    LOGGER.i("No config in manager, using defaults")
                    Pair(StellarConfig(), true)
                }
            } catch (tr: Throwable) {
                LOGGER.w(tr, "Failed to load config from manager, using defaults and skipping initial write")
                Pair(StellarConfig(), false)
            }
        }

        fun loadFromManager(): StellarConfig {
            return loadFromManagerWithStatus().first
        }

        fun saveToManager(config: StellarConfig) {
            try {
                val json = GSON_OUT.toJson(config)
                val extras = Bundle().apply { putString("configJson", json) }
                val result = callProvider("saveConfig", extras)
                if (result != null) {
                    LOGGER.v("Config saved to manager")
                } else {
                    LOGGER.w("Failed to save config to manager: returned null")
                }
            } catch (tr: Throwable) {
                LOGGER.e(tr, "Failed to save config to manager")
            }
        }
    }
}
