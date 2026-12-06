package roro.stellar.server.ext

import android.content.Intent
import android.os.Binder
import rikka.hidden.compat.ActivityManagerApis
import roro.stellar.StellarApiConstants
import roro.stellar.server.ConfigManager
import roro.stellar.server.binder.BinderDistributor
import roro.stellar.server.util.Logger
import roro.stellar.server.util.UserHandleCompat

object FollowStellarStartupExt {
    const val ACTION_FOLLOW_STARTUP = StellarApiConstants.ACTION_FOLLOW_STARTUP
    const val PERMISSION_FOLLOW_STARTUP = StellarApiConstants.PERMISSION_FOLLOW_STARTUP

    private val LOGGER: Logger = Logger("FollowStellarStartupExt")

    fun schedule(binder: Binder?, configManager: ConfigManager) {
        for ((uid, entry) in configManager.packages) {
            if (entry.permissions[PERMISSION_FOLLOW_STARTUP] != ConfigManager.FLAG_GRANTED) {
                LOGGER.v("Skipping follow-startup for uid=%d: follow-startup permission not granted", uid)
                continue
            }

            if (entry.permissions[StellarApiConstants.PERMISSION_STELLAR] != ConfigManager.FLAG_GRANTED) {
                LOGGER.w(
                    "uid=%d has follow-startup granted but base Stellar permission not granted; startup broadcast will still be sent",
                    uid
                )
            }

            for (packageName in entry.packages) {
                val userId = UserHandleCompat.getUserId(uid)
                val binderSent = BinderDistributor.sendBinderToUserApp(
                    binder = binder,
                    packageName = packageName,
                    userId = userId
                )
                if (!binderSent) {
                    LOGGER.w(
                        "Failed to pre-send Binder to %s, continuing to send follow-startup broadcast",
                        packageName
                    )
                }
                broadcast(
                    action = ACTION_FOLLOW_STARTUP,
                    packageName = packageName,
                    uid = uid
                )
            }
        }
    }

    private fun broadcast(
        action: String,
        packageName: String,
        uid: Int
    ) {
        val userId = UserHandleCompat.getUserId(uid)
        LOGGER.i(
            "Sending follow-startup broadcast: packageName=%s, uid=%d, userId=%d, action=%s",
            packageName,
            uid,
            userId,
            action
        )

        try {
            ActivityManagerApis.broadcastIntent(
                Intent().apply {
                    setAction(action)
                    setPackage(packageName)
                    addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
                }, null, null, 0, null, null,
                null, -1, null, true, false, userId
            )
            LOGGER.i(
                "Follow-startup broadcast submitted: packageName=%s, uid=%d, action=%s",
                packageName,
                uid,
                action
            )
        } catch (tr: Throwable) {
            LOGGER.e(
                tr,
                "Failed to send follow-startup broadcast: packageName=%s, uid=%d, action=%s",
                packageName,
                uid,
                action
            )
        }
    }
}
