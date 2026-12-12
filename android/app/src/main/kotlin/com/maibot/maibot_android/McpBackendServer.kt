package com.maibot.maibot_android

import android.content.Context
import android.os.Process
import android.system.Os
import android.system.OsConstants
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.application.createApplicationPlugin
import io.ktor.server.application.install
import io.ktor.server.cio.CIO
import io.ktor.server.cio.CIOApplicationEngine
import io.ktor.server.engine.EmbeddedServer
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.header
import io.ktor.server.request.path
import io.ktor.server.response.respondText
import io.ktor.server.routing.get
import io.ktor.server.routing.routing
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.server.ServerOptions
import io.modelcontextprotocol.kotlin.sdk.server.mcpStreamableHttp
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.Implementation
import io.modelcontextprotocol.kotlin.sdk.types.ServerCapabilities
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.ToolAnnotations
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong

data class McpConfig(
    val enabled: Boolean = false,
    val port: Int = 18081,
    val token: String = "",
    val allowWrite: Boolean = false,
    val allowExec: Boolean = false,
    val allowServiceControl: Boolean = true,
    val rootScope: String = "maibot", // "maibot" | "ubuntu"
    val protectSecrets: Boolean = true
)

data class McpRuntimeStatus(
    val running: Boolean = false,
    val boundPort: Int = 0,
    val lastError: String = "",
    val requestCount: Long = 0L,
    val lastToolName: String = "",
    val lastToolAtMs: Long = 0L
)

object McpPrefsStore {
    private val rng = SecureRandom()
    private var cachedConfigPath: String = ""
    private var cachedConfigMtime: Long = -1L
    private var cachedConfigLength: Long = -1L
    private var cachedConfig: McpConfig? = null

    private fun prefDir(context: Context): File = File(context.filesDir, ".backend_prefs").apply {
        if (!exists()) mkdirs()
    }

    fun generateToken(byteLength: Int = 32): String {
        val bytes = ByteArray(byteLength)
        rng.nextBytes(bytes)
        val sb = StringBuilder(byteLength * 2)
        for (b in bytes) {
            sb.append(String.format("%02x", b))
        }
        return sb.toString()
    }

    private fun writeAtomic(file: File, content: String) {
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, "${file.name}.${Process.myPid()}.tmp")
        try {
            tmp.writeText(content, StandardCharsets.UTF_8)
            try {
                Os.rename(tmp.absolutePath, file.absolutePath)
            } catch (_: Exception) {
                if (!tmp.renameTo(file)) {
                    file.writeText(content, StandardCharsets.UTF_8)
                    tmp.delete()
                }
            }
        } catch (e: Exception) {
            tmp.delete()
            throw e
        }
    }

    @Synchronized
    fun loadConfig(context: Context): McpConfig {
        val file = File(prefDir(context), "mcp_config.json")
        if (!file.exists()) {
            val initial = McpConfig(token = generateToken())
            saveConfig(context, initial)
            return initial
        }

        val path = file.absolutePath
        val mtime = file.lastModified()
        val length = file.length()
        val cached = cachedConfig
        if (cached != null && path == cachedConfigPath && mtime == cachedConfigMtime && length == cachedConfigLength) {
            return cached
        }

        return try {
            val obj = JSONObject(file.readText(StandardCharsets.UTF_8))
            var token = obj.optString("token", "").trim()
            var needsSave = false
            if (token.isEmpty()) {
                token = generateToken()
                needsSave = true
            }
            val rawPort = obj.optInt("port", 18081)
            val port = if (rawPort in 1024..65535) rawPort else 18081
            val scope = obj.optString("rootScope", "maibot").let {
                if (it == "ubuntu") "ubuntu" else "maibot"
            }
            val cfg = McpConfig(
                enabled = obj.optBoolean("enabled", false),
                port = port,
                token = token,
                allowWrite = obj.optBoolean("allowWrite", false),
                allowExec = obj.optBoolean("allowExec", false),
                allowServiceControl = obj.optBoolean("allowServiceControl", true),
                rootScope = scope,
                protectSecrets = obj.optBoolean("protectSecrets", true)
            )
            if (needsSave) {
                saveConfig(context, cfg)
            } else {
                cachedConfigPath = path
                cachedConfigMtime = mtime
                cachedConfigLength = length
                cachedConfig = cfg
            }
            cfg
        } catch (_: Exception) {
            val fallback = McpConfig(token = generateToken())
            saveConfig(context, fallback)
            fallback
        }
    }

    @Synchronized
    fun saveConfig(context: Context, config: McpConfig) {
        val safePort = if (config.port in 1024..65535) config.port else 18081
        val safeToken = config.token.trim().ifEmpty { generateToken() }
        val safeScope = if (config.rootScope == "ubuntu") "ubuntu" else "maibot"
        val normalized = config.copy(port = safePort, token = safeToken, rootScope = safeScope)
        val obj = JSONObject().apply {
            put("enabled", normalized.enabled)
            put("port", normalized.port)
            put("token", normalized.token)
            put("allowWrite", normalized.allowWrite)
            put("allowExec", normalized.allowExec)
            put("allowServiceControl", normalized.allowServiceControl)
            put("rootScope", normalized.rootScope)
            put("protectSecrets", normalized.protectSecrets)
        }
        val file = File(prefDir(context), "mcp_config.json")
        writeAtomic(file, obj.toString(2))
        cachedConfigPath = file.absolutePath
        cachedConfigMtime = file.lastModified()
        cachedConfigLength = file.length()
        cachedConfig = normalized
    }

    @Synchronized
    fun resetToken(context: Context): McpConfig {
        val cur = loadConfig(context)
        val updated = cur.copy(token = generateToken())
        saveConfig(context, updated)
        return updated
    }

    @Synchronized
    fun saveStatus(context: Context, status: McpRuntimeStatus) {
        val obj = JSONObject().apply {
            put("running", status.running)
            put("boundPort", status.boundPort)
            put("lastError", status.lastError)
            put("requestCount", status.requestCount)
            put("lastToolName", status.lastToolName)
            put("lastToolAtMs", status.lastToolAtMs)
        }
        writeAtomic(File(prefDir(context), "mcp_status.json"), obj.toString())
    }

    @Synchronized
    fun loadStatus(context: Context): McpRuntimeStatus {
        val file = File(prefDir(context), "mcp_status.json")
        if (!file.exists()) return McpRuntimeStatus()
        return try {
            val obj = JSONObject(file.readText(StandardCharsets.UTF_8))
            McpRuntimeStatus(
                running = obj.optBoolean("running", false),
                boundPort = obj.optInt("boundPort", 0),
                lastError = obj.optString("lastError", ""),
                requestCount = obj.optLong("requestCount", 0L),
                lastToolName = obj.optString("lastToolName", ""),
                lastToolAtMs = obj.optLong("lastToolAtMs", 0L)
            )
        } catch (_: Exception) {
            McpRuntimeStatus()
        }
    }
}

