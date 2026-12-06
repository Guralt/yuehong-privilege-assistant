package roro.stellar.server

import android.content.Context
import android.os.Bundle
import android.os.IBinder
import android.os.Parcel
import android.os.Parcelable
import com.stellar.server.IRemoteProcess
import com.stellar.server.IStellarApplication
import com.stellar.server.IStellarService
import com.stellar.server.IUserServiceCallback
import rikka.hidden.compat.PackageManagerApis
import roro.stellar.StellarApiConstants
import roro.stellar.server.BinderSender.register
import roro.stellar.server.ServerConstants.MANAGER_APPLICATION_ID
import roro.stellar.server.binder.BinderDistributor
import roro.stellar.server.communication.CallerContext
import roro.stellar.server.communication.PermissionEnforcer
import roro.stellar.server.communication.StellarCommunicationBridge
import roro.stellar.server.bootstrap.ServerBootstrap
import roro.stellar.server.ext.FollowStellarStartupExt
import roro.stellar.server.grant.ManagerGrantHelper
import roro.stellar.server.ktx.mainHandler
import roro.stellar.server.monitor.PackageMonitor
import roro.stellar.server.query.ApplicationQueryHelper
import roro.stellar.server.service.StellarServiceCore
import roro.stellar.server.shizuku.ShizukuApiConstants
import roro.stellar.server.shizuku.ShizukuCallbackFactory
import roro.stellar.server.shizuku.ShizukuServiceIntercept
import roro.stellar.server.userservice.UserServiceManager
import roro.stellar.server.util.Logger
import roro.stellar.server.daemon.DaemonManager
import kotlin.system.exitProcess

class StellarService : IStellarService.Stub() {

    private val clientManager: ClientManager
    private val configManager: ConfigManager
    private val userServiceManager: UserServiceManager
    private val managerAppId: Int

    private val serviceCore: StellarServiceCore
    internal val permissionEnforcer: PermissionEnforcer
    private val bridge: StellarCommunicationBridge

    internal val shizukuServiceIntercept: ShizukuServiceIntercept

    @Volatile
    private var daemonPid: Int = -1

    init {
        try {
            LOGGER.i("Starting Stellar service...")

            LOGGER.i("Waiting for system services...")
            ServerBootstrap.waitSystemService("package")
            ServerBootstrap.waitSystemService(Context.ACTIVITY_SERVICE)
            ServerBootstrap.waitSystemService(Context.USER_SERVICE)
            ServerBootstrap.waitSystemService(Context.APP_OPS_SERVICE)

            LOGGER.i("Getting manager app info...")
            val ai = ServerBootstrap.managerApplicationInfo
            if (ai == null) {
                LOGGER.e("Failed to get manager app info")
                exitProcess(ServerConstants.MANAGER_APP_NOT_FOUND)
            }

            managerAppId = ai.uid
            LOGGER.i("Manager app UID: $managerAppId")

            Logger.initProvider()

            LOGGER.i("Initializing config manager...")
            configManager = ConfigManager()
            clientManager = ClientManager(configManager)
            userServiceManager = UserServiceManager()

            LOGGER.i("Initializing service core...")
            serviceCore = StellarServiceCore(clientManager, configManager, userServiceManager)
            permissionEnforcer = PermissionEnforcer(clientManager, configManager, managerAppId)
            bridge = StellarCommunicationBridge(serviceCore, permissionEnforcer)

            LOGGER.i("Initializing Shizuku compatibility layer...")
            shizukuServiceIntercept = ShizukuServiceIntercept(
                ShizukuCallbackFactory.create(
                    clientManager, configManager, userServiceManager,
                    managerAppId, serviceCore,
                    shizukuNotifier = { uid, pid, requestCode, allowed ->
                        shizukuServiceIntercept.notifyPermissionResult(uid, pid, requestCode, allowed)
                    }
                )
            )

            LOGGER.i("Starting file watcher...")
            ApkChangedObservers.start(ai.sourceDir) {
                LOGGER.w("Manager app files changed, checking app state...")
                if (ServerBootstrap.managerApplicationInfo == null) {
                    LOGGER.w("Manager app uninstalled for user 0, exiting...")
                    exitProcess(ServerConstants.MANAGER_APP_NOT_FOUND)
                } else {
                    LOGGER.i("Manager app still present, continuing")
                }
            }

            LOGGER.i("Registering package removal listener...")
            PackageMonitor.registerPackageRemovedReceiver(ai)

            LOGGER.i("Registering Binder...")
            register(this)

            LOGGER.i("Sending Binder to clients...")
            mainHandler.post {
                try {
                    BinderDistributor.sendBinderToManager(this)
                    val shizukuBinderSent = BinderDistributor.sendShizukuBinderToManager(shizukuServiceIntercept)
                    if (shizukuBinderSent) {
                        LOGGER.i("Shizuku-compatible Binder sent to manager")
                    } else {
                        LOGGER.w("Failed to send Shizuku-compatible Binder to manager")
                    }
                    BinderSender.sendBinderToAuthorizedRunningClients(configManager)
                    ManagerGrantHelper.grantWriteSecureSettings(managerAppId)
                    if (configManager.isAccessibilityAutoStartEnabled()) {
                        ManagerGrantHelper.grantAccessibilityService()
                    }
                    FollowStellarStartupExt.schedule(this, configManager)
                    if (configManager.isDaemonEnabled()) {
                        startDaemon()
                        LOGGER.i("Process daemon started")
                    }
                    notifyClientsServiceStarted()
                    LOGGER.i("Stellar service started")
                } catch (e: Throwable) {
                    LOGGER.e(e, "Failed to send Binder")
                }
            }
        } catch (e: Throwable) {
            LOGGER.e(e, "Stellar service initialization failed")
            exitProcess(1)
        }
    }

