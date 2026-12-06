package roro.stellar.yuehong.uhidroot

import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.StandardCopyOption.REPLACE_EXISTING
import java.security.MessageDigest
import java.util.UUID
import org.json.JSONObject

/** Private, disposable cache. A failed replacement must never reveal the previous result. */
internal class UhidRootPreparedCache(root: File) {
    data class Attempt internal constructor(val runtime: UhidRootRuntime, val id: String)

    private companion object {
        const val VERSION = 2
        const val MAX_BYTES = 2 * 1024 * 1024
        val lock = Any()
        // Shared by workbench instances in this process, including a cancelled/recreated screen.
        val pending = mutableMapOf<File, String>()
    }

    private val directory = File(root, "v$VERSION").absoluteFile // Never import old loose JSON/sidecars.

    private fun slot(runtime: UhidRootRuntime): File {
        val identity = listOf(runtime.kernelRelease, runtime.arch, runtime.pageSize).joinToString("|")
        val hash = MessageDigest.getInstance("SHA-256").digest(identity.toByteArray(Charsets.UTF_8))
        return File(directory, hash.joinToString("") { "%02x".format(it) } + ".json")
    }

    fun begin(runtime: UhidRootRuntime): Attempt = synchronized(lock) {
        val file = slot(runtime)
        val attempt = Attempt(runtime, UUID.randomUUID().toString())
        pending[file] = attempt.id
        // Revoke before any input/OTA work. On I/O failure don't parse; this process stays blocked.
        check(!file.isDirectory) { "Cache location is not a file" }
        Files.deleteIfExists(file.toPath())
        attempt
    }

    private fun checkMeta(meta: JSONObject, runtime: UhidRootRuntime) {
        require(meta.opt("schema") == 2 && meta.opt("release") == runtime.kernelRelease &&
            meta.getJSONArray("problems").length() == 0) { "Calibration metadata unavailable or does not belong to the current result" }
    }

    fun publish(attempt: Attempt, profile: String, metadata: String?) {
        require(profile.isNotBlank() && !metadata.isNullOrBlank()) { "Missing profile or metadata, not saved" }
        val meta = JSONObject(metadata)
        checkMeta(meta, attempt.runtime)
        val bytes = JSONObject().put("version", VERSION).put("id", attempt.id)
            .put("profile", profile).put("metadata", meta).toString().toByteArray(Charsets.UTF_8)
        require(bytes.size in 1..MAX_BYTES) { "Invalid cache record size" }
        synchronized(lock) {
            val file = slot(attempt.runtime)
            check(pending[file] == attempt.id) { "Parse result has expired, not saved" }
            Files.createDirectories(directory.toPath())
            val tmp = File.createTempFile(".pending-", ".tmp", directory)
            try {
                FileOutputStream(tmp).use { out -> out.write(bytes); out.fd.sync() }
                // Same directory/filesystem. If atomic publication isn't supported, fail closed.
                Files.move(tmp.toPath(), file.toPath(), ATOMIC_MOVE, REPLACE_EXISTING)
                pending.remove(file)
            } finally {
                tmp.delete() // A leftover temporary file is never a readable cache entry.
            }
        }
    }

    fun read(runtime: UhidRootRuntime, selected: Attempt? = null): String? = synchronized(lock) {
        val file = slot(runtime)
        if (file in pending || !file.isFile) return@synchronized null
        require(file.length() in 1..MAX_BYTES.toLong()) { "Invalid cache record size" }
        val record = JSONObject(file.readText(Charsets.UTF_8))
        require(record.opt("version") == VERSION) { "Cache validation version mismatch" }
        val id = record.opt("id") as? String
        require(!id.isNullOrBlank()) { "Cache is missing the parse batch" }
        if (selected != null && (selected.runtime != runtime || selected.id != id)) return@synchronized null
        checkMeta(record.getJSONObject("metadata"), runtime)
        (record.get("profile") as? String)?.takeIf { it.isNotBlank() }
            ?: throw IllegalArgumentException("Cache is missing the profile body")
    }
}
