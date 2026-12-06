package roro.stellar.manager.ui.features.wired

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.delay
import kotlinx.coroutines.CancellationException
import roro.stellar.manager.adb.UsbAdbClient
import roro.stellar.yuehong.shell.DeviceBrandResolver
import roro.stellar.yuehong.shell.DeviceProfile
import roro.stellar.yuehong.shell.BundledPayload
import roro.stellar.yuehong.shell.BundledPayloadCatalog
import roro.stellar.yuehong.shell.KernelSuManagerSelection
import java.io.File
import java.io.FileOutputStream
import java.io.IOException

internal enum class VivoWiredStage {
    Idle,
    Connecting,
    CollectingDeviceInfo,
    DownloadingPayload,
    TransferringPayload,
    Rebooting,
    Reconnecting,
    WaitingForBoot,
    ExecutingPayload,
    CheckingRoot,
    ActivatingJailbreak,
    Done,
    Failed,
}

internal data class VivoWiredProgress(
    val stage: VivoWiredStage = VivoWiredStage.Idle,
    val running: Boolean = false,
    val status: String = "Waiting to connect to vivo/iQOO target device",
    val target: String = "Target device not read yet",
    val transferProgress: Int? = null,
    val logs: List<String> = emptyList(),
    val success: Boolean = false,
    val successGeneration: Int = 0,
    val successProfile: DeviceProfile? = null,
)

internal data class VivoWiredLocalRequest(
    val uri: Uri,
    val command: String,
)

