package roro.stellar.manager.adb

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.lifecycle.Observer
import java.io.IOException
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.util.concurrent.Executors

@RequiresApi(Build.VERSION_CODES.R)
class AdbMdns(
    context: Context,
    private val serviceType: String,
    private val observer: Observer<Int>,
    private val onMaxRefresh: (() -> Unit)? = null,
    private val onStatusUpdate: ((String) -> Unit)? = null,
    private val maxRefreshCount: Int = MAX_REFRESH_COUNT,
    private val onPermissionRequired: (() -> Unit)? = null
) {

    @Volatile
    private var registered = false
    @Volatile
    private var running = false
    @Volatile
    private var pendingRestart = false
    @Volatile
    private var startFailedRetryCount = 0
    @Volatile
    private var refreshCount = 0
    @Volatile
    private var serviceFound = false
    @Volatile
    private var resolving = false
    private var serviceName: String? = null
    private var listener: DiscoveryListener? = null
    private val nsdManager: NsdManager = context.getSystemService(NsdManager::class.java)

    private var executor = Executors.newSingleThreadExecutor()

    private val mainHandler = Handler(Looper.getMainLooper())

    private val refreshRunnable = object : Runnable {
        override fun run() {
            if (!running) return

            if (serviceFound) return

            if (refreshCount >= maxRefreshCount) {
                Log.v(TAG, "Search count reached the limit, stopping automatically")
                stop()
                onMaxRefresh?.invoke()
                return
            }

            if (registered && !pendingRestart && !serviceFound && !resolving) {
                refreshCount++
                Log.v(TAG, "Refreshing service discovery (refresh #${refreshCount})")
                pendingRestart = true
                try {
                    listener?.let { nsdManager.stopServiceDiscovery(it) }
                } catch (e: Exception) {
                    Log.e(TAG, "Failed to stop service discovery", e)
                    pendingRestart = false
                }
            }

            mainHandler.postDelayed(this, CHECK_INTERVAL_MILLIS)
        }
    }

    fun start() {
        if (running) return
        running = true
        startFailedRetryCount = 0
        refreshCount = 0
        serviceFound = false
        resolving = false

        if (executor.isShutdown) {
            executor = Executors.newSingleThreadExecutor()
        }

        onStatusUpdate?.invoke("Starting service discovery...")
        startDiscoveryInternal()
        mainHandler.postDelayed(refreshRunnable, INITIAL_DELAY_MILLIS)
    }

    private fun startDiscoveryInternal() {
        if (!running || registered) return

        try {
            listener = DiscoveryListener(this)
            nsdManager.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, listener)
            Log.v(TAG, "Starting service discovery: $serviceType")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start service discovery", e)
            scheduleRetryStart()
        }
    }

    private fun scheduleRetryStart() {
        if (!running) return
        if (startFailedRetryCount >= MAX_START_RETRY) {
            Log.e(TAG, "Service discovery start retries reached the limit")
            return
        }
        startFailedRetryCount++
        Log.v(TAG, "Will retry starting in ${RETRY_DELAY_MILLIS}ms (attempt $startFailedRetryCount)")
        mainHandler.postDelayed({
            if (running && !registered) {
                startDiscoveryInternal()
            }
        }, RETRY_DELAY_MILLIS)
    }

    fun stop() {
        if (!running) return
        running = false
        mainHandler.removeCallbacks(refreshRunnable)
        if (registered) {
            try {
                listener?.let { nsdManager.stopServiceDiscovery(it) }
            } catch (e: Exception) {
                Log.e(TAG, "Failed to stop service discovery", e)
            }
        }
        listener = null
        registered = false
        pendingRestart = false
    }

    fun destroy() {
        stop()
        executor.shutdown()
    }

    private fun onDiscoveryStart() {
        registered = true
    }

    private fun onDiscoveryStop() {
        registered = false
        if (pendingRestart && running) {
            pendingRestart = false
            mainHandler.postDelayed({
                if (running && !registered) {
                    startDiscoveryInternal()
                }
            }, RESTART_DELAY_MILLIS)
        }
    }

    @Suppress("DEPRECATION")
    private fun onServiceFound(info: NsdServiceInfo) {
        resolving = true
        nsdManager.resolveService(info, ResolveListener(this))
    }

    private fun onServiceLost(info: NsdServiceInfo) {
        if (info.serviceName == serviceName) observer.onChanged(-1)
    }

    @Suppress("DEPRECATION")
    private fun onServiceResolved(resolvedService: NsdServiceInfo) {
        if (!running) return
        
        executor.execute {
            try {
                val isLocalService = NetworkInterface.getNetworkInterfaces()
                    .asSequence()
                    .any { networkInterface ->
                        networkInterface.inetAddresses
                            .asSequence()
                            .any { resolvedService.host.hostAddress == it.hostAddress }
                    }

                Log.v(TAG, "isLocalService=$isLocalService, running=$running")

                if (!isLocalService || !running) {
                    return@execute
                }

                val portAvailable = isPortAvailable(resolvedService.port)
                Log.v(TAG, "portAvailable=$portAvailable, port=${resolvedService.port}")

                if (portAvailable && running) {
                    mainHandler.post {
                        if (running && !serviceFound) {
                            serviceFound = true
                            mainHandler.removeCallbacks(refreshRunnable)
                            serviceName = resolvedService.serviceName
                            Log.i(TAG, "Service found, stopping refresh")
                            observer.onChanged(resolvedService.port)
                        }
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "Service verification failed", e)
            }
        }
    }

    private fun isPortAvailable(port: Int) = try {
        ServerSocket().use {
            it.bind(InetSocketAddress("127.0.0.1", port), 1)
            false
        }
    } catch (_: IOException) {
        true
    }

    internal class DiscoveryListener(private val adbMdns: AdbMdns) : NsdManager.DiscoveryListener {
        override fun onDiscoveryStarted(serviceType: String) {
            Log.v(TAG, "Discovery started: $serviceType")
            adbMdns.startFailedRetryCount = 0
            adbMdns.onDiscoveryStart()
        }

        override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
            Log.e(TAG, "Failed to start discovery: $serviceType, errorCode=$errorCode")
            adbMdns.registered = false
            if (Build.VERSION.SDK_INT >= 37 && errorCode == NsdManager.FAILURE_PERMISSION_DENIED) {
                adbMdns.stop()
                adbMdns.onPermissionRequired?.invoke()
                return
            }
            adbMdns.scheduleRetryStart()
        }

        override fun onDiscoveryStopped(serviceType: String) {
            Log.v(TAG, "Discovery stopped: $serviceType")
            adbMdns.onDiscoveryStop()
        }

        override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
            Log.e(TAG, "Failed to stop discovery: $serviceType, errorCode=$errorCode")
            adbMdns.registered = false
            adbMdns.pendingRestart = false
            if (adbMdns.running) {
                adbMdns.mainHandler.postDelayed({
                    if (adbMdns.running && !adbMdns.registered) {
                        adbMdns.startDiscoveryInternal()
                    }
                }, RESTART_DELAY_MILLIS)
            }
        }

        override fun onServiceFound(serviceInfo: NsdServiceInfo) {
            Log.v(TAG, "Discovered service: ${serviceInfo.serviceName}")
            adbMdns.onServiceFound(serviceInfo)
        }

        override fun onServiceLost(serviceInfo: NsdServiceInfo) {
            Log.v(TAG, "Service lost: ${serviceInfo.serviceName}")
            adbMdns.onServiceLost(serviceInfo)
        }
    }

    internal class ResolveListener(private val adbMdns: AdbMdns) : NsdManager.ResolveListener {
        override fun onResolveFailed(nsdServiceInfo: NsdServiceInfo, i: Int) {
            Log.e(TAG, "Failed to resolve service: ${nsdServiceInfo.serviceName}, errorCode=$i")
            adbMdns.resolving = false
        }

        override fun onServiceResolved(nsdServiceInfo: NsdServiceInfo) {
            Log.v(TAG, "Resolved service successfully: ${nsdServiceInfo.serviceName}, host=${nsdServiceInfo.host}, port=${nsdServiceInfo.port}")
            adbMdns.resolving = false
            adbMdns.onServiceResolved(nsdServiceInfo)
        }

    }

    companion object {
        const val TLS_CONNECT = "_adb-tls-connect._tcp"
        const val TLS_PAIRING = "_adb-tls-pairing._tcp"
        const val TAG = "AdbMdns"
        const val CHECK_INTERVAL_MILLIS = 500L
        const val INITIAL_DELAY_MILLIS = 2000L
        const val RESTART_DELAY_MILLIS = 100L
        const val RETRY_DELAY_MILLIS = 100L
        const val MAX_START_RETRY = 10
        const val MAX_REFRESH_COUNT = 100
    }
}