    override fun getVersion(): Int {
        val caller = CallerContext.fromBinder()
        return bridge.handleGetVersion(caller)
    }

    override fun getUid(): Int {
        val caller = CallerContext.fromBinder()
        return bridge.handleGetUid(caller)
    }

    override fun getSELinuxContext(): String? {
        val caller = CallerContext.fromBinder()
        return bridge.handleGetSELinuxContext(caller)
    }

    override fun getVersionName(): String? {
        val caller = CallerContext.fromBinder()
        return bridge.handleGetVersionName(caller)
    }

    override fun getVersionCode(): Int {
        val caller = CallerContext.fromBinder()
        return bridge.handleGetVersionCode(caller)
    }

    override fun checkSelfPermission(permission: String?): Boolean {
        if (permission == null) return false
        val caller = CallerContext.fromBinder()
        return bridge.handleCheckSelfPermission(caller, permission)
    }

    override fun requestPermission(permission: String, requestCode: Int) {
        val caller = CallerContext.fromBinder()
        bridge.handleRequestPermission(caller, permission, requestCode)
    }

    override fun shouldShowRequestPermissionRationale(): Boolean {
        val caller = CallerContext.fromBinder()
        return bridge.handleShouldShowRequestPermissionRationale(caller)
    }

    override fun getSupportedPermissions(): Array<String> {
        return bridge.handleGetSupportedPermissions()
    }

    override fun dispatchPermissionConfirmationResult(
        requestUid: Int,
        requestPid: Int,
        requestCode: Int,
        data: Bundle?
    ) {
        if (data == null) return

        val permission = data.getString(
            StellarApiConstants.REQUEST_PERMISSION_REPLY_PERMISSION,
            StellarApiConstants.PERMISSION_STELLAR
        )
        if (permission == ShizukuApiConstants.PERMISSION_NAME) {
            val allowed = data.getBoolean(StellarApiConstants.REQUEST_PERMISSION_REPLY_ALLOWED, false)
            val onetime = data.getBoolean(StellarApiConstants.REQUEST_PERMISSION_REPLY_IS_ONETIME, false)

            LOGGER.i("Shizuku permission result: uid=$requestUid, pid=$requestPid, code=$requestCode, allowed=$allowed, onetime=$onetime")

            val record = clientManager.findClient(requestUid, requestPid)
            if (onetime) {
                if (record != null) {
                    record.onetimeMap[ShizukuApiConstants.PERMISSION_NAME] = allowed
                } else {
                    clientManager.findClients(requestUid).forEach {
                        it.onetimeMap[ShizukuApiConstants.PERMISSION_NAME] = allowed
                    }
                }
            } else {
                val newFlag = if (allowed) ConfigManager.FLAG_GRANTED else ConfigManager.FLAG_DENIED
                configManager.updatePermission(requestUid, ShizukuApiConstants.PERMISSION_NAME, newFlag)
                clientManager.findClients(requestUid).forEach { it.onetimeMap.remove(ShizukuApiConstants.PERMISSION_NAME) }
            }

            if (!allowed) {
                val now = System.currentTimeMillis()
                if (record != null) {
                    record.lastDenyTimeMap[ShizukuApiConstants.PERMISSION_NAME] = now
                } else {
                    clientManager.findClients(requestUid).forEach {
                        it.lastDenyTimeMap[ShizukuApiConstants.PERMISSION_NAME] = now
                    }
                }
            }

            shizukuServiceIntercept.notifyPermissionResult(requestUid, requestPid, requestCode, allowed)
            return
        }

        val caller = CallerContext.fromBinder()
        bridge.handleDispatchPermissionConfirmationResult(caller, requestUid, requestPid, requestCode, data)
    }