/** USB-host ADB privilege flow using a bundled privilege file or a user-selected local file. */
internal class VivoWiredEscalator(
    context: Context,
    private val connectTarget: suspend (waitingAfterReboot: Boolean) -> UsbAdbClient,
    private val publish: (VivoWiredProgress) -> Unit,
) : AutoCloseable {
    private val appContext = context.applicationContext
    private val activationLabel = "KernelSU"
    private var state = VivoWiredProgress()

    suspend fun run(
        localRequest: VivoWiredLocalRequest? = null,
        bundledPayload: BundledPayload? = null,
    ) {
        require((localRequest == null) != (bundledPayload == null)) { "Must select a bundled payload or a local file" }
        var client: UsbAdbClient? = null
        var payloadFile: File? = null
        try {
            update(VivoWiredStage.Connecting, "Connecting to target device")
            client = connectTarget(false)

            update(VivoWiredStage.CollectingDeviceInfo, "Reading target device info")
            val profile = collectTargetProfile(client)
            if (localRequest == null) {
                requireVivo(profile)
            } else {
                log("Local escalation file mode skips vivo/iQOO brand check")
            }
            setTarget(profile)
            log("Target device confirmed: ${profile.brandName} ${profile.modelName}")
            log("Model=${profile.modelName}")
            log("System=${profile.systemVersion}")
            log("Kernel=${profile.kernelVersion}")

            val payloadCommand: String
            val suPath: String
            if (bundledPayload != null) {
                validateCommand(bundledPayload.command)
                update(VivoWiredStage.DownloadingPayload, "Reading bundled escalation file")
                val source = BundledPayloadCatalog.fileFor(appContext, bundledPayload)
                    ?: throw IOException("Bundled escalation file verification failed")
                payloadFile = copyBundledPayload(source)
                payloadCommand = runtimeBundledCommand(bundledPayload)
                suPath = LOCAL_PAYLOAD_SU_PATH
                log("Selected bundled escalation file: ${bundledPayload.library}")
            } else {
                validateCommand(localRequest!!.command, local = true)
                update(VivoWiredStage.DownloadingPayload, "Reading local escalation file")
                payloadFile = copyLocalPayload(localRequest.uri)
                payloadCommand = localRequest.command
                suPath = LOCAL_PAYLOAD_SU_PATH
                log("Local escalation file read, not requesting server")
            }

            update(VivoWiredStage.TransferringPayload, "Transferring escalation file")
            client.shell("rm -f -- '$REMOTE_PAYLOAD'")
            client = pushFileWithRetry(client, payloadFile, REMOTE_PAYLOAD)
            val installCheck = client.shell("chmod 0755 '$REMOTE_PAYLOAD' && test -f '$REMOTE_PAYLOAD' && test -x '$REMOTE_PAYLOAD'")
            if (installCheck.exitCode != 0) throw IOException("Failed to install escalation file on target device: ${installCheck.output}")
            log("Escalation file written to target device: $REMOTE_PAYLOAD")

            update(VivoWiredStage.Rebooting, "Rebooting target device")
            log("Sending target device reboot command")
            try {
                client.reboot()
            } catch (error: IOException) {
                // A successful reboot commonly disconnects USB before adbd can return a close frame.
                log("Target device entered reboot phase: ${error.message.orEmpty()}")
            }
            client.close()
            client = null

            update(VivoWiredStage.Reconnecting, "Waiting for target device to reconnect")
            delay(REBOOT_DISCONNECT_GRACE_MS)
            client = connectTarget(true)
            log("Target device ADB reconnected")

            update(VivoWiredStage.WaitingForBoot, "Waiting for target device to finish booting")
            client = waitForBootCompleted(client)
            log("Target device system boot completed")
            update(VivoWiredStage.WaitingForBoot, "Target device booted, waiting 5 seconds")
            log("Target device fully booted, waiting 5 seconds before running escalation command")
            delay(POST_BOOT_COMMAND_DELAY_MS)

            val commandSource = if (bundledPayload != null) "Bundled" else "Local"
            update(VivoWiredStage.ExecutingPayload, "Running ${commandSource} escalation command")
            log("Starting ${commandSource} escalation command: $payloadCommand")
            val execution = client.shell(payloadCommand)
            log("${commandSource} escalation command output: ${execution.output.trim().ifBlank { "<empty>" }}")
            log("${commandSource} escalation command exit code=${execution.exitCode}")
            if (execution.exitCode != 0) {
                if (bundledPayload != null) {
                    throw IOException("Bundled escalation command exit code=${execution.exitCode}")
                }
                log("Local escalation command exit code=${execution.exitCode}, continuing to check temp root")
            }

            log("${commandSource} escalation command finished, starting temp root check")
            update(VivoWiredStage.CheckingRoot, "Confirming temp root")
            val rootCheck = client.shell("$suPath -c id")
            if (!ROOT_UID_PATTERN.containsMatchIn(rootCheck.output)) {
                throw IOException("Temp root check did not return uid=0: ${rootCheck.output}")
            }
            log("Target device temp root confirmed")

            update(VivoWiredStage.ActivatingJailbreak, "Transferring $activationLabel activation script")
            val activationScript = copyActivationScript()
            try {
                client = pushFileWithRetry(
                    initialClient = client,
                    source = activationScript,
                    destination = ACTIVATION_SCRIPT_DESTINATION,
                    mode = ACTIVATION_SCRIPT_MODE,
                )
            } finally {
                activationScript.delete()
            }
            update(VivoWiredStage.ActivatingJailbreak, "Activating $activationLabel")
            val managerPackage = KernelSuManagerSelection.selectedPackage(appContext)
            val manager = KernelSuManagerSelection.selectedManagerTarget(appContext)
                ?.takeIf { it.packageName == managerPackage }
                ?: throw IOException(
                    "No compatible ksud found for selected KernelSU manager $managerPackage",
                )
            val targetKsudPath = resolveTargetKsudPath(client, manager.libKsudPath, managerPackage)
            log("Selected KernelSU manager package: $managerPackage")
            log("Target device ksud path: $targetKsudPath")
            val activationCommand = "YHROOT_KSUD=${shellQuote(targetKsudPath)} " +
                "YHROOT_KSU_PACKAGE=${shellQuote(managerPackage)} " +
                "/system/bin/sh ${shellQuote(ACTIVATION_SCRIPT_DESTINATION)}"
            val activation = client.shell(
                "chmod 0700 ${shellQuote(ACTIVATION_SCRIPT_DESTINATION)} && " +
                    "${shellQuote(suPath)} -c ${shellQuote(activationCommand)}",
            )
            if (activation.output.isNotBlank()) log(activation.output)
            if (activation.exitCode != 0) {
                throw IOException("Activation script exit code=${activation.exitCode}")
            }

            client.shell("rm -f -- '$REMOTE_PAYLOAD'")
            state = state.copy(
                stage = VivoWiredStage.Done,
                running = false,
                status = "Target device escalation complete",
                success = true,
                successProfile = profile,
                successGeneration = state.successGeneration + 1,
            )
            log("vivo/iQOO wired escalation flow complete")
        } catch (cancelled: CancellationException) {
            state = state.copy(
                stage = VivoWiredStage.Idle,
                running = false,
                status = "Operation stopped",
                success = false,
                successProfile = null,
            )
            log("Operation stopped")
            throw cancelled
        } catch (error: Throwable) {
            val reason = error.message?.takeIf(String::isNotBlank) ?: error.javaClass.simpleName
            state = state.copy(
                stage = VivoWiredStage.Failed,
                running = false,
                status = reason,
                success = false,
                successProfile = null,
            )
            log("Failed: $reason")
        } finally {
            payloadFile?.delete()
            runCatching { client?.shell("rm -f -- '$REMOTE_PAYLOAD'") }
            runCatching { client?.close() }
            publish(state)
        }
    }

    private suspend fun pushFileWithRetry(
        initialClient: UsbAdbClient,
        source: File,
        destination: String,
        mode: Int? = null,
    ): UsbAdbClient {
        var client = initialClient
        var resumeRemoteParts = false
        val completedPartIndices = linkedSetOf<Int>()
        val deferredPartIndices = linkedSetOf<Int>()
        val partFailures = mutableMapOf<Int, Int>()
        var transportFailures = 0
        var reconnects = 0
        while (true) {
            try {
                if (mode == null) {
                    client.push(
                        source = source,
                        destination = destination,
                        resumeRemoteParts = resumeRemoteParts,
                        completedPartIndices = completedPartIndices,
                        deferredPartIndices = deferredPartIndices,
                        onLog = ::log,
                        onProgress = ::publishTransferProgress,
                    )
                } else {
                    client.push(
                        source = source,
                        destination = destination,
                        mode = mode,
                        resumeRemoteParts = resumeRemoteParts,
                        completedPartIndices = completedPartIndices,
                        deferredPartIndices = deferredPartIndices,
                        onLog = ::log,
                        onProgress = ::publishTransferProgress,
                    )
                }
                return client
            } catch (error: UsbAdbClient.TransportException) {
                val interruptedPart = error.transferPartIndex
                if (interruptedPart != null) {
                    val failures = (partFailures[interruptedPart] ?: 0) + 1
                    partFailures[interruptedPart] = failures
                    deferredPartIndices += interruptedPart
                    log(
                        "Part ${interruptedPart.toString().padStart(5, '0')} marked for deferred handling, " +
                            "continuing with later parts first (failed $failures/$SAME_PART_TRANSFER_ATTEMPTS)",
                    )
                    if (failures >= SAME_PART_TRANSFER_ATTEMPTS) throw error
                } else {
                    transportFailures += 1
                }
                reconnects += 1
                if (transportFailures >= SAME_PART_TRANSFER_ATTEMPTS || reconnects >= MAX_FILE_TRANSFER_RECONNECTS) {
                    throw error
                }
                log("USB ADB transfer interrupted, closing failed session and re-establishing ADB transport")
                runCatching { client.close() }
                client = connectTarget(false)
                log("ADB transport re-handshaked, continuing unfinished parts")
                resumeRemoteParts = true
            }
        }
    }

    /** Resolve the same recognized library name inside the selected package on the USB target. */
    private suspend fun resolveTargetKsudPath(
        client: UsbAdbClient,
        recognizedPath: String,
        managerPackage: String,
    ): String {
        val packagePaths = client.shell("pm path ${shellQuote(managerPackage)}")
        if (packagePaths.exitCode != 0) {
            throw IOException("Target device does not have selected manager $managerPackage installed: ${packagePaths.output.trim()}")
        }
        val apkPath = packagePaths.output.lineSequence()
            .map(String::trim)
            .firstOrNull { it.startsWith("package:") && it.endsWith(".apk") }
            ?.removePrefix("package:")
            ?: throw IOException("Cannot read APK path of selected manager $managerPackage on target device")
        val appDirectory = apkPath.substringBeforeLast('/', "")
        val appDirectoryParts = appDirectory.removePrefix("/data/app/").split('/')
        if (!appDirectory.startsWith("/data/app/") || appDirectoryParts.size != 2) {
            throw IOException("Target device APK is not in a supported /data/app/<install dir>/<package dir> path: $apkPath")
        }
        if (appDirectoryParts.last().contains("android", ignoreCase = true)) {
            throw IOException("Target device manager package directory contains android: ${appDirectoryParts.last()}")
        }
        val libraryName = recognizedPath.substringAfterLast('/')
        val targetPath = "$appDirectory/lib/arm64/$libraryName"
        val probe = client.shell(
            "test -x ${shellQuote(targetPath)} && ${shellQuote(targetPath)} late-load --help 2>&1",
        )
        val expectedHelp = listOf("late-load", "--kmi", "--allow-shell", "--package-name")
        if (probe.exitCode != 0 || expectedHelp.any { it !in probe.output }) {
            throw IOException(
                "Target device has no compatible ksud for selected manager $managerPackage: $targetPath",
            )
        }
        return targetPath
    }

    fun reset() {
        state = VivoWiredProgress(successGeneration = state.successGeneration)
        publish(state)
    }

    fun clearLogs() {
        state = state.copy(logs = emptyList())
        publish(state)
    }

    private suspend fun waitForBootCompleted(initialClient: UsbAdbClient): UsbAdbClient {
        var client = initialClient
        var transportRebuilt = false
        var bootValueLogged = false
        var lastShellError: IOException? = null
        repeat(BOOT_WAIT_ATTEMPTS) {
            val result = try {
                client.shell("getprop sys.boot_completed")
            } catch (error: UsbAdbClient.ServiceRejectedException) {
                lastShellError = error
                if (transportRebuilt) {
                    throw IOException("ADB handshake done, but Shell service still rejects the request (A_CLSE)", error)
                }
                log("ADB handshake done, but current transport rejects Shell; rebuilding ADB transport")
                client.close()
                client = connectTarget(true)
                transportRebuilt = true
                log("New ADB transport established, continuing to read boot status")
                return@repeat
            } catch (error: UsbAdbClient.TransportException) {
                lastShellError = error
                if (transportRebuilt) {
                    throw IOException("ADB transport disconnected again during boot check", error)
                }
                log("ADB transport disconnected; rebuilding ADB transport and continuing to read boot status")
                client.close()
                client = connectTarget(true)
                transportRebuilt = true
                return@repeat
            } catch (error: IOException) {
                lastShellError = error
                throw error
            }
            val bootValue = result.output.trim()
            if (bootValue == "1") return client
            if (!bootValueLogged) {
                log("sys.boot_completed=$bootValue, device still booting")
                bootValueLogged = true
            }
            delay(BOOT_WAIT_INTERVAL_MS)
        }
        val detail = lastShellError?.message?.takeIf(String::isNotBlank)?.let { ": $it" }.orEmpty()
        throw IOException("Timed out waiting for target device to boot$detail")
    }

    private suspend fun collectTargetProfile(client: UsbAdbClient): DeviceProfile {
        val properties = parseGetProp(shellWithRetry(client, "getprop", "Device properties").output)
        fun first(vararg names: String): String = names.firstNotNullOfOrNull { name ->
            properties[name]?.trim()?.takeIf(String::isNotBlank)
        }.orEmpty()

        val model = first(
            "ro.vivo.market.name",
            "ro.vivo.product.model",
            "ro.product.marketname",
            "ro.product.model",
            "ro.product.vendor.model",
        )
        val brand = DeviceBrandResolver.resolve(properties, modelName = model)
        if (!brand.reliable) log("Target brand cannot be confirmed: ${brand.reason}; skipping success report")
        val system = first(
            "ro.build.version.bbk",
            "ro.vivo.os.build.display.id",
            "ro.vivo.rom.version",
            "ro.vivo.os.version",
            "ro.build.version.incremental",
            "ro.build.display.id",
        )
        val kernel = shellWithRetry(client, "uname -r", "Kernel info").output.trim()
        if (brand.brandName.isBlank() || model.isBlank() || system.isBlank() || kernel.isBlank()) {
            throw IOException("Target device info read incomplete")
        }
        return DeviceProfile(brand.brandName, model, system, kernel, brandReliable = brand.reliable)
    }

    private suspend fun shellWithRetry(
        client: UsbAdbClient,
        command: String,
        description: String,
    ): UsbAdbClient.CommandResult {
        var lastError: IOException? = null
        repeat(SHELL_RETRY_ATTEMPTS) { attempt ->
            try {
                return client.shell(command)
            } catch (error: IOException) {
                lastError = error
                if (attempt == 0) {
                    log("Target device ADB Shell not ready yet, waiting for ${description} service")
                }
                delay(SHELL_RETRY_INTERVAL_MS)
            }
        }
        val detail = lastError?.message?.takeIf(String::isNotBlank)?.let { ": $it" }.orEmpty()
        throw IOException("ADB Shell service not ready$detail")
    }

    private fun parseGetProp(output: String): Map<String, String> = buildMap {
        output.lineSequence().forEach { line ->
            val match = GETPROP_LINE.matchEntire(line.trim()) ?: return@forEach
            put(match.groupValues[1], match.groupValues[2])
        }
    }

    private fun requireVivo(profile: DeviceProfile) {
        val identity = "${profile.brandName} ${profile.modelName}".lowercase()
        if (VIVO_IDENTITIES.none(identity::contains)) {
            throw IOException("This entry only supports vivo/iQOO target devices")
        }
    }

    private fun validateCommand(command: String, local: Boolean = false) {
        if (command.isBlank() || command.toByteArray().size > MAX_COMMAND_BYTES ||
            command.indexOf('\u0000') >= 0 || FORBIDDEN_COMMAND_PATTERN.containsMatchIn(command)
        ) {
            throw IOException(if (local) "Invalid local escalation command" else "Invalid bundled escalation command")
        }
    }


    private fun runtimeBundledCommand(payload: BundledPayload): String {
        val command = payload.command
            .replace("<payload>", REMOTE_PAYLOAD)
            .replace("/data/local/tmp/preload.so", REMOTE_PAYLOAD)
            .replace("/data/local/tmp/mi_mt6895_43499", REMOTE_PAYLOAD)
            .replace("<su>", "/system/bin/id")
        return if (command.contains("<") || command.contains(">")) {
            "LD_PRELOAD=$REMOTE_PAYLOAD /system/bin/id"
        } else {
            command
        }
    }

    private fun copyActivationScript(): File {
        val target = File.createTempFile("yhroot-kernelsu-", ".sh", appContext.cacheDir)
        return try {
            appContext.assets.open(ACTIVATION_SCRIPT_ASSET).use { input ->
                FileOutputStream(target).use { output ->
                    input.copyTo(output)
                    output.fd.sync()
                }
            }
            target
        } catch (error: Throwable) {
            target.delete()
            throw error
        }
    }

    private fun copyBundledPayload(source: File): File {
        val target = File.createTempFile("yhroot-wired-bundled-", ".bin", appContext.cacheDir)
        return try {
            source.inputStream().use { input ->
                FileOutputStream(target).use { output ->
                    input.copyTo(output)
                    output.fd.sync()
                }
            }
            target
        } catch (error: Throwable) {
            target.delete()
            throw error
        }
    }

    private fun copyLocalPayload(uri: Uri): File {
        val target = File.createTempFile("yhroot-wired-local-", ".bin", appContext.cacheDir)
        return try {
            val input = appContext.contentResolver.openInputStream(uri)
                ?: throw IOException("Local escalation file cannot be read")
            var total = 0L
            input.use { source ->
                FileOutputStream(target).use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val count = source.read(buffer)
                        if (count < 0) break
                        if (count == 0) continue
                        total += count
                        if (total > MAX_RESOURCE_BYTES) {
                            throw IOException("Local escalation file exceeds size limit")
                        }
                        output.write(buffer, 0, count)
                    }
                    output.fd.sync()
                }
            }
            if (total == 0L) throw IOException("Local escalation file is empty")
            target
        } catch (error: Throwable) {
            target.delete()
            throw error
        }
    }

    private fun update(stage: VivoWiredStage, status: String) {
        state = state.copy(
            stage = stage,
            running = true,
            status = status,
            transferProgress = null,
            success = false,
            successProfile = null,
        )
        publish(state)
    }

    private fun publishTransferProgress(transferredBytes: Long, totalBytes: Long) {
        if (totalBytes <= 0L) return
        val percent = ((transferredBytes.coerceIn(0L, totalBytes) * 100L) / totalBytes)
            .toInt()
            .coerceIn(0, 100)
        if (state.transferProgress == percent) return
        state = state.copy(
            transferProgress = percent,
            status = when (state.stage) {
                VivoWiredStage.ActivatingJailbreak -> "Transferring $activationLabel activation script ($percent%)"
                else -> "Transferring escalation file ($percent%)"
            },
        )
        publish(state)
    }

    private fun setTarget(profile: DeviceProfile) {
        state = state.copy(target = "${profile.brandName} ${profile.modelName} · ${profile.systemVersion}")
        publish(state)
    }

    private fun log(message: String) {
        val added = message.lineSequence().filter(String::isNotBlank).map { "[Wired escalation] $it" }.toList()
        state = state.copy(logs = (state.logs + added).takeLast(MAX_LOG_LINES))
        publish(state)
    }

    override fun close() = Unit

    private fun shellQuote(value: String): String = "'${value.replace("'", "'\\''")}'"

    private companion object {
        val GETPROP_LINE = Regex("^\\[([^]]+)]\\s*:\\s*\\[(.*)]$")
        val VIVO_IDENTITIES = listOf("vivo", "iqoo", "bbk")
        val ROOT_UID_PATTERN = Regex("(?:^|\\s)uid=0(?:\\(root\\))?(?:\\s|\\z)")
        val FORBIDDEN_COMMAND_PATTERN = Regex("[;\\r\\n&]|\\|\\|")
        const val MAX_COMMAND_BYTES = 1024
        const val MAX_RESOURCE_BYTES = 512L * 1024L * 1024L
        const val MAX_LOG_LINES = 1_500
        const val BOOT_WAIT_ATTEMPTS = 90
        const val BOOT_WAIT_INTERVAL_MS = 2_000L
        const val SHELL_RETRY_ATTEMPTS = 30
        const val SHELL_RETRY_INTERVAL_MS = 1_000L
        const val SAME_PART_TRANSFER_ATTEMPTS = 12
        const val MAX_FILE_TRANSFER_RECONNECTS = 64
        const val REBOOT_DISCONNECT_GRACE_MS = 3_000L
        const val POST_BOOT_COMMAND_DELAY_MS = 5_000L
        const val REMOTE_PAYLOAD = "/data/local/tmp/preload.so"
        const val LOCAL_PAYLOAD_SU_PATH = "/data/local/tmp/su"
        const val ACTIVATION_SCRIPT_ASSET = "yhroot_ksu_activate.sh"
        const val ACTIVATION_SCRIPT_DESTINATION = "/data/local/tmp/yhroot_ksu_activate.sh"
        const val ACTIVATION_SCRIPT_MODE = 0x81C0
    }
}
