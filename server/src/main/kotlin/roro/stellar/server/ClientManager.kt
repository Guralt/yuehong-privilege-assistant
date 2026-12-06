package roro.stellar.server

import android.os.IBinder.DeathRecipient
import android.os.RemoteException
import com.stellar.server.IStellarApplication
import moe.shizuku.server.IShizukuApplication
import roro.stellar.StellarApiConstants.PERMISSION_STELLAR
import roro.stellar.server.util.Logger
import java.util.concurrent.ConcurrentHashMap

open class ClientManager(
    val configManager: ConfigManager
) {
    private val clientsByKey = ConcurrentHashMap<Long, ClientRecord>()
    private val clientsByUid = ConcurrentHashMap<Int, MutableSet<ClientRecord>>()

    private fun makeKey(uid: Int, pid: Int): Long = (uid.toLong() shl 32) or (pid.toLong() and 0xFFFFFFFFL)

    fun findClients(uid: Int): List<ClientRecord> = clientsByUid[uid]?.toList() ?: emptyList()

    fun allClients(): List<ClientRecord> = clientsByKey.values.toList()

    fun findClient(uid: Int, pid: Int): ClientRecord? = clientsByKey[makeKey(uid, pid)]

    private fun addToMaps(record: ClientRecord) {
        clientsByKey[makeKey(record.uid, record.pid)] = record
        clientsByUid.getOrPut(record.uid) { ConcurrentHashMap.newKeySet() }.add(record)
    }

    private fun removeFromMaps(record: ClientRecord) {
        clientsByKey.remove(makeKey(record.uid, record.pid))
        clientsByUid[record.uid]?.remove(record)
    }

    fun getOrCreateClient(uid: Int, pid: Int, packageName: String, apiVersion: Int = 0): ClientRecord {
        findClient(uid, pid)?.let { return it }

        val record = ClientRecord(uid, pid, null, packageName, apiVersion)

        configManager.find(uid)?.let { entry ->
            for (permission in entry.permissions) {
                record.allowedMap[permission.key] = permission.value == ConfigManager.FLAG_GRANTED
            }
        }

        addToMaps(record)
        LOGGER.i("Created Shizuku client record: uid=%d, pid=%d, package=%s", uid, pid, packageName)
        return record
    }

    fun attachShizukuApplication(uid: Int, pid: Int, application: IShizukuApplication, packageName: String, apiVersion: Int = 0): ClientRecord {
        val record = getOrCreateClient(uid, pid, packageName, apiVersion)
        record.shizukuApplication = application

        try {
            application.asBinder().linkToDeath({
                LOGGER.i("Shizuku client died: uid=%d, pid=%d", uid, pid)
                record.shizukuApplication = null
                if (record.client == null) {
                    removeFromMaps(record)
                }
            }, 0)
        } catch (e: RemoteException) {
            LOGGER.w(e, "attachShizukuApplication: linkToDeath failed")
        }

        LOGGER.i("Attached Shizuku app: uid=%d, pid=%d", uid, pid)
        return record
    }

    @JvmOverloads
    fun requireClient(
        callingUid: Int,
        callingPid: Int,
        requiresPermission: Boolean = false
    ): ClientRecord {
        val clientRecord = findClient(callingUid, callingPid)
            ?: throw IllegalStateException("Not a connected client").also {
                LOGGER.w("Caller (uid %d, pid %d) is not an attached client", callingUid, callingPid)
            }
        if (requiresPermission && clientRecord.allowedMap[PERMISSION_STELLAR] != true) {
            throw SecurityException("Caller has no permission")
        }
        return clientRecord
    }

    fun addClient(
        uid: Int,
        pid: Int,
        client: IStellarApplication,
        packageName: String,
        apiVersion: Int
    ): ClientRecord? {
        val clientRecord = ClientRecord(uid, pid, client, packageName, apiVersion)

        val oldConfig = configManager.findOldConfigByPackageName(uid, packageName)
        if (oldConfig != null) {
            val (oldUid, _) = oldConfig
            LOGGER.i("App reinstall detected: %s UID changed from %d to %d, deleting old config and creating a new one", packageName, oldUid, uid)
            configManager.remove(oldUid)
        }

        var entry = configManager.find(uid)
        if (entry == null) {
            LOGGER.i("Created config for new UID: uid=%d, package=%s", uid, packageName)
            configManager.createConfigWithAllPermissions(uid, packageName)
            entry = configManager.find(uid)
        }

        LOGGER.i("addClient: uid=%d, pid=%d, package=%s, configEntry=%s",
            uid, pid, packageName, if (entry != null) "found" else "null")
        if (entry != null) {
            LOGGER.i("Loaded permission config: uid=%d, permissions=%s", uid, entry.permissions.toString())
            for (permission in entry.permissions) {
                clientRecord.allowedMap[permission.key] = permission.value == ConfigManager.FLAG_GRANTED
            }
        } else {
            LOGGER.w("No config entry found for uid=%d, permission needs to be requested again", uid)
        }
        LOGGER.i("Client record created: uid=%d, allowedMap=%s", uid, clientRecord.allowedMap.toString())

        val binder = client.asBinder()
        val deathRecipient = DeathRecipient {
            LOGGER.i("Client death callback: uid=%d, pid=%d, package=%s", uid, pid, packageName)
            removeFromMaps(clientRecord)
        }
        try {
            binder.linkToDeath(deathRecipient, 0)
        } catch (e: RemoteException) {
            LOGGER.w(e, "addClient: linkToDeath failed")
            return null
        }

        addToMaps(clientRecord)
        LOGGER.i("Client record added: uid=%d, pid=%d, total clients=%d", uid, pid, clientsByKey.size)
        return clientRecord
    }

    companion object {
        protected val LOGGER: Logger = Logger("ClientManager")
    }
}
