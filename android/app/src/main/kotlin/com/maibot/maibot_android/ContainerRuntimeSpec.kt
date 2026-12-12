package com.maibot.maibot_android

import android.system.Os
import java.io.File

internal object ContainerRuntimeSpec {
    const val GUEST_PATH =
        "/root/.local/bin:/root/MaiBot/.venv/bin:/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"

    val FAKE_PROC_ENTRIES: List<Pair<String, String>> = listOf(
        ".vmstat" to "/proc/vmstat",
        ".meminfo" to "/proc/meminfo",
        ".cpuinfo" to "/proc/cpuinfo",
        ".sysctl_entry_cap_last_cap" to "/proc/sys/kernel/cap_last_cap",
        ".sysctl_inotify_max_user_watches" to "/proc/sys/fs/inotify/max_user_watches"
    )

    data class ProcStatFields(
        val comm: String,
        val ppid: Int,
        val pgrp: Int,
        val session: Int,
        val utime: Long,
        val stime: Long
    )

    fun parseProcStat(statText: String): ProcStatFields? {
        val lParen = statText.indexOf('(')
        val rParen = statText.lastIndexOf(')')
        if (lParen < 0 || rParen <= lParen || rParen + 2 >= statText.length) return null
        val comm = statText.substring(lParen + 1, rParen)
        val len = statText.length
        var idx = rParen + 2

        fun nextToken(): String? {
            while (idx < len && statText[idx] <= ' ') idx++
            if (idx >= len) return null
            val start = idx
            while (idx < len && statText[idx] > ' ') idx++
            return statText.substring(start, idx)
        }

        // Field indices after ") ":
        // 0: state, 1: ppid, 2: pgrp, 3: session, ..., 11: utime, 12: stime
        nextToken() ?: return null // state
        val ppid = nextToken()?.toIntOrNull() ?: -1
        val pgrp = nextToken()?.toIntOrNull() ?: -1
        val session = nextToken()?.toIntOrNull() ?: -1
        for (skip in 4..10) {
            nextToken() ?: return ProcStatFields(comm, ppid, pgrp, session, 0L, 0L)
        }
        val utime = nextToken()?.toLongOrNull() ?: 0L
        val stime = nextToken()?.toLongOrNull() ?: 0L
        return ProcStatFields(comm, ppid, pgrp, session, utime, stime)
    }

    fun hasEnvironMarker(environFile: File, markerBytes: ByteArray): Boolean {
        return try {
            if (!environFile.canRead()) return false
            val raw = environFile.readBytes()
            if (raw.size < markerBytes.size) return false
            outer@ for (i in 0..(raw.size - markerBytes.size)) {
                if (i > 0 && raw[i - 1] != 0.toByte()) continue
                val end = i + markerBytes.size
                if (end < raw.size && raw[end] != 0.toByte()) continue
                for (j in markerBytes.indices) {
                    if (raw[i + j] != markerBytes[j]) continue@outer
                }
                return true
            }
            false
        } catch (_: Exception) {
            false
        }
    }

    fun resolveEffectiveWorkDir(ubuntuPath: String, workingDir: String): String {
        val trimmed = workingDir.trim()
        if (trimmed.isEmpty() || trimmed == "/") return "/"
        val normalized = if (trimmed.startsWith("/")) trimmed else "/$trimmed"
        val rel = normalized.removePrefix("/")
        return when {
            File(ubuntuPath, rel).isDirectory -> normalized
            File(ubuntuPath, "root").isDirectory -> "/root"
            else -> "/"
        }
    }

    fun buildChrootArgs(
        runtimeBinPath: String,
        ubuntuPath: String,
        tmpPath: String,
        workingDir: String,
        guestEnv: Map<String, String>,
        shellArgs: List<String>,
        enableRewrite: Boolean = false,
        busyboxSetsidPath: String? = null
    ): List<String> {
        File(tmpPath).mkdirs()
        try {
            Os.chmod(tmpPath, 448)
        } catch (_: Exception) {}

        val cmd = ArrayList<String>(32 + guestEnv.size * 2 + shellArgs.size)
        if (!busyboxSetsidPath.isNullOrEmpty() && File(busyboxSetsidPath).exists()) {
            cmd.add(busyboxSetsidPath)
            cmd.add("setsid")
        }
        cmd.add(runtimeBinPath)
        cmd.add("-u")
        cmd.add("-l")
        if (enableRewrite) {
            cmd.add("-R")
        }
        cmd.add("--shared-proc")
        if (File("/sys").exists()) {
            cmd.add("-b")
            cmd.add("/sys:/sys")
        }
        cmd.add("-b")
        cmd.add("$tmpPath:/tmp")
        cmd.add("-b")
        cmd.add("$tmpPath:/dev/shm")

        for ((fakeName, targetPath) in FAKE_PROC_ENTRIES) {
            val fakeFile = File("$ubuntuPath/proc/$fakeName")
            if (fakeFile.exists()) {
                cmd.add("-b")
                cmd.add("${fakeFile.absolutePath}:$targetPath")
            }
        }

        cmd.add("-w")
        cmd.add(resolveEffectiveWorkDir(ubuntuPath, workingDir))

        for ((k, v) in guestEnv) {
            if (k.isNotEmpty() && !k.contains('=')) {
                cmd.add("-E")
                cmd.add("$k=$v")
            }
        }

        cmd.add(ubuntuPath)
        cmd.addAll(shellArgs)
        return cmd
    }

    fun collectStaleLockFiles(ubuntuPath: String?, tmpPath: String?): List<Pair<String, File>> {
        val found = ArrayList<Pair<String, File>>()
        if (!ubuntuPath.isNullOrBlank()) {
            val root = File(ubuntuPath, "root/MaiBot")
            if (root.exists()) {
                val explicit = listOf(
                    "host/control.json",
                    "host/run.lock",
                    "host/model-config.lock",
                    "data/.a_memorix_runtime_writer.lock"
                )
                for (rel in explicit) {
                    val f = File(root, rel)
                    if (f.exists()) found.add(rel to f)
                }
                File(root, ".host-runtime/locks").listFiles()?.forEach { f ->
                    if (f.isFile) found.add(".host-runtime/locks/${f.name}" to f)
                }
                File(root, "bots").listFiles()?.forEach { botDir ->
                    if (botDir.isDirectory) {
                        val botId = botDir.name
                        val instLock = File(botDir, "temp/instance.lock")
                        if (instLock.exists()) found.add("bots/$botId/temp/instance.lock" to instLock)
                        val memLock = File(botDir, "data/.a_memorix_runtime_writer.lock")
                        if (memLock.exists()) found.add("bots/$botId/data/.a_memorix_runtime_writer.lock" to memLock)
                    }
                }
            }
        }
        if (!tmpPath.isNullOrBlank()) {
            File(tmpPath).listFiles { f -> f.isDirectory && f.name.startsWith("maibot-") }?.forEach { dir ->
                dir.listFiles { f -> f.isFile && f.name.endsWith(".sock") }?.forEach { sock ->
                    found.add("/tmp/${dir.name}/${sock.name}" to sock)
                }
            }
        }
        return found
    }

    fun cleanupStaleRuntimeArtifacts(ubuntuPath: String?, tmpPath: String?): Int {
        var removed = 0
        for ((_, f) in collectStaleLockFiles(ubuntuPath, tmpPath)) {
            try {
                if (f.exists() && f.delete()) removed++
            } catch (_: Exception) {}
        }
        return removed
    }

    fun shellQuoteSingle(value: String): String {
        return "'${value.replace("'", "'\\''")}'"
    }
}
