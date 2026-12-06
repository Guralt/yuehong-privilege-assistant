package roro.stellar.server.userservice

import android.os.Bundle
import android.os.IBinder
import com.stellar.server.IUserServiceCallback
import rikka.hidden.compat.PackageManagerApis
import roro.stellar.server.ApkChangedObservers
import roro.stellar.server.ServerConstants
import roro.stellar.server.util.Logger
import roro.stellar.server.util.UserHandleCompat
import java.io.File
import java.util.*
import java.util.concurrent.ConcurrentHashMap

class UserServiceManager {
    companion object {
        private val LOGGER = Logger("UserServiceManager")
    }

    private val servicesByToken = ConcurrentHashMap<String, UserServiceRecord>()

    private val servicesByPackage = ConcurrentHashMap<String, MutableList<UserServiceRecord>>()

    private val apkListeners = ConcurrentHashMap<UserServiceRecord, () -> Unit>()

    fun startUserService(
        callingUid: Int,
        callingPid: Int,
        args: Bundle,
        callback: IUserServiceCallback?
    ): String? {
        val packageName = args.getString(UserServiceConstants.ARG_PACKAGE_NAME)
        val className = args.getString(UserServiceConstants.ARG_CLASS_NAME)
        val processNameSuffix = args.getString(UserServiceConstants.ARG_PROCESS_NAME_SUFFIX)
            ?: "userservice"
        val debug = args.getBoolean(UserServiceConstants.ARG_DEBUG, false)
        val use32Bit = args.getBoolean(UserServiceConstants.ARG_USE_32_BIT, false)
        val versionCode = args.getLong(UserServiceConstants.ARG_VERSION_CODE, 0)
        val serviceMode = args.getInt(UserServiceConstants.ARG_SERVICE_MODE, UserServiceConstants.MODE_ONE_TIME)
        val verificationToken = args.getString(UserServiceConstants.ARG_VERIFICATION_TOKEN) ?: ""
        val userId = UserHandleCompat.getUserId(callingUid)

        if (packageName.isNullOrEmpty() || className.isNullOrEmpty()) {
            LOGGER.w("Invalid parameters: packageName=%s, className=%s", packageName, className)
            notifyStartFailed(callback, UserServiceConstants.ERROR_INVALID_ARGS,
                "Invalid arguments: packageName or className is empty")
            return null
        }

        val packageInfo = PackageManagerApis.getPackageInfoNoThrow(packageName, 0, userId)
        if (packageInfo == null) {
            LOGGER.w("Package not found: %s", packageName)
            notifyStartFailed(callback, UserServiceConstants.ERROR_PACKAGE_NOT_FOUND,
                "Package not found: $packageName")
            return null
        }

        val applicationInfo = packageInfo.applicationInfo
        if (applicationInfo == null) {
            LOGGER.w("App info is empty: %s", packageName)
            notifyStartFailed(callback, UserServiceConstants.ERROR_PACKAGE_NOT_FOUND,
                "Application info is null: $packageName")
            return null
        }

        val apkPath = applicationInfo.sourceDir

        val token = UUID.randomUUID().toString()

        val key = "$packageName:$className:$processNameSuffix"
        val existingRecord = findRecordByKey(key, callingUid)
        if (existingRecord != null) {
            if (existingRecord.versionCode == versionCode && existingRecord.isConnected) {
                LOGGER.i("Reusing existing service: %s", key)
                try {
                    callback?.onServiceConnected(existingRecord.serviceBinder!!, existingRecord.verificationToken)
                } catch (e: Exception) {
                    LOGGER.w(e, "Failed to notify reused service")
                }
                return existingRecord.token
            } else {
                LOGGER.i("Stopping old service for upgrade: %s", key)
                existingRecord.removeSelf(silent = true)
            }
        }

        val record = UserServiceRecord(
            token = token,
            callingUid = callingUid,
            callingPid = callingPid,
            packageName = packageName,
            className = className,
            processNameSuffix = processNameSuffix,
            versionCode = versionCode,
            serviceMode = serviceMode,
            verificationToken = verificationToken,
            callback = callback,
            onRemove = { removeRecord(it) }
        )

        servicesByToken[token] = record
        servicesByPackage.getOrPut(packageName) {
            Collections.synchronizedList(mutableListOf())
        }.add(record)

        setupApkObserver(record, apkPath)

        val cmd = generateStartCommand(record, apkPath, debug, use32Bit)
        LOGGER.i("Starting UserService: %s", record.className)

        try {
            Runtime.getRuntime().exec(arrayOf("sh", "-c", cmd))
            record.started = true
        } catch (e: Exception) {
            LOGGER.e(e, "Failed to start UserService process")
            removeRecord(record)
            notifyStartFailed(callback, UserServiceConstants.ERROR_PROCESS_START_FAILED,
                "Failed to start process: ${e.message}")
            return null
        }

        return token
    }

