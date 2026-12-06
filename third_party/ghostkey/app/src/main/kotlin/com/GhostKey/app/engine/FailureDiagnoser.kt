package com.GhostKey.app.engine

/**
 * 终端失败归因器（v1.1.1 增量，仍在 1.1.0 包内）。
 *
 * 输入：本次提权运行的终端日志行（原样，含 `[stage] error: ...`）。
 * 输出：命中的 [Diagnosis]（可能为 null → 通用回退），纯函数、无 Android 依赖，可单测。
 *
 * 规则来源：逐条核对 app/src/main/cpp 目录下各 C 源文件中 fprintf 的错误串，
 * 每条规则 = (限定阶段, 关键字正则) → 诊断（标题 / 按概率排序的原因 / 建议动作）。
 */
object FailureDiagnoser {

    /** 一条失败诊断。 */
    data class Diagnosis(
        /** 失败阶段标签（calib_a/calib_b/inject/verify/ksu），未知为 null */
        val stage: String?,
        /** 诊断标题（一句话结论） */
        val title: String,
        /** 可能原因（按概率从高到低） */
        val causes: List<String>,
        /** 建议动作（用户可执行的步骤） */
        val suggestions: List<String>,
    )

    private class Rule(
        /** 仅当出现该阶段标签的错误行才匹配；null = 不限阶段 */
        val stage: String?,
        val keyword: Regex,
        val build: () -> Diagnosis,
    )

