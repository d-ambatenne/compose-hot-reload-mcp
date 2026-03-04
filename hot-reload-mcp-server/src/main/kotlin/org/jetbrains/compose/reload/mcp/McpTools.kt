/*
 * Copyright 2024-2025 JetBrains s.r.o. and Compose Hot Reload contributors.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE file.
 */

package org.jetbrains.compose.reload.mcp

import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.*
import org.jetbrains.compose.reload.core.PidFileInfo
import org.jetbrains.compose.reload.core.WindowId
import org.jetbrains.compose.reload.core.getOrNull
import org.jetbrains.compose.reload.orchestration.*
import kotlinx.coroutines.channels.ReceiveChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.TimeUnit
import kotlin.io.path.exists
import kotlin.io.path.isRegularFile
import kotlin.time.Duration.Companion.seconds

class McpTools {

    fun listTools(): JsonArray = buildJsonArray {
        add(toolSchema("hot_reload_get_ui_tree",
            "Take a screenshot of the running app and return it as base64 PNG. Also confirms the app is running and connected.",
            "project_root" to "string" to "Path to project root",
            "max_depth" to "integer" to "Max tree depth (default: unlimited)",
            "include_semantics" to "boolean" to "Include text/testTag/role (default: true)",
            "timeout_seconds" to "integer" to "Timeout (default: 15)"))
        add(toolSchema("hot_reload_get_errors",
            "Get errors from the app's log file. Returns compile errors (with file:line) and runtime exceptions.",
            "project_root" to "string" to "Path to project root",
            "timeout_seconds" to "integer" to "Timeout (default: 10)"))
        add(toolSchema("hot_reload_diff_ui",
            "Trigger a reload via Gradle and report success/failure with any compile errors. Use after editing source files.",
            "project_root" to "string" to "Path to project root",
            "reload_task" to "string" to "Gradle reload task (e.g. ':composeApp:hotReloadDesktopMain'). Auto-detected if omitted.",
            "timeout_seconds" to "integer" to "Max wait (default: 60)"))
        add(toolSchema("hot_reload_check_layout",
            "Take a screenshot and check the app's log for recent errors. Use for visual inspection of the running app.",
            "project_root" to "string" to "Path to project root",
            "min_tap_target_dp" to "integer" to "Min tap target size (default: 48)",
            "timeout_seconds" to "integer" to "Timeout (default: 15)"))
        add(toolSchema("hot_reload_run",
            "Start a Compose Hot Reload app via Gradle and wait for first UI render.",
            "project_root" to "string" to "Path to project root (required)",
            "task_name" to "string" to "Gradle task (default: hotRunJvm)",
            "auto_reload" to "boolean" to "Enable auto-reload (default: true)",
            "subproject" to "string" to "Subproject path, e.g. ':composeApp'",
            "main_class" to "string" to "Fully qualified main class (e.g. 'com.example.MainKt'). Required for KMP projects.",
            "timeout_seconds" to "integer" to "Startup timeout (default: 120)"))
        add(toolSchema("hot_reload_stop",
            "Stop a running Hot Reload app.",
            "project_root" to "string" to "Path to project root",
            "timeout_seconds" to "integer" to "Shutdown timeout (default: 15)"))
        add(toolSchema("hot_reload_reload",
            "Force recompile and reload the running app. Use after editing source files to push changes into the live app. Runs the Gradle reload task directly.",
            "project_root" to "string" to "Path to project root",
            "reload_task" to "string" to "Explicit Gradle reload task (e.g. ':composeApp:hotReloadDesktopMain'). Auto-detected from PID file if omitted.",
            "timeout_seconds" to "integer" to "Max wait for reload to complete (default: 60)"))
        add(toolSchema("hot_reload_reset",
            "Reset Compose state — clears remembered values, triggers full recomposition.",
            "project_root" to "string" to "Path to project root",
            "retry_failed" to "boolean" to "Retry failed compositions instead of full reset (default: false)",
            "timeout_seconds" to "integer" to "Timeout (default: 15)"))
    }