    fun stopUserService(token: String): Boolean {
        val record = servicesByToken[token] ?: return false

        LOGGER.i("Stopping UserService: %s", record.className)
        record.removeSelf()
        return true
    }

    fun attachUserService(binder: IBinder, options: Bundle): Boolean {
        val token = options.getString(UserServiceConstants.OPT_TOKEN)
        if (token == null) {
            LOGGER.w("attachUserService: missing token")
            return false
        }

        val record = servicesByToken[token]
        if (record == null) {
            LOGGER.w("No record found for token: %s (unauthorized start)", token)
            return false
        }

        val pid = options.getInt(UserServiceConstants.OPT_PID, -1)
        LOGGER.i("UserService attached: token=%s, package=%s, pid=%d",
            token, record.packageName, pid)

        record.onServiceAttached(binder, pid)
        return true
    }

    fun getUserServiceCount(callingUid: Int): Int =
        servicesByToken.values.count { it.callingUid == callingUid }

    fun removeUserServicesForPackage(packageName: String) {
        val records = servicesByPackage[packageName]?.toList() ?: return
        for (record in records) {
            record.removeSelf()
        }
    }

    fun onClientDisconnected(callingUid: Int, callingPid: Int) {
        LOGGER.i("Client disconnected: uid=%d, pid=%d", callingUid, callingPid)

        val recordsToRemove = servicesByToken.values.filter { record ->
            record.callingUid == callingUid &&
            record.serviceMode == UserServiceConstants.MODE_ONE_TIME
        }

        for (record in recordsToRemove) {
            LOGGER.i("Stopping one-time service: package=%s, class=%s",
                record.packageName, record.className)
            record.removeSelf()
        }
    }

    fun getDaemonServices(packageName: String, callingUid: Int): List<UserServiceRecord> {
        return servicesByToken.values.filter { record ->
            record.packageName == packageName &&
            record.callingUid == callingUid &&
            record.serviceMode == UserServiceConstants.MODE_DAEMON &&
            record.isConnected
        }
    }

    private fun findRecordByKey(key: String, callingUid: Int): UserServiceRecord? =
        servicesByToken.values.find { it.getKey() == key && it.callingUid == callingUid }

    private fun removeRecord(record: UserServiceRecord) {
        servicesByToken.remove(record.token)
        servicesByPackage[record.packageName]?.remove(record)
        apkListeners.remove(record)
    }

    private fun setupApkObserver(record: UserServiceRecord, apkPath: String) {
        val listener: () -> Unit = {
            val userId = UserHandleCompat.getUserId(record.callingUid)
            val newPi = PackageManagerApis.getPackageInfoNoThrow(record.packageName, 0, userId)

            if (newPi == null) {
                LOGGER.i("Package removed, stopping service: %s", record.packageName)
                record.removeSelf()
            } else {
                LOGGER.i("Package updated, service will restart on next request")
            }
        }

        apkListeners[record] = listener
        ApkChangedObservers.start(apkPath, listener)
    }

    private fun generateStartCommand(
        record: UserServiceRecord,
        apkPath: String,
        debug: Boolean,
        use32Bit: Boolean
    ): String {
        val appProcess = if (use32Bit && File("/system/bin/app_process32").exists()) {
            "/system/bin/app_process32"
        } else {
            "/system/bin/app_process"
        }

        val managerApkPath = PackageManagerApis.getApplicationInfoNoThrow(
            ServerConstants.MANAGER_APPLICATION_ID, 0, 0
        )?.sourceDir ?: ""

        val processName = "${record.packageName}:${record.processNameSuffix}"
        val debugArgs = if (debug) getDebugArgs() else ""
        val debugName = if (debug) " --debug-name=$processName" else ""

        return String.format(
            Locale.ENGLISH,
            UserServiceConstants.USER_SERVICE_CMD_FORMAT,
            managerApkPath,
            appProcess,
            debugArgs,
            processName,
            record.token,
            record.packageName,
            record.className,
            record.callingUid,
            record.serviceMode,
            record.verificationToken,
            debugName
        )
    }

    private fun getDebugArgs(): String =
        " -Xcompiler-option --debuggable" +
        " -XjdwpProvider:adbconnection" +
        " -XjdwpOptions:suspend=n,server=y"

    private fun notifyStartFailed(callback: IUserServiceCallback?, errorCode: Int, message: String) {
        try {
            callback?.onServiceStartFailed(errorCode, message)
        } catch (e: Exception) {
            LOGGER.w(e, "Failed to notify start failure")
        }
    }
}
