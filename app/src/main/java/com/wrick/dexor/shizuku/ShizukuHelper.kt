package com.wrick.dexor.shizuku

import android.content.pm.PackageManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import rikka.shizuku.Shizuku
import java.io.BufferedReader
import java.io.InputStreamReader

object ShizukuHelper {

    fun isShizukuAvailable(): Boolean {
        return try {
            Shizuku.pingBinder()
        } catch (_: Exception) {
            false
        }
    }

    fun hasPermission(): Boolean {
        return try {
            if (!isShizukuAvailable()) return false
            Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
        } catch (_: Exception) {
            false
        }
    }

    fun requestPermission() {
        try {
            if (isShizukuAvailable()) {
                Shizuku.requestPermission(0)
            }
        } catch (e: Exception) {
            e.printStackTrace()
        }
    }

    private val newProcessMethod by lazy {
        Shizuku::class.java.getDeclaredMethod(
            "newProcess",
            Array<String>::class.java,
            Array<String>::class.java,
            String::class.java
        ).apply { isAccessible = true }
    }

    private fun startProcess(args: Array<String>): Process {
        return newProcessMethod.invoke(null, args, null, null) as Process
    }

    /**
     * Executes an argument array directly via Shizuku without spawning an extra `sh -c` shell.
     * Drains stdout and stderr concurrently to prevent pipe-buffer deadlocks and cleans up on cancellation.
     */
    suspend fun execArgs(vararg args: String): Result<String> = withContext(Dispatchers.IO) {
        var process: Process? = null
        try {
            if (!isShizukuAvailable()) {
                return@withContext Result.failure(IllegalStateException("Shizuku not running"))
            }
            if (!hasPermission()) {
                return@withContext Result.failure(SecurityException("Shizuku permission not granted"))
            }

            val proc = startProcess(arrayOf(*args))
            process = proc

            coroutineScope {
                val stderrDeferred = async {
                    BufferedReader(InputStreamReader(proc.errorStream)).use { it.readText() }
                }
                val stdout = BufferedReader(InputStreamReader(proc.inputStream)).use { reader ->
                    val sb = StringBuilder()
                    var line: String?
                    while (reader.readLine().also { line = it } != null) {
                        ensureActive()
                        sb.append(line).append('\n')
                    }
                    sb.toString()
                }
                val stderr = stderrDeferred.await()
                val exitCode = proc.waitFor()

                if (exitCode == 0) {
                    Result.success(stdout)
                } else {
                    val detail = stderr.ifBlank { stdout }.trim().ifEmpty { "Exit $exitCode" }
                    Result.failure(Exception("Exit $exitCode: $detail"))
                }
            }
        } catch (e: java.lang.reflect.InvocationTargetException) {
            val cause = e.cause ?: e
            Result.failure(cause)
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            process?.destroy()
        }
    }

    /**
     * Executes a shell command via `sh -c`. Prefer [execArgs] when shell features (pipes) are not needed.
     */
    suspend fun exec(command: String): Result<String> = execArgs("sh", "-c", command)

    /**
     * Streams stdout line-by-line directly from the process without buffering megabytes of text in memory.
     */
    suspend fun execLines(
        vararg args: String,
        onLine: (String) -> Unit
    ): Result<Unit> = withContext(Dispatchers.IO) {
        var process: Process? = null
        try {
            if (!isShizukuAvailable()) {
                return@withContext Result.failure(IllegalStateException("Shizuku not running"))
            }
            if (!hasPermission()) {
                return@withContext Result.failure(SecurityException("Shizuku permission not granted"))
            }

            val proc = startProcess(arrayOf(*args))
            process = proc

            coroutineScope {
                val stderrDeferred = async {
                    BufferedReader(InputStreamReader(proc.errorStream)).use { it.readText() }
                }
                BufferedReader(InputStreamReader(proc.inputStream), 16 * 1024).use { reader ->
                    var line: String?
                    while (reader.readLine().also { line = it } != null) {
                        ensureActive()
                        onLine(line!!)
                    }
                }
                val stderr = stderrDeferred.await()
                val exitCode = proc.waitFor()

                if (exitCode == 0) {
                    Result.success(Unit)
                } else {
                    Result.failure(Exception("Exit $exitCode: ${stderr.trim()}"))
                }
            }
        } catch (e: java.lang.reflect.InvocationTargetException) {
            Result.failure(e.cause ?: e)
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            process?.destroy()
        }
    }

    /** Convenience: returns stdout or empty string on any failure */
    suspend fun execOrEmpty(command: String): String {
        return exec(command).getOrDefault("")
    }
}
