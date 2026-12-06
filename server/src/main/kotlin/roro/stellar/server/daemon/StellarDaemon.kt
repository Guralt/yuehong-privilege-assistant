package roro.stellar.server.daemon

import android.util.Log

object StellarDaemon {
    private const val TAG = "StellarDaemon"

    @JvmStatic
    fun main(args: Array<String>) {
        if (args.size < 2) {
            return
        }

        val targetPid = args[0].toIntOrNull() ?: return
        val startCommand = args.drop(1).joinToString(" ")

        Log.i(TAG, "Daemon started, monitoring stellar_server PID: $targetPid")

        while (true) {
            try {
                if (!isProcessAlive(targetPid)) {
                    Log.w(TAG, "Target process death detected, running start command")
                    Runtime.getRuntime().exec(arrayOf("sh", "-c", startCommand))
                    break
                }
                Thread.sleep(5000)
            } catch (e: Exception) {
                Log.e(TAG, "Daemon error", e)
            }
        }
    }

    private fun isProcessAlive(pid: Int): Boolean {
        return try {
            java.io.File("/proc/$pid").exists()
        } catch (_: Exception) {
            false
        }
    }
}