    override fun getFlagForUid(uid: Int, permission: String): Int {
        if (permission == ShizukuApiConstants.PERMISSION_NAME) {
            val stellarFlag = configManager.getPermissionFlag(uid, ShizukuApiConstants.PERMISSION_NAME)
            return ShizukuApiConstants.stellarToShizukuFlag(stellarFlag)
        }

        val caller = CallerContext.fromBinder()
        return bridge.handleGetFlagForUid(caller, uid, permission)
    }

    override fun updateFlagForUid(uid: Int, permission: String, flag: Int) {
        if (permission == ShizukuApiConstants.PERMISSION_NAME) {
            val stellarFlag = ShizukuApiConstants.shizukuToStellarFlag(flag)
            configManager.updatePermission(uid, ShizukuApiConstants.PERMISSION_NAME, stellarFlag)
            clientManager.findClients(uid).forEach { it.onetimeMap.remove(ShizukuApiConstants.PERMISSION_NAME) }
            return
        }

        val caller = CallerContext.fromBinder()
        bridge.handleUpdateFlagForUid(caller, uid, permission, flag)
    }

    override fun grantRuntimePermission(packageName: String, permissionName: String, userId: Int) {
        val caller = CallerContext.fromBinder()
        bridge.handleGrantRuntimePermission(caller, packageName, permissionName, userId)
    }

    override fun revokeRuntimePermission(packageName: String, permissionName: String, userId: Int) {
        val caller = CallerContext.fromBinder()
        bridge.handleRevokeRuntimePermission(caller, packageName, permissionName, userId)
    }

    override fun newProcess(cmd: Array<String?>?, env: Array<String?>?, dir: String?): IRemoteProcess {
        val caller = CallerContext.fromBinder()
        return bridge.handleNewProcess(caller, cmd ?: emptyArray(), env, dir)
    }

    override fun newPtyProcess(cmd: Array<String?>?, env: Array<String?>?, dir: String?): com.stellar.server.IRemotePtyProcess {
        val caller = CallerContext.fromBinder()
        return bridge.handleNewPtyProcess(caller, cmd ?: emptyArray(), env, dir)
    }

    override fun getSystemProperty(name: String?, defaultValue: String?): String {
        val caller = CallerContext.fromBinder()
        return bridge.handleGetSystemProperty(caller, name ?: "", defaultValue ?: "")
    }

    override fun setSystemProperty(name: String?, value: String?) {
        val caller = CallerContext.fromBinder()
        bridge.handleSetSystemProperty(caller, name ?: "", value ?: "")
    }

    override fun startUserService(args: Bundle?, callback: IUserServiceCallback?): String? {
        val caller = CallerContext.fromBinder()
        return bridge.handleStartUserService(caller, args, callback)
    }

    override fun stopUserService(token: String?) {
        val caller = CallerContext.fromBinder()
        bridge.handleStopUserService(caller, token)
    }

    override fun attachUserService(binder: IBinder?, options: Bundle?) {
        bridge.handleAttachUserService(binder, options)
    }

    override fun getUserServiceCount(): Int {
        val caller = CallerContext.fromBinder()
        return bridge.handleGetUserServiceCount(caller)
    }

    override fun getLogs(): List<String> {
        val caller = CallerContext.fromBinder()
        return bridge.handleGetLogs(caller)
    }

    override fun getLogsForUid(uid: Int): List<String>? {
        val caller = CallerContext.fromBinder()
        return bridge.handleGetLogsForUid(caller, uid)
    }

    override fun clearLogs() {
        val caller = CallerContext.fromBinder()
        bridge.handleClearLogs(caller)
    }

    override fun isShizukuCompatEnabled(): Boolean {
        val caller = CallerContext.fromBinder()
        permissionEnforcer.enforceManager(caller, "isShizukuCompatEnabled")
        return configManager.isShizukuCompatEnabled()
    }

    override fun setShizukuCompatEnabled(enabled: Boolean) {
        val caller = CallerContext.fromBinder()
        permissionEnforcer.enforceManager(caller, "setShizukuCompatEnabled")
        configManager.setShizukuCompatEnabled(enabled)
        LOGGER.i("Shizuku compatibility layer %s", if (enabled) "enabled" else "disabled")
    }