    suspend fun callTool(name: String, args: JsonObject): JsonObject = when (name) {
        "hot_reload_get_ui_tree" -> getUITree(args)
        "hot_reload_get_errors" -> getErrors(args)
        "hot_reload_diff_ui" -> diffUI(args)
        "hot_reload_check_layout" -> checkLayout(args)
        "hot_reload_run" -> runApp(args)
        "hot_reload_reload" -> reloadApp(args)
        "hot_reload_stop" -> stopApp(args)
        "hot_reload_reset" -> resetApp(args)
        else -> buildJsonObject { put("error", "Unknown tool: $name") }
    }

    // --- Shared helpers ---

    private fun findPidFile(root: Path): Path? = findPidFiles(root).firstOrNull()

    private fun findPidFiles(root: Path): List<Path> {
        val result = mutableListOf<Path>()
        fun scanBuild(dir: Path) {
            val build = dir.resolve("build")
            if (build.exists()) {
                Files.walk(build).filter { it.isRegularFile() && it.fileName.toString().endsWith(".pid") }.forEach { result.add(it) }
            }
        }
        scanBuild(root)
        if (root.exists() && Files.isDirectory(root)) {
            Files.list(root).use { entries ->
                entries.filter { Files.isDirectory(it) }.forEach { scanBuild(it) }
            }
        }
        return result
    }

    private suspend fun connectToApp(root: Path): Pair<OrchestrationHandle, PidFileInfo> {
        val pidFile = findPidFile(root) ?: error("No running Hot Reload instance found. Start the app first.")
        val info = PidFileInfo(pidFile).getOrNull() ?: error("Failed to read PID file: $pidFile")
        val port = info.orchestrationPort ?: error("No orchestration port in PID file")
        // connectOrchestrationClient already completes the full handshake (Introduction + ClientConnected)
        val client = connectOrchestrationClient(OrchestrationClientRole.Tooling, port).getOrNull()
            ?: error("Failed to connect to orchestration on port $port")
        return client to info
    }

    // --- Tool: get_ui_tree ---

    private suspend fun getUITree(args: JsonObject): JsonObject {
        val root = Paths.get(args.str("project_root") ?: System.getProperty("user.dir"))
        val timeout = args.int("timeout_seconds") ?: 15
        return try {
            val (client, info) = connectToApp(root)
            // Send a screenshot request (uses existing, proven TakeScreenshotRequest)
            client.sendBlocking(OrchestrationMessage.TakeScreenshotRequest())
            val screenshot = try {
                withTimeout(timeout.seconds) {
                    client.asFlow()
                        .onStart { /* already sent above */ }
                        .first { it is OrchestrationMessage.Screenshot } as OrchestrationMessage.Screenshot
                }
            } catch (_: Exception) { null }

            buildJsonObject {
                put("success", true)
                put("pid", info.pid)
                put("orchestration_port", info.orchestrationPort)
                if (screenshot != null) {
                    put("has_screenshot", true)
                    put("screenshot_format", screenshot.format)
                    put("screenshot_size_bytes", screenshot.data.size)
                    put("screenshot_base64", java.util.Base64.getEncoder().encodeToString(screenshot.data))
                } else {
                    put("has_screenshot", false)
                }
                put("note", "UI tree via accessibility API is not available in this version. Use the screenshot to understand the UI. The app is running and connected via orchestration.")
            }
        } catch (e: Exception) { jsonErr("Failed to get UI info: ${e.message}") }
    }

    // --- Tool: get_errors ---

