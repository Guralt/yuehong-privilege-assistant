package roro.stellar.manager.adb

import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import roro.stellar.manager.AppConstants
import roro.stellar.manager.StellarSettings
import roro.stellar.manager.StellarSettings.TCPIP_PORT
import roro.stellar.manager.StellarSettings.TCPIP_PORT_ENABLED
import roro.stellar.manager.startup.command.Starter
import java.net.Socket
import javax.net.ssl.SSLException

class AdbWirelessHelper {
    fun hasAdbPermission(host: String, port: Int): Boolean {
        if (port !in 1..65535) return false

        val key = try {
            AdbKey(PreferenceAdbKeyStore(StellarSettings.getPreferences()), "stellar")
        } catch (_: Throwable) {
            return false
        }

        return try {
            AdbClient(host, port, key).use { client ->
                client.connect()
            }
            true
        } catch (_: SSLException) {
            false
        } catch (_: java.net.ConnectException) {
            false
        } catch (_: Throwable) {
            false
        }
    }

    private fun changeTcpipPortIfNeeded(
        host: String,
        port: Int,
        newPort: Int,
        key: AdbKey,
        commandOutput: StringBuilder,
        onOutput: (String) -> Unit
    ): Boolean {
        if (newPort !in 1..65535) {
            Log.w(AppConstants.TAG, "Invalid TCP/IP port: $newPort")
            return false
        }

        val maxRetries = 3
        for (attempt in 1..maxRetries) {
            try {
                var success = false
                AdbClient(host, port, key).use { client ->
                    client.connect()

                    client.tcpip(newPort) {
                        val output = String(it)
                        commandOutput.append(output).append("\n")
                        onOutput(commandOutput.toString())
                        if (output.contains(Regex("restarting in TCP mode port: [0-9]*"))) {
                            success = true
                        }
                    }
                }
                if (success) {
                    Thread.sleep(500)
                    return true
                }
            } catch (e: Exception) {
                // 检查输出是否包含成功消息
                if (commandOutput.contains("restarting in TCP mode port:")) {
                    Log.i(AppConstants.TAG, "Port switched successfully (connection dropped, this is normal)")
                    return true
                }

                // 连接断开可能意味着 tcpip 命令已执行，检查新端口是否可用
                Log.d(AppConstants.TAG, "Connection dropped, waiting to check whether new port $newPort is available...")
                Thread.sleep(1000)

                if (waitForAdbPortAvailable(host, newPort, timeoutMs = 5000L)) {
                    Log.i(AppConstants.TAG, "Port switched successfully: new port $newPort is available")
                    return true
                }

                Log.w(AppConstants.TAG, "Port switch attempt $attempt/$maxRetries failed: ${e.message ?: "Connection dropped"}")
                if (attempt < maxRetries) {
                    Thread.sleep(1000L * attempt)
                }
            }
        }
        return false
    }

    private fun waitForAdbPortAvailable(
        host: String,
        port: Int,
        timeoutMs: Long = 15000L
    ): Boolean {
        val intervalMs = 500L
        var elapsed = 0L
        Log.d(AppConstants.TAG, "Waiting for ADB port ${host}:${port} to become available...")
        while (elapsed < timeoutMs) {
            try {
                Socket(host, port).use { socket ->
                    socket.soTimeout = 2000
                    Log.i(AppConstants.TAG, "ADB port ${host}:${port} is available")
                    return true
                }
            } catch (e: Exception) {
                Log.v(AppConstants.TAG, "Port $port not ready yet (waited ${elapsed}ms): ${e.message}")
                Thread.sleep(intervalMs)
                elapsed += intervalMs
            }
        }
        Log.w(AppConstants.TAG, "Timed out waiting for ADB port ${host}:${port}")
        return false
    }

    fun startStellarViaAdb(
        host: String,
        port: Int,
        coroutineScope: CoroutineScope,
        onOutput: (String) -> Unit,
        onError: (Throwable) -> Unit,
        onSuccess: () -> Unit = {}
    ) {
        coroutineScope.launch(Dispatchers.IO) {
            try {
                Log.d(AppConstants.TAG, "Trying to start Stellar via ADB at ${host}:${port}")

                val key = try {
                    AdbKey(
                        PreferenceAdbKeyStore(StellarSettings.getPreferences()), "stellar"
                    )
                } catch (e: Throwable) {
                    Log.e(AppConstants.TAG, "ADB key error", e)
                    onError(AdbKeyException(e))
                    return@launch
                }

                if (!waitForAdbPortAvailable(host, port, timeoutMs = 15000L)) {
                    Log.w(AppConstants.TAG, "Timed out waiting for ADB port ${port} to become available")
                    onError(Exception("Timed out waiting for ADB port ${port} to become available"))
                    return@launch
                }

                try {
                    AdbClient(host, port, key).use { client ->
                        client.connect()
                        Log.i(AppConstants.TAG, "ADB connected to ${host}:${port}. Executing start command...")

                        client.shellCommand(Starter.wirelessDebuggingCommand) { output ->
                            val outputString = String(output)
                            onOutput(outputString)
                            Log.d(AppConstants.TAG, "Stellar start output snippet: $outputString")
                        }
                    }
                } catch (_: java.io.EOFException) {
                    Log.i(AppConstants.TAG, "ADB shell stream closed (service process has forked, this is normal)")
                } catch (e: Throwable) {
                    Log.e(AppConstants.TAG, "ADB connection/command execution failed", e)
                    onError(e)
                    return@launch
                }

                Log.i(AppConstants.TAG, "Starting Stellar via ADB completed successfully")
                onSuccess()
            } catch (e: Throwable) {
                Log.e(AppConstants.TAG, "Error in startStellarViaAdb", e)
                onError(e)
            }
        }
    }

    fun changeTcpipPortAfterStart(
        host: String,
        port: Int,
        newPort: Int,
        coroutineScope: CoroutineScope,
        onOutput: (String) -> Unit,
        onError: (Throwable) -> Unit,
        onSuccess: () -> Unit
    ) {
        coroutineScope.launch(Dispatchers.IO) {
            try {
                if (newPort !in 1..65535 || newPort == port) {
                    Log.i(AppConstants.TAG, "No port switch needed")
                    onSuccess()
                    return@launch
                }

                val key = try {
                    AdbKey(
                        PreferenceAdbKeyStore(StellarSettings.getPreferences()), "stellar"
                    )
                } catch (e: Throwable) {
                    Log.e(AppConstants.TAG, "ADB key error", e)
                    onError(AdbKeyException(e))
                    return@launch
                }

                val commandOutput = StringBuilder()
                val success = changeTcpipPortIfNeeded(host, port, newPort, key, commandOutput, onOutput)

                if (success) {
                    Log.i(AppConstants.TAG, "Port switched successfully: $port -> $newPort")
                    onSuccess()
                } else {
                    onError(Exception("Cannot switch to port $newPort, check whether the port is in use"))
                }
            } catch (e: Throwable) {
                Log.e(AppConstants.TAG, "Error in changeTcpipPortAfterStart", e)
                onError(e)
            }
        }
    }

    fun shouldChangePort(currentPort: Int): Pair<Boolean, Int> {
        val portEnabled = StellarSettings.getPreferences().getBoolean(TCPIP_PORT_ENABLED, true)
        if (!portEnabled) return false to -1

        val portStr = StellarSettings.getPreferences().getString(TCPIP_PORT, "")
        if (portStr.isNullOrEmpty()) return false to -1

        return try {
            val newPort = portStr.toInt()
            (newPort != currentPort && newPort in 1..65535) to newPort
        } catch (_: NumberFormatException) {
            false to -1
        }
    }
}
