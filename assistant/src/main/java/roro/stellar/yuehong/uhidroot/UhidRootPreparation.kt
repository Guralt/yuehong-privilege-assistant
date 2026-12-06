package roro.stellar.yuehong.uhidroot

import android.content.Context
import android.net.Uri
import java.io.File
import java.io.IOException
import java.net.URI
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONObject
import com.ghostlock.app.data.ota.OtaPayloadExtractor
import roro.stellar.yuehong.uhidroot.calib.WacomCalib

/** Boot/OTA preparation only: never starts a process or reports an activation result. */
class UhidRootPreparation(context: Context) {
    private val appContext = context.applicationContext
    private val calibrator = UhidRootCalibrator(appContext)
    private val cache = UhidRootPreparedCache(File(appContext.filesDir, "uhidroot_prepared_profiles"))
    @Volatile private var localBoot: UhidRootPreparedCache.Attempt? = null

    data class PreparedProfile(
        val json: String,
        val source: String,
        val release: String,
        /** True when the matched profile belongs to the aapplle precompiled-tool library. */
        val upstreamTool: Boolean = false,
    )

    fun parseLocalBoot(uri: Uri, runtime: UhidRootRuntime, onLog: (String) -> Unit): PreparedProfile {
        localBoot = null
        val attempt = cache.begin(runtime)
        val progress: (String) -> Unit = { line -> onLog("[UHIDRoot] $line\n") }
        val outcome = calibrator.run(uri, calibrationTemplateFor(runtime.kernelRelease), progress) { release ->
            builtinFor(release)?.json ?: calibrationTemplateFor(release)
        }
        return finishCalibration(outcome, "Local boot", runtime, attempt, onLog).also { localBoot = attempt }
    }

    suspend fun prepareForRun(
        otaUrl: String,
        runtime: UhidRootRuntime,
        onLog: (String) -> Unit,
    ): PreparedProfile = withContext(Dispatchers.IO) {
        currentCoroutineContext().ensureActive()
        require(runtime.kernelRelease.isNotBlank()) { "Cannot read the current full kernel version" }
        val builtin = builtinFor(runtime.kernelRelease)?.let { candidate ->
            runCatching { checked(candidate, runtime) }
                .onFailure { onLog("[UHIDRoot] Ignoring invalid bundled profile: ${it.message}\n") }
                .getOrNull()
        }
        // Like GhostKey, a valid exact built-in profile wins over user inputs.
        val local = if (builtin == null) localBoot?.let { selected ->
            check(selected.runtime == runtime) { "The parsed local boot does not match the current device state; please parse it again" }
            readCache(runtime, onLog, selected)
        } else null
        val cached = if (builtin == null && local == null && otaUrl.isBlank()) readCache(runtime, onLog) else null
        when (UhidRootSourcePolicy.choose(builtin != null, local != null, otaUrl, cached != null)) {
            UhidRootSourcePolicy.Source.BUILTIN -> builtin!!
            UhidRootSourcePolicy.Source.LOCAL_BOOT -> local!!
            UhidRootSourcePolicy.Source.CACHE -> cached!!
            UhidRootSourcePolicy.Source.MANUAL_OTA -> fromOta(otaUrl.trim(), "Manual OTA", runtime, cache.begin(runtime), onLog)
            null -> {
                onLog("[UHIDRoot] No exact profile, local boot, manual OTA, or cache available.\n")
                throw IOException("No UHIDRoot profile source available")
            }
        }
    }

