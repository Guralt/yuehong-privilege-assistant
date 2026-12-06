package roro.stellar.manager.startup.service

import android.app.Service
import android.content.Intent
import roro.stellar.manager.compat.BuildUtils.atLeast30
import android.os.IBinder
import android.provider.Settings
import android.util.Log
import android.widget.Toast
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.MutableLiveData
import androidx.lifecycle.Observer
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import roro.stellar.Stellar
import roro.stellar.manager.AppConstants
import roro.stellar.manager.R
import roro.stellar.manager.StellarSettings
import roro.stellar.manager.adb.AdbKeyException
import roro.stellar.manager.adb.AdbMdns
import roro.stellar.manager.adb.AdbWirelessHelper
import roro.stellar.manager.util.EnvironmentUtils
import java.net.ConnectException

class SelfStarterService : Service(), LifecycleOwner {

    private val lifecycleRegistry = LifecycleRegistry(this)
    override val lifecycle: Lifecycle
        get() = lifecycleRegistry

    private val portLive = MutableLiveData<Int>()
    private var adbMdns: AdbMdns? = null
    private val adbWirelessHelper = AdbWirelessHelper()

    private val portObserver = Observer<Int> { p ->
        if (p in 1..65535) {
            Log.i(
                AppConstants.TAG, "Discovered ADB port via mDNS: $p"
            )
            changeTcpipPortThenStart("127.0.0.1", p)
        } else {
            Log.w(AppConstants.TAG, "mDNS returned an invalid port: $p")
        }
    }

    override fun onCreate() {
        super.onCreate()
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
        Log.i(AppConstants.TAG, "Self-starter service created")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_START)
        Log.i(AppConstants.TAG, "Self-starter service starting")

        if (Stellar.pingBinder()) {
            Log.i(AppConstants.TAG, "Stellar already running, stopping service")
            stopSelf()
            return START_NOT_STICKY
        }

        discoverAndStart()
        return START_NOT_STICKY
    }

    private fun discoverAndStart() {
        val wirelessEnabled = Settings.Global.getInt(contentResolver, "adb_wifi_enabled", 0) == 1
        Log.d(AppConstants.TAG, "Wireless debugging enabled setting: $wirelessEnabled")

        if (atLeast30 && wirelessEnabled) {
            Log.i(AppConstants.TAG, "Starting mDNS discovery for wireless ADB port")

            portLive.removeObserver(portObserver)
            portLive.observeForever(portObserver)

            if (adbMdns == null) {
                adbMdns = AdbMdns(context = this, serviceType = AdbMdns.TLS_CONNECT, observer = portObserver, onMaxRefresh = null)
            }
            adbMdns?.start()
        } else {
            Log.i(
                AppConstants.TAG,
                "Using fallback: getting ADB port via SystemProperties (or wireless debugging is off)."
            )
            val port = EnvironmentUtils.getAdbTcpPort()
            if (port > 0) {
                Log.i(
                    AppConstants.TAG,
                    "Discovered ADB port via SystemProperties: $port"
                )
                changeTcpipPortThenStart("127.0.0.1", port)
            } else {
                Log.e(
                    AppConstants.TAG,
                    "Cannot determine ADB TCP port via SystemProperties, aborting."
                )
                stopSelf()
            }
        }
    }

    private fun changeTcpipPortThenStart(host: String, currentPort: Int) {
        val (shouldChange, newPort) = adbWirelessHelper.shouldChangePort(currentPort)
        if (!shouldChange) {
            startStellarViaAdb(host, currentPort)
            return
        }

        Log.i(AppConstants.TAG, "Switching TCP/IP port: $currentPort -> $newPort")
        adbWirelessHelper.changeTcpipPortAfterStart(
            host = host,
            port = currentPort,
            newPort = newPort,
            coroutineScope = lifecycleScope,
            onOutput = { },
            onError = {
                Log.w(AppConstants.TAG, "Port switch failed, starting with original port $currentPort", it)
                startStellarViaAdb(host, currentPort)
            },
            onSuccess = {
                Log.i(AppConstants.TAG, "Port switched successfully, starting with new port $newPort")
                startStellarViaAdb(host, newPort)
            }
        )
    }

    private fun startStellarViaAdb(host: String, port: Int) {
        lifecycleScope.launch(Dispatchers.Main) {
            Toast.makeText(this@SelfStarterService, getString(R.string.starting_stellar_service), Toast.LENGTH_SHORT)
                .show()
        }

        adbWirelessHelper.startStellarViaAdb(
            host = host,
            port = port,
            coroutineScope = lifecycleScope,
            onOutput = { },
            onError = { e ->
                lifecycleScope.launch(Dispatchers.Main) {
                    when (e) {
                        is AdbKeyException -> Toast.makeText(
                            applicationContext,
                            getString(R.string.adb_key_error),
                            Toast.LENGTH_LONG
                        ).show()

                        is ConnectException -> Toast.makeText(
                            applicationContext,
                            getString(R.string.adb_connection_failed, host, port),
                            Toast.LENGTH_LONG
                        ).show()

                        else -> Toast.makeText(
                            applicationContext, getString(R.string.error_prefix, e.message ?: ""), Toast.LENGTH_LONG
                        ).show()
                    }
                    stopSelf()
                }
            },
            onSuccess = {
                Log.i(AppConstants.TAG, "Service started successfully")
                lifecycleScope.launch(Dispatchers.Main) {
                    Toast.makeText(applicationContext, getString(R.string.boot_start_success), Toast.LENGTH_LONG).show()
                    stopSelf()
                }
            })
    }

    override fun onDestroy() {
        if (atLeast30) {
            Log.i(AppConstants.TAG, "Self-starter service being destroyed")
            adbMdns?.stop()
        }

        portLive.removeObserver(portObserver)
        lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null
}
