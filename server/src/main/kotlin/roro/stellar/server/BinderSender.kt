package roro.stellar.server

import android.app.ActivityManagerHidden
import android.app.ActivityManager
import android.content.pm.PackageManager
import android.os.Build
import android.os.RemoteException
import android.text.TextUtils
import rikka.hidden.compat.ActivityManagerApis
import rikka.hidden.compat.PackageManagerApis
import rikka.hidden.compat.adapter.ProcessObserverAdapter
import rikka.hidden.compat.adapter.UidObserverAdapter
import roro.stellar.StellarApiConstants.PERMISSION_KEY
import roro.stellar.StellarApiConstants.PERMISSION_STELLAR
import roro.stellar.server.ServerConstants.MANAGER_APPLICATION_ID
import roro.stellar.server.binder.BinderDistributor
import roro.stellar.server.ktx.mainHandler
import roro.stellar.server.shizuku.ShizukuApiConstants
import roro.stellar.server.util.Logger
import roro.stellar.server.util.ProviderDiscovery
import roro.stellar.server.util.UserHandleCompat.PER_USER_RANGE
import kotlin.system.exitProcess

object BinderSender {
    private val LOGGER = Logger("BinderSender")
    private var stellarService: StellarService? = null
    private var initialManagerUid: Int = -1

    private const val SHIZUKU_MANAGER_PERMISSION = "moe.shizuku.manager.permission.MANAGER"

    @Throws(RemoteException::class)
    private fun sendBinder(uid: Int, pid: Int) {
        val packages = PackageManagerApis.getPackagesForUidNoThrow(uid)
        if (packages.isEmpty()) {
            LOGGER.w("sendBinder: uid=%d has no associated package name", uid)
            return
        }

        LOGGER.i("sendBinder: preparing to send Binder to uid=%d, pid=%d, packages=%s", uid, pid, TextUtils.join(", ", packages))

        val userId = uid / PER_USER_RANGE
        for (packageName in packages) {
            try {
                val pi = PackageManagerApis.getPackageInfoNoThrow(
                    packageName,
                    (PackageManager.GET_META_DATA or PackageManager.GET_PROVIDERS or PackageManager.GET_PERMISSIONS).toLong(),
                    userId
                )

                if (pi == null) {
                    LOGGER.w("sendBinder: failed to get package info: %s", packageName)
                    continue
                }

                if (pi.applicationInfo == null) {
                    LOGGER.w("sendBinder: applicationInfo is null: %s", packageName)
                    continue
                }

                if (pi.packageName == MANAGER_APPLICATION_ID) {
                    LOGGER.i("sendBinder: sending Binder to manager: %s", packageName)
                    BinderDistributor.sendBinderToManager(stellarService, userId)

                    // 管理器本身内嵌 GhostKey/GhostLock 并声明了隐藏 authority 的 Shizuku
                    // Provider（.yuehong.shizuku）。不要依赖 PackageInfo.providers 做能力探测：
                    // 部分系统的隐藏 PackageManager API 会返回不完整的 providers 列表，导致
                    // Stellar Binder 已发送、Shizuku Binder 却被静默跳过，最终
                    // Shizuku.pingBinder() 仍为 false。投递必须走 sendShizukuBinderToManager
                    // （.yuehong.shizuku 后缀），普通应用的 .shizuku 后缀不适用于管理器。
                    val shizukuIntercept = stellarService?.shizukuServiceIntercept
                    if (shizukuIntercept == null) {
                        LOGGER.w("sendBinder: Stellar Shizuku-compatible Binder unavailable")
                    } else {
                        val sent = BinderDistributor.sendShizukuBinderToManager(
                            shizukuIntercept,
                            userId
                        )
                        if (sent) {
                            LOGGER.i("sendBinder: Shizuku-compatible Binder sent to manager")
                        } else {
                            LOGGER.w("sendBinder: failed to send Shizuku-compatible Binder to manager")
                        }
                    }
                    return
                }

                val hasStellarProvider = ProviderDiscovery.hasStellarProvider(pi)
                val hasShizukuProvider = ProviderDiscovery.hasShizukuProvider(pi)
                val metaData = pi.applicationInfo!!.metaData
                if (metaData != null) {
                    val permissions = metaData.getString(PERMISSION_KEY, "")
                    val declaredPermissions = permissions.split(",").map { it.trim() }
                    if (declaredPermissions.contains(PERMISSION_STELLAR) || hasStellarProvider) {
                        LOGGER.i("sendBinder: sending Stellar Binder to user app: %s", packageName)
                        val sent = BinderDistributor.sendBinderToUserApp(stellarService, packageName, userId)
                        if (sent) return
                        LOGGER.w("sendBinder: failed to send Stellar Binder to %s, trying other packages with the same UID", packageName)
                        continue
                    }

                    val shizukuSupport =
                        metaData.getBoolean(ShizukuApiConstants.META_DATA_KEY, false) ||
                            metaData.getString(ShizukuApiConstants.META_DATA_KEY)
                                ?.equals("true", ignoreCase = true) == true ||
                            hasShizukuProvider

                    if (shizukuSupport) {
                        if (pi.requestedPermissions?.contains(SHIZUKU_MANAGER_PERMISSION) == true) {
                            LOGGER.i("sendBinder: skipping Shizuku manager: %s", packageName)
                            continue
                        }

                        LOGGER.i("sendBinder: sending Shizuku Binder to app: %s", packageName)
                        val sent = BinderDistributor.sendShizukuBinderToUserApp(
                            stellarService?.shizukuServiceIntercept,
                            packageName,
                            userId
                        )
                        if (sent) return
                        LOGGER.w("sendBinder: failed to send Shizuku Binder to %s, trying other packages with the same UID", packageName)
                        continue
                    }

                    LOGGER.d("sendBinder: package %s meta-data does not declare Stellar/Shizuku support", packageName)
                } else {
                    if (hasStellarProvider) {
                        LOGGER.i("sendBinder: sending Stellar Binder to user app via Provider: %s", packageName)
                        val sent = BinderDistributor.sendBinderToUserApp(stellarService, packageName, userId)
                        if (sent) return
                        LOGGER.w("sendBinder: failed to send Stellar Binder to %s, trying other packages with the same UID", packageName)
                        continue
                    }

                    if (hasShizukuProvider) {
                        if (pi.requestedPermissions?.contains(SHIZUKU_MANAGER_PERMISSION) == true) {
                            LOGGER.i("sendBinder: skipping Shizuku manager: %s", packageName)
                            continue
                        }

                        LOGGER.i("sendBinder: sending Shizuku Binder to app via Provider: %s", packageName)
                        val sent = BinderDistributor.sendShizukuBinderToUserApp(
                            stellarService?.shizukuServiceIntercept,
                            packageName,
                            userId
                        )
                        if (sent) return
                        LOGGER.w("sendBinder: failed to send Shizuku Binder to %s, trying other packages with the same UID", packageName)
                        continue
                    }

                    LOGGER.d("sendBinder: package %s has no meta-data and no compatible Provider found, skipping", packageName)
                }
            } catch (t: Throwable) {
                LOGGER.e(t, "sendBinder: exception while processing package %s, continuing with the next package", packageName)
            }
        }

        LOGGER.w("sendBinder: uid=%d: no package meets the requirements, Binder not sent", uid)
    }

