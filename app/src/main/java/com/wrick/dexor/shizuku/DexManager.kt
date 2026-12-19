package com.wrick.dexor.shizuku

import com.wrick.dexor.model.COMPILE_MODES
import com.wrick.dexor.model.CompileModeId
import com.wrick.dexor.model.DexReason
import com.wrick.dexor.model.DexStatus
import com.wrick.dexor.model.PackageName

object DexManager {
    data class DexoptState(val status: DexStatus, val reason: DexReason)

    private val VALID_PACKAGE_REGEX = Regex("^[a-zA-Z0-9_.]+$")
    private val ALLOWED_MODES = COMPILE_MODES.mapTo(HashSet()) { it.id }

    private fun parseDexoptLine(line: String): DexoptState? {
        val statusIdx = line.indexOf("[status=")
        if (statusIdx == -1) return null
        val statusEnd = line.indexOf(']', statusIdx + 8)
        if (statusEnd == -1) return null

        val status = DexStatus(line.substring(statusIdx + 8, statusEnd).trim())
        val reasonIdx = line.indexOf("[reason=")
        val reason = if (reasonIdx != -1) {
            val reasonEnd = line.indexOf(']', reasonIdx + 8)
            if (reasonEnd != -1) DexReason(line.substring(reasonIdx + 8, reasonEnd).trim()) else DexReason.Unknown
        } else {
            DexReason.Unknown
        }
        return DexoptState(status, reason)
    }

    /**
     * Stream and parse all package dexopt states directly from `dumpsys package dexopt`
     * without buffering megabytes of output in memory or allocating regexes.
     */
    suspend fun getAllDexoptStates(): Map<PackageName, DexoptState> {
        val map = HashMap<PackageName, DexoptState>(512)
        var currentPackage: PackageName? = null

        val result = ShizukuHelper.execLines("dumpsys", "package", "dexopt") { rawLine ->
            if (rawLine.isEmpty()) return@execLines
            val trimmed = rawLine.trim()
            if (trimmed.startsWith("[") && trimmed.endsWith("]") && trimmed.length > 2) {
                val pkgCandidate = trimmed.substring(1, trimmed.length - 1).trim()
                if (pkgCandidate.contains('.')) {
                    currentPackage = PackageName(pkgCandidate)
                }
            } else {
                val pkg = currentPackage
                if (pkg != null && trimmed.contains("[status=")) {
                    val state = parseDexoptLine(trimmed)
                    if (state != null) {
                        map[pkg] = state
                    }
                }
            }
        }

        return if (result.isSuccess || map.isNotEmpty()) map else emptyMap()
    }

    /**
     * Pull Status and Reason for a single package using targeted pipe.
     * Validates packageName before invoking shell pipeline.
     */
    suspend fun getDexoptState(packageName: PackageName): DexoptState? {
        if (!VALID_PACKAGE_REGEX.matches(packageName.value)) return null
        val command = "dumpsys package dexopt | grep -F -A 2 '[${packageName.value}]'"
        val output = ShizukuHelper.execOrEmpty(command)
        if (output.isBlank()) return null
        return parseDexoptLine(output)
    }

    /**
     * Execute compilation directly via `cmd package compile -m <mode> -f <packageName>`.
     * Supported modes: verify, space, speed, everything.
     */
    suspend fun compilePackage(packageName: PackageName, mode: CompileModeId): Result<String> {
        if (!VALID_PACKAGE_REGEX.matches(packageName.value)) {
            return Result.failure(IllegalArgumentException("Invalid package name: $packageName"))
        }
        if (mode !in ALLOWED_MODES) {
            return Result.failure(IllegalArgumentException("Unsupported compilation mode: $mode"))
        }
        return ShizukuHelper.execArgs("cmd", "package", "compile", "-m", mode.value, "-f", packageName.value)
    }
}