    private val RULES = listOf(
        Rule("calib_a", Regex("no plausible slide candidate|no k_itimer records found")) {
            Diagnosis(
                stage = "calib_a",
                title = "Failed to resolve KASLR slide: no trustworthy kernel base address among the candidate addresses",
                causes = listOf(
                    "Kernel just finished an OTA / just rebooted, so the runtime layout does not match the profile assumptions",
                    "Imported profile does not match the current kernel version (boot.img version mismatch)",
                    "Abnormal device background load, k_itimer sampling was polluted",
                    "tracefs sampling window captured no k_itimer records (blocked by SELinux / insufficient Shizuku permission / background load too low)",
                ),
                suggestions = listOf(
                    "Reboot the device and retry once",
                    "Confirm the profile matches the current kernel version (the kernel version on the device info bar)",
                    "If it keeps failing, save the run log for troubleshooting",
                ),
            )
        },
        Rule("calib_a", Regex("no k_itimer records found")) {
            Diagnosis(
                stage = "calib_a",
                title = "Failed to resolve KASLR slide: the multi-size probe captured no k_itimer allocation records",
                causes = listOf(
                    "tracefs kmem_cache_alloc events were not enabled (blocked by SELinux, or Shizuku authorization / mount abnormal)",
                    "This device's k_itimer struct size is not in the candidate set {0x108,0x100,0x110,0x118}; no size matched any record",
                    "System load inside the sampling window was too low, so timer call sites were not triggered enough",
                ),
                suggestions = listOf(
                    "Confirm Shizuku is authorized and tracefs is writable (Settings → Developer options)",
                    "Reboot the device and retry, so sampling completes within a single boot",
                    "If it still fails, save the run log (including the [calib_a] and arm_kmem_cache_alloc lines) for troubleshooting",
                ),
            )
        },
        Rule("calib_a", Regex("tracefs not writable|cannot attach|trace_pipe_raw|cannot read")) {
            Diagnosis(
                stage = "calib_a",
                title = "tracefs unavailable: kernel tracing events failed to mount/read",
                causes = listOf(
                    "SELinux policy blocked tracefs writes",
                    "Shizuku authorization abnormal (not started, or permission was revoked)",
                    "Some ROMs strip the tracefs nodes",
                ),
                suggestions = listOf(
                    "Confirm Shizuku is running and this app has been authorized",
                    "Check whether USB debugging (wireless debugging) is available in Developer options",
                    "Restart Shizuku and retry; if it still fails, save the log for troubleshooting",
                ),
            )
        },
        Rule("calib_b", Regex("no matching k_itimer records|slide may be wrong")) {
            Diagnosis(
                stage = "calib_b",
                title = "Failed to resolve page offset: the base address from calibration A does not match reality",
                causes = listOf(
                    "Calibration A's KASLR slide is inaccurate (upstream error, fix calibration A first)",
                    "Kernel memory layout changed between the two calibrations",
                ),
                suggestions = listOf(
                    "Reboot the device so both calibrations complete within the same boot state",
                    "Re-run the full pipeline (do not skip calibration steps individually)",
                ),
            )
        },
        Rule("calib_b", Regex("insufficient samples|no candidate base hits")) {
            Diagnosis(
                stage = "calib_b",
                title = "Insufficient samples: too few trigger samples to resolve the page offset",
                causes = listOf(
                    "System background load too low, so timer call sites were not triggered enough",
                    "Device just cold-booted, runtime services are not up yet",
                ),
                suggestions = listOf(
                    "Put the device in a lightly used state (e.g. play music) and retry",
                    "Just run it once more; the sample count is usually fuller on the second run",
                ),
            )
        },
        Rule(null, Regex("previous round left native process")) {
            Diagnosis(
                stage = "inject",
                title = "Leftover process from the previous round: the leftover process is still pinning freed pages, continuing the injection would crash the kernel",
                causes = listOf(
                    "The previous escalation round did not finish its cleanup steps (force-quit midway / power loss)",
                ),
                suggestions = listOf(
                    "You must reboot the device before retrying (killing the leftover process does not fix it)",
                ),
            )
        },
        Rule("inject", Regex("rootd not ready in time")) {
            Diagnosis(
                stage = "inject",
                title = "Exploit triggered but root channel not established: rootd timed out before becoming ready",
                causes = listOf(
                    "The device kernel has a partially backported patch for this vulnerability, so the UAF window is unstable",
                    "System load caused race timing drift",
                ),
                suggestions = listOf(
                    "Reboot the device and retry 1–2 times",
                    "If it times out at the same spot every time, the kernel may already be patched; note the model and kernel version for feedback",
                ),
            )
        },
        Rule("inject", Regex("kernel offset table not loaded|profile")) {
            Diagnosis(
                stage = "inject",
                title = "Kernel offset table not loaded: injection is missing profile data",
                causes = listOf(
                    "No profile imported, or a damaged profile file was imported",
                    "Profile does not match the current kernel and was rejected by the engine",
                ),
                suggestions = listOf(
                    "Re-import a profile for the matching kernel version (extracted from boot.img)",
                ),
            )
        },
        Rule("task", Regex("leak failed")) {
            Diagnosis(
                stage = "inject",
                title = "Failed to leak task_struct address: no slab allocation record matching task_struct was found in the scan window",
                causes = listOf(
                    "task_struct cache size does not match BTF sizeof(task_struct): the cache is created by kmem_cache_create_usercopy(\"task_struct\", arch_task_struct_size, 0x40, ...), " +
                        "arch_task_struct_size is a runtime variable; vendors can append to it with android_arch_task_struct_size= (up to 0x400)",
                    "kmem_cache_alloc events were not enabled (tracefs not writable / rejected by SELinux)",
                    "fork landed on a CPU that was not scanned (scanned by actual core count, so this should not happen in theory)",
                ),
                suggestions = listOf(
                    "Update to a build after this fix and retry (size matching now uses a [sizeof, sizeof+0x400] window, compatible with vendor extensions)",
                    "In the log, [task] raw=0 means the events were not enabled; raw>0 but hits=0 means the size window is wrong — save the [task] sizes= line for troubleshooting",
                ),
            )
        },
        Rule("verify", Regex("verify failed")) {
            Diagnosis(
                stage = "verify",
                title = "Temporary root verification failed: after the privilege channel was established, the su check did not pass",
                causes = listOf(
                    "Incomplete credential rewrite during the injection phase (upstream race partially succeeded)",
                    "The verification child process was blocked by SELinux or system policy",
                ),
                suggestions = listOf(
                    "Reboot the device and retry the full pipeline",
                    "Check the SELinux status (Settings → Developer options); do not force it to Permissive",
                ),
            )
        },
        Rule("ksu", Regex("already live")) {
            Diagnosis(
                stage = "ksu",
                title = "KernelSU module already resident: the old module is still in memory, late-load was skipped",
                causes = listOf(
                    "The kernelsu module injected by the last escalation is still alive",
                ),
                suggestions = listOf(
                    "Reboot the device and run again so the manager can see the new takeover",
                    "If you only want root, no need to re-run — you are already in a temporary root state",
                ),
            )
        },
        Rule("ksu", Regex("no kernelsu|/proc/modules")) {
            Diagnosis(
                stage = "ksu",
                title = "KSU late-load failed: the module does not appear in /proc/modules",
                causes = listOf(
                    "The KernelSU manager / ksud version on the device is too old, KMI mismatch",
                    "Module load path is restricted by the kernel",
                ),
                suggestions = listOf(
                    "Update the KernelSU manager on the device to the latest version",
                    "Retry once; if it keeps failing, save the log and note the manager version",
                ),
            )
        },
        Rule("ksu", Regex("ksud not found")) {
            Diagnosis(
                stage = "ksu",
                title = "ksud not found: no KernelSU manager is installed on the device and the built-in fallback failed",
                causes = listOf(
                    "KernelSU manager not installed",
                    "Built-in fallback ksud is incompatible with the current architecture / KMI",
                ),
                suggestions = listOf(
                    "Install the official KernelSU manager first, then re-run the pipeline",
                ),
            )
        },
        Rule(null, Regex("Stellar Shizuku-compatible Binder not connected|Stellar manager authorization required|Stellar privilege service not connected|Shizuku not running|Shizuku.*permission")) {
            Diagnosis(
                stage = null,
                title = "Stellar's Shizuku-compatible Binder is not ready: GhostKey cannot start the execution pipeline",
                causes = listOf(
                    "The Stellar Binder shown on the wireless debugging card and the Shizuku-compatible Binder GhostKey needs are two separate connections",
                    "The Stellar shell service process is too old and has not re-sent the compatible Binder to the updated app",
                    "The assistant's own Stellar app authorization has not been completed",
                ),
                suggestions = listOf(
                    "If the wireless debugging card already shows Stellar as connected but GhostKey still reports this error, restart that service to refresh the compatible Binder",
                    "Confirm the privilege assistant itself has Stellar app authorization; this mode does not require installing Shizuku separately",
                ),
            )
        },
    )