    private suspend fun getErrors(args: JsonObject): JsonObject {
        val root = Paths.get(args.str("project_root") ?: System.getProperty("user.dir"))
        return try {
            // Read errors from the app's log file — reliable without orchestration
            val logFile = findLogFile(root)
            if (logFile == null) return jsonErr("No log file found. Is the app running?")

            val lines = Files.readAllLines(logFile)
            val errors = lines.filter { line ->
                line.contains("error", ignoreCase = true) ||
                    line.contains("FAILED") ||
                    line.contains("Exception") ||
                    line.contains("e: file:")
            }.takeLast(50)

            val compileErrors = errors.filter { it.contains("e: file:") || it.contains("Compilation error") }
            val runtimeErrors = errors.filter { it.contains("Exception") && !it.contains("e: file:") }

            buildJsonObject {
                put("success", true)
                put("total_errors", errors.size)
                put("compile_errors", buildJsonArray {
                    compileErrors.forEach { add(buildJsonObject {
                        put("type", "compile")
                        put("message", it.trim())
                        // Try to extract file:line
                        val match = Regex("""e: file://(.+\.kt):(\d+)""").find(it)
                        match?.let { m ->
                            put("file", m.groupValues[1])
                            put("line", m.groupValues[2].toIntOrNull() ?: 0)
                        }
                    }) }
                })
                put("runtime_errors", buildJsonArray {
                    runtimeErrors.forEach { add(buildJsonObject {
                        put("type", "runtime")
                        put("message", it.trim())
                    }) }
                })
                put("log_file", logFile.toAbsolutePath().toString())
            }
        } catch (e: Exception) { jsonErr("Failed to get errors: ${e.message}") }
    }

    private fun findLogFile(root: Path): Path? {
        // Look for .chr.log or .mcp.log files
        val candidates = mutableListOf<Path>()
        fun scan(dir: Path) {
            if (!dir.exists()) return
            try {
                Files.walk(dir).filter { it.isRegularFile() && (it.fileName.toString().endsWith(".chr.log") || it.fileName.toString().endsWith(".mcp.log")) }
                    .forEach { candidates.add(it) }
            } catch (_: Exception) {}
        }
        scan(root.resolve("build"))
        // Also check subproject builds
        if (root.exists() && Files.isDirectory(root)) {
            Files.list(root).use { entries ->
                entries.filter { Files.isDirectory(it) }.forEach { scan(it.resolve("build")) }
            }
        }
        return candidates.maxByOrNull { it.toFile().lastModified() }
    }

    // --- Tool: diff_ui ---

    private suspend fun diffUI(args: JsonObject): JsonObject {
        val root = Paths.get(args.str("project_root") ?: System.getProperty("user.dir"))
        val timeout = args.int("timeout_seconds") ?: 60
        return try {
            // Use hot_reload_reload (Gradle) to trigger the reload, then check errors
            val reloadTask = args.str("reload_task") ?: findReloadTask(root)
                ?: return jsonErr("No reload task found. Pass 'reload_task' explicitly.")

            val gradlew = root.resolve("gradlew")
            if (!gradlew.exists()) return jsonErr("gradlew not found")

            val cmd = listOf(gradlew.toAbsolutePath().toString(), reloadTask, "--console=plain")
            val pb = ProcessBuilder(cmd).directory(root.toAbsolutePath().toFile()).redirectErrorStream(true)
            val process = pb.start()
            val output = StringBuilder()
            val readerThread = Thread { process.inputStream.bufferedReader().forEachLine { output.appendLine(it) } }
            readerThread.isDaemon = true; readerThread.start()
            val finished = process.waitFor(timeout.toLong(), TimeUnit.SECONDS)
            if (!finished) { process.destroyForcibly(); return jsonErr("Reload timed out after ${timeout}s") }

            val exitCode = process.exitValue()
            val outputStr = output.toString()
            val errors = outputStr.lines().filter { it.contains("e: file:") || it.contains("FAILED") }

            buildJsonObject {
                put("success", exitCode == 0)
                put("reload_exit_code", exitCode)
                put("task", reloadTask)
                if (exitCode == 0) {
                    put("message", "Reload completed successfully. UI has been updated with your changes.")
                } else {
                    put("error", "Reload failed")
                    put("compile_errors", buildJsonArray { errors.forEach { add(JsonPrimitive(it.trim())) } })
                    put("output_tail", outputStr.lines().takeLast(15).joinToString("\n"))
                }
            }
        } catch (e: Exception) { jsonErr("Failed to diff UI: ${e.message}") }
    }

