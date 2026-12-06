package roro.stellar.server.userservice

import android.os.IBinder
import android.os.IBinder.DeathRecipient
import android.os.Parcel
import com.stellar.server.IUserServiceCallback
import roro.stellar.server.util.Logger

class UserServiceRecord(
    val token: String,
    val callingUid: Int,
    val callingPid: Int,
    val packageName: String,
    val className: String,
    val processNameSuffix: String,
    val versionCode: Long,
    val serviceMode: Int,
    val verificationToken: String,
    val callback: IUserServiceCallback?,
    private val onRemove: (UserServiceRecord) -> Unit
) {
    companion object {
        private val LOGGER = Logger("UserServiceRecord")
    }

    var serviceBinder: IBinder? = null
        private set

    var servicePid: Int = -1
        private set

    var started: Boolean = false

    private var removed: Boolean = false

    val isConnected: Boolean
        get() = serviceBinder?.pingBinder() == true

    private var deathRecipient: DeathRecipient? = null

    fun onServiceAttached(binder: IBinder, pid: Int) {
        serviceBinder = binder
        servicePid = pid

        deathRecipient = DeathRecipient {
            LOGGER.i("UserService died: token=%s, package=%s, class=%s",
                token, packageName, className)
            onServiceDied()
        }

        try {
            binder.linkToDeath(deathRecipient!!, 0)
        } catch (e: Exception) {
            LOGGER.w(e, "Failed to link death listener")
        }

        try {
            callback?.onServiceConnected(binder, verificationToken)
        } catch (e: Exception) {
            LOGGER.w(e, "Failed to notify service connection")
        }
    }

    private fun onServiceDied() {
        removed = true
        deathRecipient?.let { serviceBinder?.unlinkToDeath(it, 0) }
        try {
            callback?.onServiceDisconnected()
        } catch (e: Exception) {
            LOGGER.w(e, "Failed to notify service disconnection")
        }
        onRemove(this)
    }

    fun removeSelf(silent: Boolean = false) {
        if (removed) {
            LOGGER.d("Service already removed, skipping: token=%s", token)
            return
        }
        removed = true

        LOGGER.i("Stopping service: %s", className)

        serviceBinder?.let { binder ->
            val data = Parcel.obtain()
            val reply = Parcel.obtain()
            try {
                binder.transact(UserServiceConstants.TRANSACTION_DESTROY, data, reply, 0)
                reply.readException()
                LOGGER.i("Called service's built-in destroy()")
            } catch (e: Exception) {
                LOGGER.w(e, "Failed to call service destroy()")
            } finally {
                data.recycle()
                reply.recycle()
            }
        }

        deathRecipient?.let { recipient ->
            serviceBinder?.unlinkToDeath(recipient, 0)
        }

        if (!silent) {
            try {
                callback?.onServiceDisconnected()
            } catch (e: Exception) {
                LOGGER.w(e, "Failed to notify service disconnection")
            }
        }

        onRemove(this)
    }

    fun getKey(): String {
        return "$packageName:$className:$processNameSuffix"
    }
}