    /**
     * 对一次运行的日志做失败归因。
     * 从最后往前扫（失败通常在结尾），命中第一条匹配规则即返回；查不到返回 null。
     */
    fun diagnose(logLines: List<String>): Diagnosis? {
        val errorLines = logLines.filter {
            it.contains("error", ignoreCase = true) || it.contains("failed", ignoreCase = true)
        }
        for (line in errorLines.asReversed()) {
            val stage = Regex("\\[([a-z_]+)]").find(line)?.groupValues?.get(1)
            for (rule in RULES) {
                if (rule.stage != null && rule.stage != stage) continue
                if (rule.keyword.containsMatchIn(line)) return rule.build()
            }
        }
        return null
    }

    /**
     * 查不到专用规则时的通用回退诊断。
     *
     * 对 exit=2（KASLR 偏移解算失败）做专项精细化：校准 A/B 已各有专用规则，
     * 走到这里说明 native 打出的失败串未被现有规则捕获（例如换了新的失败措辞、
     * 或失败发生在尚未覆盖的环节但退出码仍是 2）。此时给出更贴近 KASLR 的引导，
     * 而不是笼统的「竞态/环境异常」。其余退出码仍走通用文案。
     */
    fun fallback(exitCode: Int): Diagnosis {
        if (exitCode == 2) {
            return Diagnosis(
                stage = null,
                title = "Pipeline terminated (exit=2): failed to resolve the KASLR slide, and no known sub-pattern matched",
                causes = listOf(
                    "Calibration A could not derive a trustworthy kernel base address from k_itimer sampling (the most common failure point)",
                    "Current kernel layout does not match the selected profile (just OTA/rebooted, or the profile version does not match, causing wrong timer_link/cred_link offsets)",
                    "tracefs sampling was interrupted by an environment abnormality (blocked by SELinux / Shizuku authorization expired / abnormal system load)",
                    "Or this failure is a new variant not yet covered by the diagnoser (exit code 2 but no rule captured the log lines)",
                ),
                suggestions = listOf(
                    "Reboot the device and retry once — the KASLR slide differs on every boot, so re-running usually resolves it",
                    "Confirm you are running the latest build (1.1.4), and that the profile was extracted from this device's boot.img with release exactly matching the current kernel",
                    "Do not rely on retrying alone: save the full contents of the \"Run log\" page (especially lines containing [calib_a] / [calib_b]) to help locate the kernel adaptation issue",
                ),
            )
        }
        return Diagnosis(
            stage = null,
            title = "Pipeline terminated (exit=$exitCode): no known failure pattern matched",
            causes = listOf("A timing-sensitive race window was missed, or a transient environment abnormality occurred"),
            suggestions = listOf(
                "Do not rely on retrying alone: copy and save the full contents of the \"Run log\" page to help locate the kernel adaptation issue",
                "If it keeps failing, reboot the device and retry; if it still fails, save the run log for troubleshooting",
            ),
        )
    }

    /** 渲染为终端高亮块（每行一个字符串，由调用方 appendLog）。 */
    fun format(d: Diagnosis): List<String> = buildList {
        add("<d> Diagnosis: ${d.title}")
        d.causes.forEach { add("<d>   Likely causes: $it") }
        d.suggestions.forEach { add("<d>   Suggestions: $it") }
    }
}