    // --- Tool: check_layout ---

    private suspend fun checkLayout(args: JsonObject): JsonObject {
        val root = Paths.get(args.str("project_root") ?: System.getProperty("user.dir"))
        val timeout = args.int("timeout_seconds") ?: 15
        return try {
            // Take a screenshot for visual inspection
            val (client, _) = connectToApp(root)
            client.sendBlocking(OrchestrationMessage.TakeScreenshotRequest())
            val screenshot = try {
                withTimeout(timeout.seconds) {
                    client.asFlow().first { it is OrchestrationMessage.Screenshot } as OrchestrationMessage.Screenshot
                }
            } catch (_: Exception) { null }

            // Check for errors in logs
            val logFile = findLogFile(root)
            val recentErrors = if (logFile != null) {
                Files.readAllLines(logFile).takeLast(100)
                    .filter { it.contains("Exception") || it.contains("error", ignoreCase = true) }
                    .takeLast(10)
            } else emptyList()

            buildJsonObject {
                put("success", true)
                if (screenshot != null) {
                    put("has_screenshot", true)
                    put("screenshot_base64", java.util.Base64.getEncoder().encodeToString(screenshot.data))
                }
                put("recent_errors", buildJsonArray { recentErrors.forEach { add(JsonPrimitive(it.trim())) } })
                put("note", "Layout analysis based on accessibility tree is not available in this version. Use the screenshot for visual inspection.")
            }
        } catch (e: Exception) { jsonErr("Failed to check layout: ${e.message}") }
    }

    // --- Tool: run ---

    private suspend fun runApp(args: JsonObject): JsonObject {
        val root = Paths.get(args.str("project_root") ?: System.getProperty("user.dir"))
        val task = args.str("task_name") ?: "hotRunJvm"
        val auto = args.bool("auto_reload") ?: true
        val sub = args.str("subproject")
        val mainClass = args.str("main_class")
        val timeout = args.int("timeout_seconds") ?: 120
        return try {
            if (findPidFile(root) != null) return jsonErr("An instance is already running. Use hot_reload_stop first.")
            val gradlew = root.resolve("gradlew")
            if (!gradlew.exists()) return jsonErr("gradlew not found at $gradlew")
            val fullTask = if (sub != null) "$sub:$task" else task
            val cmd = mutableListOf(gradlew.toAbsolutePath().toString(), fullTask, "--console=plain")
            if (auto) cmd.add("--autoReload")
            if (mainClass != null) cmd.add("-PmainClass=$mainClass")
            val logDir = root.resolve("build").resolve("hot-reload"); Files.createDirectories(logDir)
            val logFile = logDir.resolve("$task.mcp.log")
            val absRoot = root.toAbsolutePath().toFile()
            val pb = ProcessBuilder(cmd)
            pb.directory(absRoot)
            pb.redirectErrorStream(true)
            pb.redirectOutput(ProcessBuilder.Redirect.to(logFile.toFile()))
            val process = pb.start()
            val start = System.currentTimeMillis(); var pidFile: Path? = null
            while (System.currentTimeMillis() - start < timeout * 1000L) {
                delay(2000)
                pidFile = findPidFile(root)
                if (pidFile != null) break
                // Early failure detection: check if process died
                if (!process.isAlive) {
                    val tail = try { Files.readAllLines(logFile).takeLast(20).joinToString("\n") } catch (_: Exception) { "no log" }
                    return jsonErr("Gradle process exited with code ${process.exitValue()}. Last log:\n$tail")
                }
            }
            if (pidFile == null) {
                val tail = try { Files.readAllLines(logFile).takeLast(10).joinToString("\n") } catch (_: Exception) { "" }
                return jsonErr("Timeout after ${timeout}s waiting for app startup. Log tail:\n$tail")
            }
            val info = PidFileInfo(pidFile).getOrNull() ?: return jsonErr("Cannot read PID file")
            buildJsonObject {
                put("success", true)
                put("pid", info.pid)
                put("orchestration_port", info.orchestrationPort)
                put("log_file", logFile.toAbsolutePath().toString())
            }
        } catch (e: Exception) { jsonErr("Failed to start app: ${e.message}") }
    }