    private suspend fun fromOta(
        url: String,
        source: String,
        runtime: UhidRootRuntime,
        attempt: UhidRootPreparedCache.Attempt,
        onLog: (String) -> Unit,
    ): PreparedProfile {
        val uri = runCatching { URI(url) }.getOrElse { throw IOException("Invalid OTA link format", it) }
        require(uri.scheme in setOf("http", "https") && !uri.host.isNullOrBlank()) { "OTA link must be an HTTP/HTTPS URL" }
        val work = File.createTempFile("uhidroot-ota-", ".work", appContext.cacheDir)
        check(work.delete() && work.mkdir()) { "Failed to create OTA temporary directory" }
        try {
            val coroutine = currentCoroutineContext()
            val progress: (String) -> Unit = { line ->
                coroutine.ensureActive()
                onLog("[UHIDRoot] $line\n")
            }
            onLog("[UHIDRoot] Extracting boot from $source (${uri.host})...\n")
            val boot = OtaPayloadExtractor.extractPartitions(url, work, progress).bootFile
            coroutine.ensureActive()
            val outcome = calibrator.run(boot, calibrationTemplateFor(runtime.kernelRelease), progress) { release ->
                builtinFor(release)?.json ?: calibrationTemplateFor(release)
            }
            coroutine.ensureActive()
            return finishCalibration(outcome, source, runtime, attempt) { message ->
                coroutine.ensureActive()
                onLog(message)
            }
        } finally {
            // Only the unique directory created above is owned by this preparation.
            work.deleteRecursively()
        }
    }

    private fun finishCalibration(
        outcome: UhidRootCalibrator.Outcome,
        source: String,
        runtime: UhidRootRuntime,
        attempt: UhidRootPreparedCache.Attempt,
        onLog: (String) -> Unit,
    ): PreparedProfile {
        check(outcome.ok && !outcome.json.isNullOrBlank()) {
            outcome.problems.joinToString(";").ifBlank { "boot cannot produce a complete profile" }
        }
        val prepared = checked(PreparedProfile(outcome.json!!, source, outcome.release), runtime)
        onLog("[UHIDRoot] Static image check complete, saving; this does not mean success on a real device.\n")
        cache.publish(attempt, prepared.json, outcome.meta)
        return prepared
    }

    private fun checked(profile: PreparedProfile, runtime: UhidRootRuntime): PreparedProfile {
        val validation = UhidRootConfigValidator.validateProfile(profile.json, runtime)
        check(validation.ready) { validation.errors.joinToString(";") }
        val layoutErrors = WacomCalib.validate(profile.json, udpSpray = profile.upstreamTool)
        check(layoutErrors.isEmpty()) { layoutErrors.joinToString(";") }
        return profile
    }

    private fun readCache(
        runtime: UhidRootRuntime,
        onLog: (String) -> Unit,
        selected: UhidRootPreparedCache.Attempt? = null,
    ): PreparedProfile? = try {
        cache.read(runtime, selected)?.let { json ->
            checked(PreparedProfile(json, if (selected == null) "Parsed cache" else "Local boot", runtime.kernelRelease), runtime)
        }
    } catch (error: Exception) {
        onLog("[UHIDRoot] Ignoring invalid profile cache: ${error.message}\n")
        null
    }

    private fun builtinFor(release: String): PreparedProfile? {
        for (assetPath in profileAssetPaths()) {
            val text = appContext.assets.open(assetPath).bufferedReader().use { it.readText() }
            val identity = runCatching { JSONObject(text).optString("release") }.getOrNull()
            if (identity == release) {
                val upstream = assetPath.startsWith("uhidroot_profiles/aapplle/")
                return PreparedProfile(text, "Bundled exact profile", release, upstreamTool = upstream)
            }
        }
        return null
    }

    /** Includes the aapplle profile library while ignoring its JSON index metadata. */
    private fun profileAssetPaths(): List<String> {
        val root = "uhidroot_profiles"
        return appContext.assets.list(root).orEmpty().sorted().flatMap { name ->
            val path = "$root/$name"
            when {
                name == "template.json" || name == "index.json" -> emptyList()
                name.endsWith(".json") -> listOf(path)
                else -> appContext.assets.list(path).orEmpty().sorted()
                    .filter { it.endsWith(".json") && it != "index.json" }
                    .map { "$path/$it" }
            }
        }
    }

    /**
     * Calibration seed only: an exact-release asset wins; otherwise the generic template supplies
     * schema/defaults. WacomCalib rejects target-kernel fields that cannot be derived from BTF.
     */
    private fun calibrationTemplateFor(release: String): String = builtinFor(release)?.json
        ?: appContext.assets.open("uhidroot_profiles/template.json").bufferedReader().use { it.readText() }
}
