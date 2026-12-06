package roro.stellar.server.bootstrap

import android.content.pm.ApplicationInfo
import android.ddm.DdmHandleAppName
import android.os.Looper
import android.os.ServiceManager
import rikka.hidden.compat.PackageManagerApis
import roro.stellar.server.ServerConstants.MANAGER_APPLICATION_ID
import roro.stellar.server.StellarService
import roro.stellar.server.util.Logger

object ServerBootstrap {
    private val LOGGER = Logger("ServerBootstrap")

    @JvmStatic
    fun main(args: Array<String>) {
        DdmHandleAppName.setAppName("stellar_server", 0)
        Looper.prepareMainLooper()
        StellarService()
        Looper.loop()
    }

    fun waitSystemService(name: String) {
        while (ServiceManager.getService(name) == null) {
            try {
                LOGGER.i("Service $name has not started yet, waiting 1 second.")
                Thread.sleep(1000)
            } catch (_: InterruptedException) {
            }
        }
    }

    val managerApplicationInfo: ApplicationInfo?
        get() = PackageManagerApis.getApplicationInfoNoThrow(MANAGER_APPLICATION_ID, 0, 0)
}