    // --- Tool: reload ---

    private suspend fun reloadApp(args: JsonObject): JsonObject {
        val root = Paths.get(args.str("project_root") ?: System.getProperty("user.dir"))
        val timeout = args.int("timeout_seconds") ?: 60
        return try {
            // Run the Gradle reload task directly — this is the reliable approach.
            // The orchestration RecompileRequest only works when devtools/recompiler is listening.
            val gradlew = root.resolve("gradlew")
            if (!gradlew.exists()) return jsonErr("gradlew not found at $gradlew")

            // Find the reload task name
            val reloadTask = args.str("reload_task") ?: findReloadTask(root)
                ?: return jsonErr("No hot reload task found. Pass 'reload_task' explicitly (e.g. ':composeApp:hotReloadDesktopMain').")

            val cmd = listOf(gradlew.toAbsolutePath().toString(), reloadTask, "--console=plain")
            val absRoot = root.toAbsolutePath().toFile()
            val pb = ProcessBuilder(cmd)
            pb.directory(absRoot)
            pb.redirectErrorStream(true)

            val startTime = System.currentTimeMillis()
            val process = pb.start()

            // Read output in background
            val output = StringBuilder()
            val reader = process.inputStream.bufferedReader()
            val readerThread = Thread {
                reader.forEachLine { line -> output.appendLine(line) }
            }
            readerThread.isDaemon = true
            readerThread.start()

            // Wait for process to finish
            val finished = process.waitFor(timeout.toLong(), TimeUnit.SECONDS)
            val elapsed = System.currentTimeMillis() - startTime

            if (!finished) {
                process.destroyForcibly()
                return jsonErr("Reload timed out after ${timeout}s")
            }

            val exitCode = process.exitValue()
            val outputStr = output.toString()
            val success = exitCode == 0

            // Extract key info from output
            val errors = outputStr.lines().filter { it.contains("error:", ignoreCase = true) || it.contains("FAILED") }

            buildJsonObject {
                put("success", success)
                put("exit_code", exitCode)
                put("duration_ms", elapsed)
                put("task", reloadTask)
                if (success) {
                    put("message", "Reload completed in ${elapsed}ms")
                } else {
                    put("error", if (errors.isNotEmpty()) errors.joinToString("\n") else "Reload failed (exit code $exitCode)")
                    put("output_tail", outputStr.lines().takeLast(15).joinToString("\n"))
                }
            }
        } catch (e: Exception) { jsonErr("Failed to reload: ${e.message}") }
    }

    private fun findReloadTask(root: Path): String? {
        // Search for PID file to determine the task name pattern
        val pidFile = findPidFile(root)
        if (pidFile != null) {
            // PID file path reveals the compilation: e.g., build/run/jvmMain/jvmMain.pid → hotReloadJvmMain
            // or build/run/desktopMain/desktopMain.pid → hotReloadDesktopMain
            val pidName = pidFile.fileName.toString().removeSuffix(".pid")
            val parentDir = pidFile.parent?.fileName?.toString()
            if (parentDir != null) {
                // Try to derive subproject from path
                val relPath = root.relativize(pidFile).toString()
                val subproject = relPath.split("/").firstOrNull { it != "build" && it != "run" && it != parentDir && it != pidName + ".pid" }
                val taskPrefix = if (subproject != null && subproject != root.fileName.toString()) ":$subproject:" else ""
                return "${taskPrefix}hotReload${parentDir.replaceFirstChar { it.uppercase() }}"
            }
        }
        // Fallback: try common task names with subprojects
        for (sub in listOf("", ":composeApp", ":app")) {
            for (target in listOf("DesktopMain", "JvmMain")) {
                val task = "${sub}:hotReload$target".removePrefix(":")
                // We can't easily check if task exists without running Gradle, so use PID file heuristic above
            }
        }
        return null
    }

    // --- Tool: stop ---