    override fun isDaemonEnabled(): Boolean {
        val caller = CallerContext.fromBinder()
        permissionEnforcer.enforceManager(caller, "isDaemonEnabled")
        return configManager.isDaemonEnabled()
    }

    override fun setDaemonEnabled(enabled: Boolean) {
        val caller = CallerContext.fromBinder()
        permissionEnforcer.enforceManager(caller, "setDaemonEnabled")
        configManager.setDaemonEnabled(enabled)

        if (enabled) {
            startDaemon()
        } else {
            stopDaemon()
            daemonPid = -1
        }

        LOGGER.i("Process daemon %s", if (enabled) "enabled" else "disabled")
    }

    override fun getSystemService(name: String?): IBinder? {
        val caller = CallerContext.fromBinder()
        permissionEnforcer.enforcePermission(caller, "getSystemService")

        if (name == null) return null

        return Class.forName("android.os.ServiceManager")
            .getMethod("getService", String::class.java)
            .invoke(null, name) as? IBinder
    }

    private fun stopDaemon() {
        DaemonManager.stopDaemon()
    }

    override fun exit() {
        val caller = CallerContext.fromBinder()
        permissionEnforcer.enforceManager(caller, "exit")
        LOGGER.i("exit")
        daemonPid = -1
        stopDaemon()
        exitProcess(0)
    }