interface McpHostBridge {
    fun getPaths(): ContainerPaths
    fun getServiceSnapshotJson(): JSONObject
    fun getLiveLogBytes(): ByteArray
    suspend fun controlService(action: String): String
    suspend fun cleanStaleLocks(): Int

    data class ContainerPaths(
        val binPath: String,
        val homePath: String,
        val tmpPath: String,
        val ubuntuPath: String
    )
}

class McpBackendServer(
    private val context: Context,
    private val scope: CoroutineScope,
    private val hostBridge: McpHostBridge
) {
    private var engine: EmbeddedServer<CIOApplicationEngine, CIOApplicationEngine.Configuration>? = null
    private var currentBoundPort: Int = 0
    private val requestCounter = AtomicLong(0L)
    @Volatile
    private var lastToolName: String = ""
    @Volatile
    private var lastToolAtMs: Long = 0L
    @Volatile
    private var lastStatusFlushMs: Long = 0L

    @Synchronized
    fun isRunning(): Boolean = engine != null

    @Synchronized
    fun applyConfig(config: McpConfig) {
        if (!config.enabled) {
            stop()
            return
        }
        if (engine != null && currentBoundPort == config.port) {
            publishStatus(running = true, port = currentBoundPort, lastError = "")
            return
        }
        stop()
        start(config)
    }

    @Synchronized
    private fun start(config: McpConfig) {
        try {
            val server = scope.embeddedServer(
                factory = CIO,
                port = config.port,
                host = "127.0.0.1",
                watchPaths = emptyList()
            ) {
                configureApplication(this)
            }
            server.start(wait = false)
            engine = server
            currentBoundPort = config.port
            publishStatus(running = true, port = config.port, lastError = "")
        } catch (e: Exception) {
            engine = null
            currentBoundPort = 0
            publishStatus(running = false, port = 0, lastError = e.message ?: e.javaClass.simpleName)
        }
    }

    @Synchronized
    fun stop() {
        val runningEngine = engine
        engine = null
        currentBoundPort = 0
        if (runningEngine != null) {
            try {
                runningEngine.stop(300L, 1200L)
            } catch (_: Exception) {}
        }
        publishStatus(running = false, port = 0, lastError = "")
    }

    private fun publishStatus(running: Boolean, port: Int, lastError: String) {
        McpPrefsStore.saveStatus(
            context,
            McpRuntimeStatus(
                running = running,
                boundPort = port,
                lastError = lastError,
                requestCount = requestCounter.get(),
                lastToolName = lastToolName,
                lastToolAtMs = lastToolAtMs
            )
        )
    }

    private fun recordToolCall(toolName: String) {
        requestCounter.incrementAndGet()
        val now = System.currentTimeMillis()
        lastToolName = toolName
        lastToolAtMs = now
        if (now - lastStatusFlushMs >= 1000L) {
            lastStatusFlushMs = now
            publishStatus(running = engine != null, port = currentBoundPort, lastError = "")
        }
    }

    private fun constantTimeEquals(a: String, b: String): Boolean {
        return MessageDigest.isEqual(
            a.toByteArray(StandardCharsets.UTF_8),
            b.toByteArray(StandardCharsets.UTF_8)
        )
    }

    private fun configureApplication(app: Application) {
        val bearerAuth = createApplicationPlugin("McpBearerAuth") {
            onCall { call ->
                if (call.request.path() == "/health") return@onCall
                val cfg = McpPrefsStore.loadConfig(context)
                val expected = "Bearer ${cfg.token}"
                val provided = call.request.header(HttpHeaders.Authorization)
                if (provided == null || !constantTimeEquals(provided, expected)) {
                    call.respondText(
                        """{"error":"Unauthorized: invalid or missing Bearer token"}""",
                        ContentType.Application.Json,
                        HttpStatusCode.Unauthorized
                    )
                }
            }
        }
        app.install(bearerAuth)

        app.routing {
            get("/health") {
                call.respondText(
                    """{"ok":true,"service":"maibot-android-mcp"}""",
                    ContentType.Application.Json
                )
            }
        }

        app.mcpStreamableHttp(
            path = "/mcp",
            enableDnsRebindingProtection = true
        ) {
            buildMcpServer()
        }
    }

    private fun buildMcpServer(): Server {
        val server = Server(
            serverInfo = Implementation(
                name = "maibot-android-mcp",
                version = "1.1.0",
                title = "MaiBot Android Backend MCP"
            ),
            options = ServerOptions(
                capabilities = ServerCapabilities(
                    tools = ServerCapabilities.Tools(listChanged = false)
                )
            ),
            instructions = "MaiBot Android :backend MCP server for Ubuntu container inspection, sandboxed file read/edit/write, logs, chroot-ng shell execution, and service control."
        )

        registerTools(server)
        return server
    }

    private fun mcpOk(text: String): CallToolResult =
        CallToolResult(content = listOf(TextContent(text)), isError = false)

    private fun mcpErr(text: String): CallToolResult =
        CallToolResult(content = listOf(TextContent(text)), isError = true)

    private fun JsonObject?.strArg(key: String): String? =
        this?.get(key)?.jsonPrimitive?.contentOrNull

    private fun JsonObject?.intArg(key: String): Int? =
        this?.get(key)?.jsonPrimitive?.intOrNull

    private fun JsonObject?.boolArg(key: String): Boolean? =
        this?.get(key)?.jsonPrimitive?.booleanOrNull

    private fun resolveAllowedRoot(cfg: McpConfig): File {
        val ubuntu = File(hostBridge.getPaths().ubuntuPath)
        return if (cfg.rootScope == "ubuntu") ubuntu else File(ubuntu, "root/MaiBot")
    }

    private fun isSecretPath(ubuntuRoot: File, targetCanonical: String): Boolean {
        val ubuntuCanonical = runCatching { ubuntuRoot.canonicalPath }.getOrDefault(ubuntuRoot.absolutePath)
        val gitCreds = File(ubuntuCanonical, "root/.git-credentials").path
        if (targetCanonical == gitCreds) return true

        val maibotRoot = File(ubuntuCanonical, "root/MaiBot").path
        val rel = if (targetCanonical.startsWith("$maibotRoot${File.separator}")) {
            targetCanonical.substring(maibotRoot.length + 1).replace(File.separatorChar, '/')
        } else {
            return false
        }
        return rel == "host/webui.json" ||
            rel.startsWith("host/webui.json.") ||
            rel == "host/sessions.sqlite3" ||
            rel.startsWith("host/sessions.sqlite3-") ||
            rel == "data/webui.json" ||
            rel.startsWith("data/webui.json.")
    }

    private fun pathEntryExistsIncludingSymlink(file: File): Boolean {
        if (file.exists()) return true
        return try {
            Os.lstat(file.absolutePath)
            true
        } catch (_: Exception) {
            false
        }
    }

    private fun resolveSandboxPath(cfg: McpConfig, rawPath: String?): Result<File> {
        val ubuntuRoot = File(hostBridge.getPaths().ubuntuPath)
        val allowedRoot = resolveAllowedRoot(cfg)
        val rootCanonical = try {
            allowedRoot.canonicalFile
        } catch (e: Exception) {
            return Result.failure(IllegalStateException("Root directory unavailable: ${e.message}"))
        }

        val cleaned = (rawPath ?: "").trim().ifEmpty { "." }
        val candidate = if (cleaned.startsWith("/")) {
            val ubuntuRelative = cleaned.removePrefix("/")
            File(ubuntuRoot, ubuntuRelative)
        } else {
            File(allowedRoot, cleaned)
        }

        val resolved = try {
            if (pathEntryExistsIncludingSymlink(candidate)) {
                candidate.canonicalFile
            } else {
                var probe: File? = candidate.parentFile
                val tail = ArrayDeque<String>()
                tail.addFirst(candidate.name)
                while (probe != null && !pathEntryExistsIncludingSymlink(probe)) {
                    tail.addFirst(probe.name)
                    probe = probe.parentFile
                }
                val baseCanonical = (probe ?: allowedRoot).canonicalFile
                var acc = baseCanonical
                for (seg in tail) {
                    if (seg == "..") {
                        acc = acc.parentFile ?: acc
                    } else if (seg.isNotEmpty() && seg != ".") {
                        acc = File(acc, seg)
                    }
                }
                acc
            }
        } catch (e: Exception) {
            return Result.failure(IllegalArgumentException("Invalid path: ${e.message}"))
        }

        val rootPath = rootCanonical.path
        val targetPath = resolved.path
        if (targetPath != rootPath && !targetPath.startsWith("$rootPath${File.separator}")) {
            return Result.failure(SecurityException("Path escapes allowed root ($rootPath): $rawPath"))
        }
        if (cfg.protectSecrets && isSecretPath(ubuntuRoot, targetPath)) {
            return Result.failure(SecurityException("Access denied by protectSecrets policy: $rawPath"))
        }
        return Result.success(resolved)
    }

    private fun isLikelyBinary(file: File): Boolean {
        val lower = file.name.lowercase()
        if (lower.endsWith(".sqlite3") || lower.endsWith(".db") || lower.endsWith(".png") ||
            lower.endsWith(".jpg") || lower.endsWith(".jpeg") || lower.endsWith(".webp") ||
            lower.endsWith(".gif") || lower.endsWith(".tar.gz") || lower.endsWith(".gz") ||
            lower.endsWith(".xz") || lower.endsWith(".zip") || lower.endsWith(".whl") ||
            lower.endsWith(".so") || lower.endsWith(".pyc") || lower.endsWith(".o") ||
            lower.endsWith(".a")
        ) {
            return true
        }
        return try {
            val buf = ByteArray(2048)
            val n = file.inputStream().use { it.read(buf) }
            for (i in 0 until n) {
                if (buf[i] == 0.toByte()) return true
            }
            false
        } catch (_: Exception) {
            false
        }
    }

    private fun writeFileAtomic(target: File, content: String) {
        target.parentFile?.mkdirs()
        val tmp = File(target.parentFile, ".${target.name}.${Process.myPid()}.mcp.tmp")
        try {
            tmp.writeText(content, StandardCharsets.UTF_8)
            try {
                Os.rename(tmp.absolutePath, target.absolutePath)
            } catch (_: Exception) {
                if (!tmp.renameTo(target)) {
                    target.writeText(content, StandardCharsets.UTF_8)
                    tmp.delete()
                }
            }
        } catch (e: Exception) {
            tmp.delete()
            throw e
        }
    }

    private fun probeTcpPort(port: Int, timeoutMs: Int = 250): Boolean {
        return try {
            Socket().use { sock ->
                sock.connect(InetSocketAddress("127.0.0.1", port), timeoutMs)
                true
            }
        } catch (_: Exception) {
            false
        }
    }

    private fun collectStaleLocks(ubuntuPath: String, tmpPath: String, daemonAlive: Boolean): List<String> {
        if (daemonAlive) return emptyList()
        return ContainerRuntimeSpec.collectStaleLockFiles(ubuntuPath, tmpPath).map { it.first }
    }

    private fun readTailUtf8Lines(file: File, maxBytes: Int = 512 * 1024): String {
        val len = file.length()
        if (len <= 0L) return ""
        val startOffset = (len - maxBytes).coerceAtLeast(0L)
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(startOffset)
            val remaining = (len - startOffset).toInt()
            val bytes = ByteArray(remaining)
            raf.readFully(bytes)
            var sliceStart = 0
            if (startOffset > 0L) {
                // Advance past the first newline so we never split a UTF-8 char or emit a partial leading line
                val nlIdx = bytes.indexOf('\n'.code.toByte())
                if (nlIdx >= 0 && nlIdx + 1 < bytes.size) {
                    sliceStart = nlIdx + 1
                }
            }
            return String(bytes, sliceStart, bytes.size - sliceStart, StandardCharsets.UTF_8)
        }
    }

    private fun registerTools(server: Server) {
        server.addTool(
            name = "service_status",
            description = "Get MaiBot daemon state, PID, WebUI reachability, bots, stale locks, disk space, and MCP permissions.",
            inputSchema = ToolSchema(properties = buildJsonObject {}),
            toolAnnotations = ToolAnnotations(readOnlyHint = true)
        ) { _ ->
            recordToolCall("service_status")
            val cfg = McpPrefsStore.loadConfig(context)
            val paths = hostBridge.getPaths()
            val snapshot = hostBridge.getServiceSnapshotJson()
            val ubuntuRoot = File(paths.ubuntuPath)
            val maibotRoot = File(ubuntuRoot, "root/MaiBot")
            val hostConfig = File(maibotRoot, "host/config.toml")
            var webPort = 8001
            if (hostConfig.exists()) {
                val match = Regex("""^\s*port\s*=\s*(\d{2,5})\b""", RegexOption.MULTILINE)
                    .find(hostConfig.readText(StandardCharsets.UTF_8))
                match?.groupValues?.getOrNull(1)?.toIntOrNull()?.let {
                    if (it in 1..65535) webPort = it
                }
            }

            val webReachable = withContext(Dispatchers.IO) { probeTcpPort(webPort) }
            val botsArr = JSONArray()
            File(maibotRoot, "bots").listFiles()?.sortedBy { it.name }?.forEach { botDir ->
                if (botDir.isDirectory) {
                    botsArr.put(JSONObject().apply {
                        put("id", botDir.name)
                        put("hasConfig", File(botDir, "config/bot_config.toml").exists())
                        put("hasInstanceLock", File(botDir, "temp/instance.lock").exists())
                        put("hasWorkerLog", File(botDir, "temp/worker-console.log").exists())
                    })
                }
            }
            val daemonAlive = snapshot.optBoolean("alive", false)
            val staleLocks = collectStaleLocks(paths.ubuntuPath, paths.tmpPath, daemonAlive)

            snapshot.put("runtime", "fake-chroot-ng")
            snapshot.put("webPort", webPort)
            snapshot.put("webReachable", webReachable)
            snapshot.put("maibotInstalled", File(maibotRoot, "bot.py").exists())
            snapshot.put("diskFreeMb", ubuntuRoot.usableSpace / (1024L * 1024L))
            snapshot.put("bots", botsArr)
            snapshot.put("staleLockCount", staleLocks.size)
            if (staleLocks.isNotEmpty()) {
                snapshot.put("staleLocks", JSONArray(staleLocks))
            }
            snapshot.put("mcp", JSONObject().apply {
                put("port", cfg.port)
                put("rootScope", cfg.rootScope)
                put("allowWrite", cfg.allowWrite)
                put("allowExec", cfg.allowExec)
                put("allowServiceControl", cfg.allowServiceControl)
                put("protectSecrets", cfg.protectSecrets)
            })
            mcpOk(snapshot.toString(2))
        }

        server.addTool(
            name = "logs_tail",
            description = "Read recent MaiBot PTY console logs (default) or a log file (e.g. bots/<id>/temp/worker-console.log), with optional line filtering.",
            inputSchema = ToolSchema(
                properties = buildJsonObject {
                    put("lines", buildJsonObject {
                        put("type", "integer")
                        put("description", "Max trailing lines to return (1..500, default 120)")
                    })
                    put("stripAnsi", buildJsonObject {
                        put("type", "boolean")
                        put("description", "Strip ANSI color escape codes (default true)")
                    })
                    put("file", buildJsonObject {
                        put("type", "string")
                        put("description", "Optional relative/container log path, e.g. bots/<id>/temp/worker-console.log")
                    })
                    put("query", buildJsonObject {
                        put("type", "string")
                        put("description", "Optional filter query applied before taking trailing lines")
                    })
                    put("isRegex", buildJsonObject {
                        put("type", "boolean")
                        put("description", "Treat query as regex (default false: case-insensitive substring)")
                    })
                }
            ),
            toolAnnotations = ToolAnnotations(readOnlyHint = true)
        ) { req ->
            recordToolCall("logs_tail")
            val lines = (req.arguments.intArg("lines") ?: 120).coerceIn(1, 500)
            val stripAnsi = req.arguments.boolArg("stripAnsi") ?: true
            val fileArg = req.arguments.strArg("file")?.trim()
            val query = req.arguments.strArg("query")?.takeIf { it.isNotEmpty() }
            val isRegex = req.arguments.boolArg("isRegex") ?: false

            val filterRegex = if (query != null && isRegex) {
                try {
                    Regex(query)
                } catch (e: Exception) {
                    return@addTool mcpErr("Invalid regex in query: ${e.message}")
                }
            } else {
                null
            }

            val rawText = if (!fileArg.isNullOrEmpty()) {
                val cfg = McpPrefsStore.loadConfig(context)
                val target = resolveSandboxPath(cfg, fileArg).getOrElse {
                    return@addTool mcpErr(it.message ?: "Invalid log file path")
                }
                if (!target.exists() || !target.isFile) {
                    return@addTool mcpErr("Log file not found: $fileArg")
                }
                withContext(Dispatchers.IO) { readTailUtf8Lines(target) }
            } else {
                String(hostBridge.getLiveLogBytes(), StandardCharsets.UTF_8)
            }

            val cleaned = if (stripAnsi) {
                rawText.replace(Regex("""\x1B\[[0-?]*[ -/]*[@-~]"""), "")
            } else {
                rawText
            }
            var splitLines = cleaned.replace("\r\n", "\n").replace("\r", "\n").split("\n")
            if (query != null) {
                splitLines = if (filterRegex != null) {
                    splitLines.filter { filterRegex.containsMatchIn(it) }
                } else {
                    splitLines.filter { it.contains(query, ignoreCase = true) }
                }
            }
            val tail = splitLines.takeLast(lines).joinToString("\n")
            mcpOk(if (tail.isEmpty() && query != null) "No matching log lines." else tail)
        }

        server.addTool(
            name = "fs_list",
            description = "List files and directories under the configured container root (uses breadth-first traversal when recursive).",
            inputSchema = ToolSchema(
                properties = buildJsonObject {
                    put("path", buildJsonObject {
                        put("type", "string")
                        put("description", "Relative path (from rootScope) or container-absolute path (e.g. /root/MaiBot/bots)")
                    })
                    put("recursive", buildJsonObject {
                        put("type", "boolean")
                        put("description", "List recursively using BFS (default false)")
                    })
                    put("maxDepth", buildJsonObject {
                        put("type", "integer")
                        put("description", "Max traversal depth when recursive=true (1..10, default 4)")
                    })
                    put("maxEntries", buildJsonObject {
                        put("type", "integer")
                        put("description", "Max entries to return (1..500, default 200)")
                    })
                }
            ),
            toolAnnotations = ToolAnnotations(readOnlyHint = true)
        ) { req ->
            recordToolCall("fs_list")
            val cfg = McpPrefsStore.loadConfig(context)
            val dir = resolveSandboxPath(cfg, req.arguments.strArg("path")).getOrElse {
                return@addTool mcpErr(it.message ?: "Invalid path")
            }
            if (!dir.exists()) return@addTool mcpErr("Directory does not exist: ${dir.path}")
            if (!dir.isDirectory) return@addTool mcpErr("Not a directory: ${dir.path}")
            val recursive = req.arguments.boolArg("recursive") ?: false
            val maxDepth = (req.arguments.intArg("maxDepth") ?: 4).coerceIn(1, 10)
            val maxEntries = (req.arguments.intArg("maxEntries") ?: 200).coerceIn(1, 500)
            val arr = JSONArray()
            val rootPrefix = dir.path.trimEnd(File.separatorChar) + File.separatorChar
            var truncated = false

            withContext(Dispatchers.IO) {
                val queue = ArrayDeque<Pair<File, Int>>()
                queue.addLast(dir to 0)
                while (queue.isNotEmpty()) {
                    val (current, depth) = queue.removeFirst()
                    val children = current.listFiles()
                        ?.sortedWith(compareBy({ !it.isDirectory }, { it.name }))
                        ?: continue
                    for (child in children) {
                        if (recursive && (child.name == ".venv" || child.name == "__pycache__" ||
                                child.name == ".git" || child.name == "node_modules")
                        ) {
                            continue
                        }
                        if (arr.length() >= maxEntries) {
                            truncated = true
                            return@withContext
                        }
                        val rel = child.path.removePrefix(rootPrefix)
                        arr.put(JSONObject().apply {
                            put("name", child.name)
                            put("path", rel)
                            put("type", if (child.isDirectory) "dir" else "file")
                            if (child.isFile) put("size", child.length())
                            put("mtime", child.lastModified())
                        })
                        if (recursive && child.isDirectory && depth + 1 < maxDepth) {
                            queue.addLast(child to (depth + 1))
                        }
                    }
                }
            }

            val result = JSONObject().apply {
                put("path", dir.path)
                put("count", arr.length())
                put("truncated", truncated)
                put("entries", arr)
            }
            mcpOk(result.toString(2))
        }

        server.addTool(
            name = "fs_read",
            description = "Read UTF-8 text file inside the allowed container root (with optional line range).",
            inputSchema = ToolSchema(
                properties = buildJsonObject {
                    put("path", buildJsonObject {
                        put("type", "string")
                        put("description", "File path relative to rootScope or container-absolute")
                    })
                    put("offsetLine", buildJsonObject {
                        put("type", "integer")
                        put("description", "1-based start line (optional)")
                    })
                    put("limitLines", buildJsonObject {
                        put("type", "integer")
                        put("description", "Max lines to read (optional, default 400, max 2000)")
                    })
                },
                required = listOf("path")
            ),
            toolAnnotations = ToolAnnotations(readOnlyHint = true)
        ) { req ->
            recordToolCall("fs_read")
            val cfg = McpPrefsStore.loadConfig(context)
            val file = resolveSandboxPath(cfg, req.arguments.strArg("path")).getOrElse {
                return@addTool mcpErr(it.message ?: "Invalid path")
            }
            if (!file.exists() || !file.isFile) {
                return@addTool mcpErr("File not found: ${req.arguments.strArg("path")}")
            }
            if (isLikelyBinary(file)) {
                return@addTool mcpErr("Binary file cannot be read as UTF-8 text: ${req.arguments.strArg("path")}")
            }
            if (file.length() > 2 * 1024 * 1024 && req.arguments.intArg("offsetLine") == null) {
                return@addTool mcpErr("File larger than 2MB; specify offsetLine and limitLines")
            }

            val startLine = (req.arguments.intArg("offsetLine") ?: 1).coerceAtLeast(1)
            val limit = (req.arguments.intArg("limitLines") ?: 400).coerceIn(1, 2000)

            val resultText = withContext(Dispatchers.IO) {
                val sb = StringBuilder()
                var lineNo = 0
                var collected = 0
                var hitLimit = false
                file.bufferedReader(StandardCharsets.UTF_8).use { reader ->
                    while (true) {
                        val line = reader.readLine() ?: break
                        lineNo++
                        if (lineNo < startLine) continue
                        if (collected >= limit || sb.length >= 256 * 1024) {
                            hitLimit = true
                            sb.append("\n... [truncated at line ").append(lineNo - 1)
                                .append("; call with offsetLine=").append(lineNo).append(" to continue]")
                            break
                        }
                        if (collected > 0) sb.append('\n')
                        sb.append(lineNo).append(": ").append(line)
                        collected++
                    }
                }
                if (collected == 0 && !hitLimit) {
                    if (lineNo == 0) "(empty file)" else "(offsetLine=$startLine exceeds EOF at line $lineNo)"
                } else {
                    if (!hitLimit) {
                        sb.append("\n[EOF at line ").append(lineNo).append(']')
                    }
                    sb.toString()
                }
            }
            mcpOk(resultText)
        }

        server.addTool(
            name = "fs_search",
            description = "Search text or regex across UTF-8 files under the allowed container root.",
            inputSchema = ToolSchema(
                properties = buildJsonObject {
                    put("pattern", buildJsonObject {
                        put("type", "string")
                        put("description", "Regex search pattern")
                    })
                    put("path", buildJsonObject {
                        put("type", "string")
                        put("description", "Subdirectory or file path (optional, defaults to root)")
                    })
                    put("caseSensitive", buildJsonObject {
                        put("type", "boolean")
                        put("description", "Case-sensitive regex match (default true)")
                    })
                    put("maxDepth", buildJsonObject {
                        put("type", "integer")
                        put("description", "Max directory traversal depth (1..20, default 8)")
                    })
                    put("maxMatches", buildJsonObject {
                        put("type", "integer")
                        put("description", "Max matches (1..200, default 50)")
                    })
                },
                required = listOf("pattern")
            ),
            toolAnnotations = ToolAnnotations(readOnlyHint = true)
        ) { req ->
            recordToolCall("fs_search")
            val patternStr = req.arguments.strArg("pattern")
            if (patternStr.isNullOrEmpty()) {
                return@addTool mcpErr("pattern is required")
            }
            val caseSensitive = req.arguments.boolArg("caseSensitive") ?: true
            val regex = try {
                if (caseSensitive) Regex(patternStr) else Regex(patternStr, RegexOption.IGNORE_CASE)
            } catch (e: Exception) {
                return@addTool mcpErr("Invalid regex: ${e.message}")
            }

            val cfg = McpPrefsStore.loadConfig(context)
            val root = resolveSandboxPath(cfg, req.arguments.strArg("path")).getOrElse {
                return@addTool mcpErr(it.message ?: "Invalid path")
            }
            if (!root.exists()) return@addTool mcpErr("Path not found: ${root.path}")
            val maxDepth = (req.arguments.intArg("maxDepth") ?: 8).coerceIn(1, 20)
            val maxMatches = (req.arguments.intArg("maxMatches") ?: 50).coerceIn(1, 200)
            val maxFilesScanned = 4000
            val ubuntuRoot = File(hostBridge.getPaths().ubuntuPath)
            val basePrefix = root.path.trimEnd(File.separatorChar) + File.separatorChar
            val matches = StringBuilder()
            var count = 0
            var filesScanned = 0
            var hitScanCap = false

            withContext(Dispatchers.IO) {
                val queue = ArrayDeque<Pair<File, Int>>()
                queue.addLast(root to 0)
                while (queue.isNotEmpty() && count < maxMatches) {
                    val (f, depth) = queue.removeFirst()
                    if (f.isDirectory) {
                        val name = f.name
                        if (depth > 0 && (name == ".venv" || name == ".git" || name == "__pycache__" || name == "node_modules")) {
                            continue
                        }
                        if (depth < maxDepth) {
                            f.listFiles()?.sortedBy { it.name }?.forEach { child ->
                                queue.addLast(child to (depth + 1))
                            }
                        }
                        continue
                    }
                    if (!f.isFile || f.length() > 1024 * 1024) continue
                    if (filesScanned >= maxFilesScanned) {
                        hitScanCap = true
                        break
                    }
                    filesScanned++
                    val canonical = runCatching { f.canonicalPath }.getOrNull() ?: continue
                    if (cfg.protectSecrets && isSecretPath(ubuntuRoot, canonical)) continue
                    if (isLikelyBinary(f)) continue

                    try {
                        var lineNo = 0
                        f.bufferedReader(StandardCharsets.UTF_8).use { reader ->
                            while (count < maxMatches) {
                                val line = reader.readLine() ?: break
                                lineNo++
                                if (regex.containsMatchIn(line)) {
                                    val rel = if (f.path == root.path) f.name else f.path.removePrefix(basePrefix)
                                    matches.append(rel).append(':').append(lineNo).append(": ")
                                        .append(line.take(300)).append('\n')
                                    count++
                                }
                            }
                        }
                    } catch (_: Exception) {}
                }
            }

            if (count >= maxMatches) {
                matches.append("... [search truncated at ").append(maxMatches).append(" matches]\n")
            } else if (hitScanCap) {
                matches.append("... [search stopped after scanning ").append(maxFilesScanned).append(" files; narrow path or raise maxDepth]\n")
            }
            mcpOk(if (count == 0 && !hitScanCap) "No matches found." else matches.toString())
        }

        server.addTool(
            name = "fs_edit",
            description = "Perform targeted exact-text search-and-replace in an existing UTF-8 file inside the allowed container root (requires allowWrite).",
            inputSchema = ToolSchema(
                properties = buildJsonObject {
                    put("path", buildJsonObject { put("type", "string") })
                    put("oldText", buildJsonObject {
                        put("type", "string")
                        put("description", "Exact text to replace (must be non-empty)")
                    })
                    put("newText", buildJsonObject {
                        put("type", "string")
                        put("description", "Replacement text")
                    })
                    put("replaceAll", buildJsonObject {
                        put("type", "boolean")
                        put("description", "Replace all occurrences instead of requiring a single unique match (default false)")
                    })
                },
                required = listOf("path", "oldText", "newText")
            ),
            toolAnnotations = ToolAnnotations(readOnlyHint = false, destructiveHint = false)
        ) { req ->
            recordToolCall("fs_edit")
            val cfg = McpPrefsStore.loadConfig(context)
            if (!cfg.allowWrite) {
                return@addTool mcpErr("Write/edit operations are disabled in MCP settings (allowWrite=false)")
            }
            val oldText = req.arguments.strArg("oldText")
            if (oldText.isNullOrEmpty()) {
                return@addTool mcpErr("oldText must be a non-empty string")
            }
            val newText = req.arguments.strArg("newText")
                ?: return@addTool mcpErr("newText is required")
            val replaceAll = req.arguments.boolArg("replaceAll") ?: false

            val target = resolveSandboxPath(cfg, req.arguments.strArg("path")).getOrElse {
                return@addTool mcpErr(it.message ?: "Invalid path")
            }
            if (!target.exists() || !target.isFile) {
                return@addTool mcpErr("File not found: ${req.arguments.strArg("path")}")
            }
            if (target.length() > 2 * 1024 * 1024) {
                return@addTool mcpErr("File larger than 2MB; refusing in-memory edit")
            }
            if (isLikelyBinary(target)) {
                return@addTool mcpErr("Binary file cannot be edited as UTF-8 text")
            }

            val editResult = withContext(Dispatchers.IO) {
                val original = target.readText(StandardCharsets.UTF_8)
                var occurrences = 0
                var idx = 0
                while (true) {
                    val found = original.indexOf(oldText, idx)
                    if (found == -1) break
                    occurrences++
                    idx = found + oldText.length
                }
                when {
                    occurrences == 0 -> Pair(false, "oldText not found in ${target.path}")
                    occurrences > 1 && !replaceAll -> Pair(
                        false,
                        "oldText matched $occurrences times in ${target.path}; provide more surrounding context or set replaceAll=true"
                    )
                    else -> {
                        val updated = if (replaceAll) {
                            original.replace(oldText, newText)
                        } else {
                            val first = original.indexOf(oldText)
                            buildString(original.length - oldText.length + newText.length) {
                                append(original, 0, first)
                                append(newText)
                                append(original, first + oldText.length, original.length)
                            }
                        }
                        writeFileAtomic(target, updated)
                        val byteLen = updated.toByteArray(StandardCharsets.UTF_8).size
                        Pair(true, "Replaced $occurrences occurrence(s) in ${target.path} ($byteLen bytes)")
                    }
                }
            }

            if (editResult.first) mcpOk(editResult.second) else mcpErr(editResult.second)
        }

        server.addTool(
            name = "fs_write",
            description = "Write or append UTF-8 text to a file inside the allowed container root (requires allowWrite).",
            inputSchema = ToolSchema(
                properties = buildJsonObject {
                    put("path", buildJsonObject { put("type", "string") })
                    put("content", buildJsonObject { put("type", "string") })
                    put("append", buildJsonObject { put("type", "boolean") })
                },
                required = listOf("path", "content")
            ),
            toolAnnotations = ToolAnnotations(readOnlyHint = false, destructiveHint = false)
        ) { req ->
            recordToolCall("fs_write")
            val cfg = McpPrefsStore.loadConfig(context)
            if (!cfg.allowWrite) {
                return@addTool mcpErr("Write operations are disabled in MCP settings (allowWrite=false)")
            }
            val content = req.arguments.strArg("content")
                ?: return@addTool mcpErr("content is required")
            val append = req.arguments.boolArg("append") ?: false
            val target = resolveSandboxPath(cfg, req.arguments.strArg("path")).getOrElse {
                return@addTool mcpErr(it.message ?: "Invalid path")
            }

            withContext(Dispatchers.IO) {
                if (append) {
                    target.parentFile?.mkdirs()
                    target.appendText(content, StandardCharsets.UTF_8)
                } else {
                    writeFileAtomic(target, content)
                }
            }
            mcpOk("Wrote ${content.toByteArray(StandardCharsets.UTF_8).size} bytes to ${target.path}")
        }

        server.addTool(
            name = "fs_delete",
            description = "Delete a file or directory inside the allowed container root (requires allowWrite).",
            inputSchema = ToolSchema(
                properties = buildJsonObject {
                    put("path", buildJsonObject { put("type", "string") })
                },
                required = listOf("path")
            ),
            toolAnnotations = ToolAnnotations(readOnlyHint = false, destructiveHint = true)
        ) { req ->
            recordToolCall("fs_delete")
            val cfg = McpPrefsStore.loadConfig(context)
            if (!cfg.allowWrite) {
                return@addTool mcpErr("Write/delete operations are disabled in MCP settings (allowWrite=false)")
            }
            val target = resolveSandboxPath(cfg, req.arguments.strArg("path")).getOrElse {
                return@addTool mcpErr(it.message ?: "Invalid path")
            }
            val rootCanonical = resolveAllowedRoot(cfg).canonicalFile
            if (target.canonicalFile == rootCanonical) {
                return@addTool mcpErr("Refusing to delete allowed root directory itself")
            }
            if (!pathEntryExistsIncludingSymlink(target)) {
                return@addTool mcpErr("Target does not exist: ${target.path}")
            }
            val deleted = withContext(Dispatchers.IO) { target.deleteRecursively() }
            if (deleted) {
                mcpOk("Deleted: ${target.path}")
            } else {
                mcpErr("Failed to delete: ${target.path}")
            }
        }

        server.addTool(
            name = "container_exec",
            description = "Execute a single shell command inside the Ubuntu container via chroot-ng (requires allowExec).",
            inputSchema = ToolSchema(
                properties = buildJsonObject {
                    put("command", buildJsonObject { put("type", "string") })
                    put("workingDir", buildJsonObject {
                        put("type", "string")
                        put("description", "Container working directory (default /root/MaiBot)")
                    })
                    put("timeoutSec", buildJsonObject {
                        put("type", "integer")
                        put("description", "Timeout in seconds (1..120, default 30)")
                    })
                    put("enableRewrite", buildJsonObject {
                        put("type", "boolean")
                        put("description", "Pass -R path-rewrite flag to chroot-ng (default false)")
                    })
                },
                required = listOf("command")
            ),
            toolAnnotations = ToolAnnotations(readOnlyHint = false, destructiveHint = true)
        ) { req ->
            recordToolCall("container_exec")
            val cfg = McpPrefsStore.loadConfig(context)
            if (!cfg.allowExec) {
                return@addTool mcpErr("Shell execution is disabled in MCP settings (allowExec=false)")
            }
            val command = req.arguments.strArg("command")?.trim()
            if (command.isNullOrEmpty()) {
                return@addTool mcpErr("command is required")
            }
            val workDir = req.arguments.strArg("workingDir")?.trim().takeIf { !it.isNullOrEmpty() } ?: "/root/MaiBot"
            val timeoutSec = (req.arguments.intArg("timeoutSec") ?: 30).coerceIn(1, 120)
            val enableRewrite = req.arguments.boolArg("enableRewrite") ?: false

            val result = withContext(Dispatchers.IO) {
                runContainerCommand(command, workDir, timeoutSec, enableRewrite)
            }
            CallToolResult(
                content = listOf(TextContent(result.output)),
                isError = !result.success
            )
        }

        server.addTool(
            name = "service_control",
            description = "Control the MaiBot daemon or clean stale runtime locks (requires allowServiceControl).",
            inputSchema = ToolSchema(
                properties = buildJsonObject {
                    put("action", buildJsonObject {
                        put("type", "string")
                        put("description", "One of: start, stop, restart, clean_locks")
                    })
                },
                required = listOf("action")
            ),
            toolAnnotations = ToolAnnotations(readOnlyHint = false, destructiveHint = false)
        ) { req ->
            recordToolCall("service_control")
            val cfg = McpPrefsStore.loadConfig(context)
            if (!cfg.allowServiceControl) {
                return@addTool mcpErr("Service control is disabled in MCP settings (allowServiceControl=false)")
            }
            val action = req.arguments.strArg("action")?.lowercase()?.trim()
            when (action) {
                "start", "stop", "restart" -> {
                    val message = hostBridge.controlService(action)
                    mcpOk(message)
                }
                "clean_locks" -> {
                    val removed = hostBridge.cleanStaleLocks()
                    mcpOk("Cleaned $removed stale runtime lock/socket artifacts.")
                }
                else -> mcpErr("Invalid action: $action (expected start, stop, restart, or clean_locks)")
            }
        }
    }

    private data class ExecResult(val success: Boolean, val output: String)

    private fun killExecTreeByMarker(execId: String) {
        val marker = "MAIBOT_MCP_EXEC_ID=$execId".toByteArray(StandardCharsets.US_ASCII)
        val myPid = Process.myPid()
        val myUid = Process.myUid()
        val procDirs = File("/proc").listFiles { f -> f.isDirectory && f.name.all { it.isDigit() } } ?: return
        for (dir in procDirs) {
            val pid = dir.name.toIntOrNull() ?: continue
            if (pid <= 1 || pid == myPid) continue
            try {
                if (Os.stat(dir.absolutePath).st_uid != myUid) continue
                if (ContainerRuntimeSpec.hasEnvironMarker(File(dir, "environ"), marker)) {
                    Os.kill(pid, OsConstants.SIGKILL)
                }
            } catch (_: Exception) {}
        }
    }

    private suspend fun runContainerCommand(
        command: String,
        workingDir: String,
        timeoutSec: Int,
        enableRewrite: Boolean
    ): ExecResult {
        val paths = hostBridge.getPaths()
        val runtimeBin = File(paths.binPath, "chroot-ng")
        if (!runtimeBin.exists()) {
            return ExecResult(false, "chroot-ng binary not found at ${runtimeBin.absolutePath}")
        }
        val execId = UUID.randomUUID().toString()
        val guestEnv = linkedMapOf(
            "HOME" to "/root",
            "PATH" to ContainerRuntimeSpec.GUEST_PATH,
            "MAIBOT_PROC_ROLE" to "mcp_exec",
            "MAIBOT_MCP_EXEC_ID" to execId,
            "TERM" to "xterm-256color",
            "LANG" to "C.UTF-8",
            "LC_ALL" to "C.UTF-8",
            "DEBIAN_FRONTEND" to "noninteractive",
            "GIT_TERMINAL_PROMPT" to "0",
            "TMPDIR" to "/tmp",
            "TEMP" to "/tmp",
            "TMP" to "/tmp"
        )
        val safeWorkDir = ContainerRuntimeSpec.shellQuoteSingle(workingDir)
        val wrappedCmd = "export PATH=${ContainerRuntimeSpec.GUEST_PATH}; " +
            "cd $safeWorkDir 2>/dev/null || cd /root 2>/dev/null || cd /; $command"
        val cmd = ContainerRuntimeSpec.buildChrootArgs(
            runtimeBinPath = runtimeBin.absolutePath,
            ubuntuPath = paths.ubuntuPath,
            tmpPath = paths.tmpPath,
            workingDir = workingDir,
            guestEnv = guestEnv,
            shellArgs = listOf("/bin/sh", "-c", wrappedCmd),
            enableRewrite = enableRewrite
        )

        val pb = ProcessBuilder(cmd)
        pb.environment().apply {
            put("TMPDIR", paths.tmpPath)
            put("MAIBOT_PROC_ROLE", "mcp_exec")
            put("MAIBOT_MCP_EXEC_ID", execId)
            put("TERM", "xterm-256color")
        }
        pb.redirectErrorStream(true)

        val proc = pb.start()
        val outputSb = StringBuilder()
        var outputTruncated = false
        val readerThread = Thread {
            try {
                val buf = CharArray(4096)
                proc.inputStream.bufferedReader(StandardCharsets.UTF_8).use { reader ->
                    while (true) {
                        val n = reader.read(buf)
                        if (n == -1) break
                        synchronized(outputSb) {
                            val remain = (128 * 1024) - outputSb.length
                            if (remain > 0) {
                                outputSb.append(buf, 0, minOf(n, remain))
                            } else {
                                outputTruncated = true
                            }
                        }
                    }
                }
            } catch (_: Exception) {}
        }.apply { start() }

        var exitCode: Int? = null
        try {
            val deadlineMs = System.currentTimeMillis() + timeoutSec * 1000L
            while (System.currentTimeMillis() < deadlineMs) {
                try {
                    exitCode = proc.exitValue()
                    break
                } catch (_: IllegalThreadStateException) {
                    delay(50)
                }
            }
        } finally {
            if (exitCode == null) {
                proc.destroyForcibly()
                killExecTreeByMarker(execId)
            }
        }

        if (exitCode == null) {
            readerThread.join(300L)
            val text = synchronized(outputSb) { outputSb.toString() }
            return ExecResult(false, "Command timed out after ${timeoutSec}s\n$text")
        }

        readerThread.join(500L)
        val text = synchronized(outputSb) {
            if (outputTruncated) "${outputSb}\n... [output truncated at 128KB]" else outputSb.toString()
        }
        return ExecResult(
            success = exitCode == 0,
            output = "exitCode=$exitCode\n$text"
        )
    }
}