    private suspend fun stopApp(args: JsonObject): JsonObject {
        val root = Paths.get(args.str("project_root") ?: System.getProperty("user.dir"))
        val timeout = args.int("timeout_seconds") ?: 15
        return try {
            val (client, info) = connectToApp(root)
            val pid = info.pid ?: return jsonErr("No PID found")
            client.sendBlocking(OrchestrationMessage.ShutdownRequest(reason = "MCP: stop", pid = pid))
            val ph = ProcessHandle.of(pid).orElse(null)
            if (ph != null) try { ph.onExit().get(timeout.toLong(), TimeUnit.SECONDS) } catch (_: Exception) { ph.destroyForcibly() }
            buildJsonObject { put("success", true); put("pid", pid); put("message", "Process $pid stopped") }
        } catch (e: Exception) { jsonErr("Failed to stop: ${e.message}") }
    }

    // --- Tool: reset ---

    private suspend fun resetApp(args: JsonObject): JsonObject {
        val root = Paths.get(args.str("project_root") ?: System.getProperty("user.dir"))
        val retryFailed = args.bool("retry_failed") ?: false
        val timeout = args.int("timeout_seconds") ?: 15
        return try {
            val (client, _) = connectToApp(root)
            val msg: OrchestrationMessage = if (retryFailed) OrchestrationMessage.RetryFailedCompositionRequest() else OrchestrationMessage.CleanCompositionRequest()
            client.sendBlocking(msg)
            val rendered = try {
                withTimeout(timeout.seconds) { client.asFlow().filter { it is OrchestrationMessage.UIRendered }.first() as OrchestrationMessage.UIRendered }
            } catch (_: Exception) { null }
            buildJsonObject { put("success", true); put("reset_type", if (retryFailed) "retry_failed" else "clean"); put("ui_rendered", rendered != null); rendered?.let { put("iteration", it.iteration) } }
        } catch (e: Exception) { jsonErr("Failed to reset: ${e.message}") }
    }

    // --- Utilities ---

    private fun jsonErr(msg: String) = buildJsonObject { put("error", msg) }
    private fun issue(type: String, severity: String, node: String, source: String, desc: String) = buildJsonObject {
        put("type", type); put("severity", severity); put("node", node); put("source", source); put("description", desc)
    }
    private fun overlap(a: UITreeNode, b: UITreeNode): Boolean {
        val ax = a.boundsX ?: return false; val ay = a.boundsY ?: return false; val aw = a.boundsWidth ?: return false; val ah = a.boundsHeight ?: return false
        val bx = b.boundsX ?: return false; val by = b.boundsY ?: return false; val bw = b.boundsWidth ?: return false; val bh = b.boundsHeight ?: return false
        return ax < bx + bw && ax + aw > bx && ay < by + bh && ay + ah > by
    }
    private fun encodeErrors(errors: List<StructuredError>) = buildJsonArray {
        errors.forEach { e -> add(buildJsonObject {
            put("type", e.type); e.message?.let { put("message", it) }; e.file?.let { put("file", it) }
            e.lineNumber?.let { put("line", it) }; e.timestamp?.let { put("timestamp", it) }
            e.stacktrace?.let { st -> put("stacktrace", buildJsonArray { st.forEach { add(JsonPrimitive(it)) } }) }
        }) }
    }
    private fun toolSchema(name: String, desc: String, vararg params: Pair<Pair<String, String>, String>) = buildJsonObject {
        put("name", name); put("description", desc)
        put("inputSchema", buildJsonObject {
            put("type", "object")
            put("properties", buildJsonObject {
                params.forEach { (nameType, description) ->
                    put(nameType.first, buildJsonObject { put("type", nameType.second); put("description", description) })
                }
            })
        })
    }
    private fun JsonObject.str(key: String) = this[key]?.jsonPrimitive?.content
    private fun JsonObject.int(key: String) = this[key]?.jsonPrimitive?.intOrNull
    private fun JsonObject.bool(key: String) = this[key]?.jsonPrimitive?.booleanOrNull
}