    override fun attachApplication(application: IStellarApplication?, args: Bundle?) {
        if (application == null || args == null) {
            return
        }

        val requestPackageName =
            args.getString(StellarApiConstants.ATTACH_APPLICATION_PACKAGE_NAME) ?: return
        val apiVersion = args.getInt(StellarApiConstants.ATTACH_APPLICATION_API_VERSION, -1)

        val callingPid = getCallingPid()
        val callingUid = getCallingUid()
        val isManager: Boolean = MANAGER_APPLICATION_ID == requestPackageName
        var clientRecord: ClientRecord? = null

        val packages = PackageManagerApis.getPackagesForUidNoThrow(callingUid)
        if (!packages.contains(requestPackageName)) {
            LOGGER.w("Requested package $requestPackageName does not belong to uid $callingUid")
            throw SecurityException("Requested package $requestPackageName does not belong to uid $callingUid")
        }

        val existingClient = clientManager.findClient(callingUid, callingPid)
        if (existingClient == null) {
            LOGGER.i("Creating new client record: uid=%d, pid=%d, package=%s", callingUid, callingPid, requestPackageName)
            synchronized(this) {
                clientRecord = clientManager.addClient(
                    callingUid,
                    callingPid,
                    application,
                    requestPackageName,
                    apiVersion
                )
            }
            if (clientRecord == null) {
                LOGGER.w("Failed to add client")
                return
            }
        } else {
            LOGGER.i("Using existing client record: uid=%d, pid=%d, package=%s", callingUid, callingPid, requestPackageName)
            clientRecord = existingClient
        }

        if (isManager) {
            if (configManager.isAccessibilityAutoStartEnabled()) {
                LOGGER.i("Manager connected, granting accessibility service permission...")
                ManagerGrantHelper.grantAccessibilityService()
            }
            try {
                application.asBinder().linkToDeath({
                    LOGGER.i("Manager process died")
                    if (configManager.isAccessibilityAutoStartEnabled()) {
                        LOGGER.i("Granting accessibility service permission...")
                        ManagerGrantHelper.grantAccessibilityService()
                    }
                }, 0)
            } catch (e: Throwable) {
                LOGGER.w(e, "Failed to monitor manager process death")
            }
        }

        LOGGER.i("attachApplication complete: %s %d %d", requestPackageName, callingUid, callingPid)

        val reply = Bundle()
        reply.putInt(StellarApiConstants.BIND_APPLICATION_SERVER_UID, serviceCore.serviceInfo.getUid())
        reply.putInt(
            StellarApiConstants.BIND_APPLICATION_SERVER_VERSION,
            StellarApiConstants.SERVER_VERSION
        )
        reply.putString(
            StellarApiConstants.BIND_APPLICATION_SERVER_SECONTEXT,
            serviceCore.serviceInfo.getSELinuxContext()
        )
        if (!isManager) {
            val permissionGranted =
                clientRecord.allowedMap[StellarApiConstants.PERMISSION_STELLAR] ?: false
            LOGGER.i("Permission status check: uid=%d, pid=%d, package=%s, granted=%s, allowedMap=%s",
                callingUid, callingPid, requestPackageName, permissionGranted,
                clientRecord.allowedMap.toString()
            )
            reply.putBoolean(
                StellarApiConstants.BIND_APPLICATION_PERMISSION_GRANTED,
                permissionGranted
            )
            reply.putBoolean(
                StellarApiConstants.BIND_APPLICATION_SHOULD_SHOW_REQUEST_PERMISSION_RATIONALE,
                false
            )
        }
        try {
            application.bindApplication(reply)
        } catch (e: Throwable) {
            LOGGER.w(e, "attachApplication")
        }
    }

    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
        if (code == ServerConstants.BINDER_TRANSACTION_getApplications) {
            data.enforceInterface(StellarApiConstants.BINDER_DESCRIPTOR)
            val userId = data.readInt()
            val result = ApplicationQueryHelper.getApplications(userId, configManager)
            reply?.let {
                it.writeNoException()
                result.writeToParcel(it, Parcelable.PARCELABLE_WRITE_RETURN_VALUE)
            }
            return true
        } else if (code == StellarApiConstants.BINDER_TRANSACTION_transact) {
            data.enforceInterface(StellarApiConstants.BINDER_DESCRIPTOR)
            transactRemote(data, reply, flags)
            return true
        }
        return super.onTransact(code, data, reply, flags)
    }

    private fun transactRemote(data: Parcel, reply: Parcel?, flags: Int) {
        val caller = CallerContext.fromBinder()
        permissionEnforcer.enforcePermission(caller, "transactRemote")

        val targetBinder = data.readStrongBinder()
        val targetCode = data.readInt()
        val targetFlags: Int

        val clientRecord = clientManager.findClient(caller.uid, caller.pid)

        targetFlags = if (clientRecord != null && clientRecord.apiVersion >= 13) {
            data.readInt()
        } else {
            flags
        }

        LOGGER.d(
            "transact: uid=%d, descriptor=%s, code=%d",
            caller.uid,
            targetBinder.interfaceDescriptor,
            targetCode
        )

        val newData = Parcel.obtain()
        try {
            newData.appendFrom(data, data.dataPosition(), data.dataAvail())
        } catch (tr: Throwable) {
            LOGGER.w(tr, "appendFrom")
            return
        }
        try {
            val id = clearCallingIdentity()
            targetBinder.transact(targetCode, newData, reply, targetFlags)
            restoreCallingIdentity(id)
        } finally {
            newData.recycle()
        }
    }

    override fun checkPermission(permission: String?): Int {
        val caller = CallerContext.fromBinder()
        permissionEnforcer.enforcePermission(caller, "checkPermission")
        return rikka.hidden.compat.PermissionManagerApis.checkPermission(permission, serviceCore.serviceInfo.getUid())
    }

    private fun notifyClientsServiceStarted() {
        clientManager.allClients().forEach { record ->
            try {
                record.client?.onServiceStarted()
            } catch (e: Throwable) {
                LOGGER.w(e, "Failed to notify client of service start: uid=%d, pid=%d, package=%s", record.uid, record.pid, record.packageName)
            }
        }
    }

    private fun startDaemon() {
        try {
            val myPid = android.os.Process.myPid()
            val classpath = System.getProperty("java.class.path") ?: return
            val startCmd = "CLASSPATH=$classpath app_process /system/bin --nice-name=stellar_server roro.stellar.server.StellarService &"
            daemonPid = DaemonManager.startDaemon(myPid, startCmd)
            if (daemonPid > 0) {
                startDaemonMonitor()
            }
        } catch (e: Throwable) {
            LOGGER.e(e, "Failed to start daemon process")
        }
    }

    private fun startDaemonMonitor() {
        Thread {
            while (configManager.isDaemonEnabled()) {
                try {
                    Thread.sleep(5000)
                    if (daemonPid > 0 && !isProcessAlive(daemonPid)) {
                        LOGGER.w("Daemon process death detected, restarting")
                        startDaemon()
                        break
                    }
                } catch (e: Exception) {
                    LOGGER.e(e, "Daemon monitor error")
                }
            }
        }.start()
    }

    private fun isProcessAlive(pid: Int): Boolean {
        return try {
            java.io.File("/proc/$pid").exists()
        } catch (_: Exception) {
            false
        }
    }

    companion object {
        private val LOGGER = Logger("StellarService")

        @JvmStatic
        fun main(args: Array<String>) {
            ServerBootstrap.main(args)
        }
    }
}