    fun register(stellarService: StellarService?) {
        BinderSender.stellarService = stellarService

        val ai = PackageManagerApis.getApplicationInfoNoThrow(MANAGER_APPLICATION_ID, 0, 0)
        if (ai != null) {
            initialManagerUid = ai.uid
            LOGGER.i("Initial manager UID: %d", initialManagerUid)
        }

        try {
            ActivityManagerApis.registerProcessObserver(ProcessObserver())
        } catch (tr: Throwable) {
            LOGGER.e(tr, "Failed to register process observer")
        }

        if (Build.VERSION.SDK_INT >= 26) {
            var flags =
                ActivityManagerHidden.UID_OBSERVER_GONE or ActivityManagerHidden.UID_OBSERVER_IDLE or ActivityManagerHidden.UID_OBSERVER_ACTIVE
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
                flags = flags or ActivityManagerHidden.UID_OBSERVER_CACHED
            }
            try {
                ActivityManagerApis.registerUidObserver(
                    UidObserver(),
                    flags,
                    ActivityManagerHidden.PROCESS_STATE_UNKNOWN,
                    null
                )
            } catch (tr: Throwable) {
                LOGGER.e(tr, "Failed to register UID observer")
            }
        }
    }

    fun sendBinderToAuthorizedRunningClients(configManager: ConfigManager) {
        val runningProcesses = getRunningAppProcesses()
        if (runningProcesses.isEmpty()) {
            LOGGER.w("Startup Binder re-send: no running processes found")
            return
        }

        val handledUids = HashSet<Int>()
        for (process in runningProcesses) {
            val uid = process.uid
            if (!handledUids.add(uid)) continue

            val entry = configManager.find(uid) ?: continue
            if (entry.permissions.none { it.value == ConfigManager.FLAG_GRANTED }) {
                LOGGER.v("Startup Binder re-send: skipping unauthorized uid=%d, process=%s", uid, process.processName)
                continue
            }

            try {
                LOGGER.i(
                    "Startup Binder re-send: sending Binder to running and authorized uid=%d, process=%s",
                    uid,
                    process.processName
                )
                sendBinder(uid, process.pid)
            } catch (tr: Throwable) {
                LOGGER.w(tr, "Startup Binder re-send: uid=%d failed to send", uid)
            }
        }
    }

    @Suppress("UNCHECKED_CAST")
    private fun getRunningAppProcesses(): List<ActivityManager.RunningAppProcessInfo> {
        return try {
            val service = ActivityManager::class.java
                .getDeclaredMethod("getService")
                .invoke(null)
            val method = service.javaClass.methods.firstOrNull {
                it.name == "getRunningAppProcesses" && it.parameterTypes.isEmpty()
            } ?: return emptyList()
            method.invoke(service) as? List<ActivityManager.RunningAppProcessInfo> ?: emptyList()
        } catch (tr: Throwable) {
            LOGGER.w(tr, "Startup Binder re-send: failed to get running processes")
            emptyList()
        }
    }

    private class ProcessObserver : ProcessObserverAdapter() {
        @Throws(RemoteException::class)
        override fun onForegroundActivitiesChanged(
            pid: Int,
            uid: Int,
            foregroundActivities: Boolean
        ) {
            LOGGER.d(
                "Foreground Activity state changed: pid=%d, uid=%d, foregroundActivities=%s",
                pid,
                uid,
                foregroundActivities.toString()
            )

            synchronized(PID_LIST) {
                if (PID_LIST.contains(pid) || !foregroundActivities) {
                    return
                }
                PID_LIST.add(pid)
            }

            sendBinder(uid, pid)
        }

        override fun onProcessDied(pid: Int, uid: Int) {
            LOGGER.d("Process died: pid=%d, uid=%d", pid, uid)

            synchronized(PID_LIST) {
                PID_LIST.remove(pid)
            }
        }

        @Throws(RemoteException::class)
        override fun onProcessStateChanged(pid: Int, uid: Int, procState: Int) {
            LOGGER.d("Process state changed: pid=%d, uid=%d, procState=%d", pid, uid, procState)

            synchronized(PID_LIST) {
                if (PID_LIST.contains(pid)) {
                    return
                }
                PID_LIST.add(pid)
            }

            sendBinder(uid, pid)
        }

        companion object {
            private val PID_LIST: MutableList<Int> = ArrayList()
        }
    }

    private class UidObserver : UidObserverAdapter() {
        @Throws(RemoteException::class)
        override fun onUidActive(uid: Int) {
            LOGGER.i("UID became active: uid=%d", uid)

            if (stellarService?.permissionEnforcer?.isManager(
                    roro.stellar.server.communication.CallerContext(uid, 0)
                ) == true
            ) {
                LOGGER.i("Manager UID detected active, sending Binder after a 500ms delay")
                mainHandler.postDelayed({
                    uidStarts(uid)
                }, 500)
            } else {
                uidStarts(uid)
            }
        }

        @Throws(RemoteException::class)
        override fun onUidCachedChanged(uid: Int, cached: Boolean) {
            LOGGER.i("UID cached state changed: uid=%d, cached=%s", uid, cached.toString())

            if (!cached) {
                uidStarts(uid)
            }
        }

        @Throws(RemoteException::class)
        override fun onUidIdle(uid: Int, disabled: Boolean) {
            LOGGER.i("UID idle: uid=%d, disabled=%s", uid, disabled.toString())

            uidStarts(uid)
        }

        @Throws(RemoteException::class)
        override fun onUidGone(uid: Int, disabled: Boolean) {
            LOGGER.i("UID gone: uid=%d, disabled=%s, app may have stopped or been uninstalled", uid, disabled.toString())

            uidGone(uid)

            if (stellarService?.permissionEnforcer?.isManager(
                    roro.stellar.server.communication.CallerContext(uid, 0)
                ) == true
            ) {
                LOGGER.w("Manager UID gone detected, checking whether the manager is still installed")
                mainHandler.postDelayed({
                    val ai = PackageManagerApis.getApplicationInfoNoThrow(MANAGER_APPLICATION_ID, 0, 0)
                    if (ai == null) {
                        LOGGER.w("Manager app uninstalled, exiting service")
                        exitProcess(ServerConstants.MANAGER_APP_NOT_FOUND)
                    } else {
                        LOGGER.i("Manager app still present, probably just a process termination")
                    }
                }, 2000)
            }
        }

        @Throws(RemoteException::class)
        fun uidStarts(uid: Int) {
            synchronized(UID_LIST) {
                if (UID_LIST.contains(uid)) {
                    LOGGER.v("UID %d already started", uid)
                    return
                }
                UID_LIST.add(uid)
                LOGGER.v("UID %d started", uid)
            }

            if (initialManagerUid != -1) {
                val ai = PackageManagerApis.getApplicationInfoNoThrow(MANAGER_APPLICATION_ID, 0, 0)
                if (ai != null && ai.uid != initialManagerUid) {
                    LOGGER.w("Manager UID changed: %d -> %d, exiting service", initialManagerUid, ai.uid)
                    exitProcess(ServerConstants.MANAGER_APP_NOT_FOUND)
                }
            }

            sendBinder(uid, -1)
        }

        fun uidGone(uid: Int) {
            synchronized(UID_LIST) {
                if (UID_LIST.remove(uid)) {
                    LOGGER.v("UID startup record removed: uid=%d", uid)
                }
            }
        }

        companion object {
            private val UID_LIST: MutableList<Int> = ArrayList()
        }
    }
}
