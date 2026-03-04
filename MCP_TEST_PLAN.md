# MCP Server — Manual E2E Test Plan

## Prerequisites

### 1. Publish locally (once)
```bash
cd /Users/denis.ambatenne/compose-hotreload-for-ai-pipeline/compose-hot-reload
./gradlew publishAllPublicationsToLocalRepository \
  :hot-reload-runtime-jvm:publishAllPublicationsToLocalRepository \
  :hot-reload-devtools:publishAllPublicationsToLocalRepository \
  :hot-reload-mcp-server:fatJar
```

### 2. Create JAR symlink (avoids `+` in filename)
```bash
ln -sf "$(pwd)/hot-reload-mcp-server/build/libs/hot-reload-mcp-server-1.1.0-mcp1-all.jar" /tmp/mcp.jar
```

### 3. Clear stale caches in the counter sample
```bash
cd samples/counter
rm -rf "~" app/build widgets/build .gradle
```

### 4. Start the counter sample (devtools disabled)
DevTools must be disabled because it runs a separate orchestration server that uses stale JARs and drops our new message types.

```bash
./gradlew :app:hotRunJvm --console=plain -Dcompose.reload.devToolsEnabled=false
```

Wait until you see a `.pid` file:
```bash
find . -path '*/build/*' -name '*.pid'
# Should print: ./app/build/run/jvmMain/jvmMain.pid
```

---

## Test Each Tool

Set the project root variable:
```bash
PROJECT="/Users/denis.ambatenne/compose-hotreload-for-ai-pipeline/compose-hot-reload/samples/counter"
```

### Test 1: `tools/list` — Verify all 7 tools
```bash
echo '{"jsonrpc":"2.0","id":1,"method":"tools/list","params":{}}' \
  | java -jar /tmp/mcp.jar 2>/dev/null \
  | python3 -c "import sys,json; [print(t['name']) for t in json.load(sys.stdin)['result']['tools']]"
```
**Expected:** 7 tool names printed:
```
hot_reload_get_ui_tree
hot_reload_get_errors
hot_reload_diff_ui
hot_reload_check_layout
hot_reload_run
hot_reload_stop
hot_reload_reset
```

### Test 2: `get_ui_tree` — Get the UI tree
```bash
echo "{\"jsonrpc\":\"2.0\",\"id\":2,\"method\":\"tools/call\",\"params\":{\"name\":\"hot_reload_get_ui_tree\",\"arguments\":{\"project_root\":\"$PROJECT\",\"timeout_seconds\":15}}}" \
  | java -jar /tmp/mcp.jar 2>/dev/null
```
**Expected:** JSON with `success: true`, `total_nodes: ~22`, window dimensions, and a `tree` array with nodes containing `name`, `role`, `text`, `bounds`.

**Note:** If you get a timeout, try running the command again — the first call after startup may race. The `onStart` fix should prevent this but if it persists, the app logs will show "UI tree: 22 nodes" confirming the handler works.

### Test 3: `get_errors` — Get structured errors (should be empty)
```bash
echo "{\"jsonrpc\":\"2.0\",\"id\":3,\"method\":\"tools/call\",\"params\":{\"name\":\"hot_reload_get_errors\",\"arguments\":{\"project_root\":\"$PROJECT\"}}}" \
  | java -jar /tmp/mcp.jar 2>/dev/null
```
**Expected:** `success: true`, `total_errors: 0`, empty arrays for `compile_errors`, `runtime_errors`, `reload_errors`.

### Test 4: `reset` — Reset composition state
```bash
echo "{\"jsonrpc\":\"2.0\",\"id\":4,\"method\":\"tools/call\",\"params\":{\"name\":\"hot_reload_reset\",\"arguments\":{\"project_root\":\"$PROJECT\",\"timeout_seconds\":10}}}" \
  | java -jar /tmp/mcp.jar 2>/dev/null
```
**Expected:** `success: true`, `reset_type: "clean"`. The counter app's UI state counters should reset to 0.

### Test 5: `check_layout` — Run layout checks
```bash
echo "{\"jsonrpc\":\"2.0\",\"id\":5,\"method\":\"tools/call\",\"params\":{\"name\":\"hot_reload_check_layout\",\"arguments\":{\"project_root\":\"$PROJECT\"}}}" \
  | java -jar /tmp/mcp.jar 2>/dev/null
```
**Expected:** `success: true`, `issues_count` with any detected layout issues (overflow, small tap targets, etc.), or 0 if the layout is clean.

### Test 6: `stop` — Stop the running app
```bash
echo "{\"jsonrpc\":\"2.0\",\"id\":6,\"method\":\"tools/call\",\"params\":{\"name\":\"hot_reload_stop\",\"arguments\":{\"project_root\":\"$PROJECT\"}}}" \
  | java -jar /tmp/mcp.jar 2>/dev/null
```
**Expected:** `success: true`, `pid: <number>`, `message: "Process <pid> stopped"`. The counter window should close.

### Test 7: `run` — Start app via MCP (after stop)
```bash
echo "{\"jsonrpc\":\"2.0\",\"id\":7,\"method\":\"tools/call\",\"params\":{\"name\":\"hot_reload_run\",\"arguments\":{\"project_root\":\"$PROJECT\",\"subproject\":\":app\",\"timeout_seconds\":120}}}" \
  | java -jar /tmp/mcp.jar 2>/dev/null
```
**Expected:** `success: true`, `pid`, `orchestration_port`, `log_file`. The counter window should open again.

**Note:** The `run` tool currently doesn't pass `-Dcompose.reload.devToolsEnabled=false`, so the started app will have devtools enabled. For `get_ui_tree` to work on the restarted app, you'd need to add that flag to the `run` tool or pass it via the Gradle config.

---

## Debugging Tips

### Check app-side logs
The app logs to the Gradle output. If running in background, check:
```bash
grep "McpHandler" /tmp/counter-*.log | tail -10
```
Key messages:
- `Starting MCP handlers` / `MCP handlers ready` — handlers registered
- `Received GetUITreeRequest` — request arrived
- `UI tree: 22 nodes` — tree built successfully
- `GetUITreeRequest failed` — error (check stack trace)

### Common issues
1. **Timeout on `get_ui_tree`/`get_errors`**: The `onStart` fix ensures the flow subscribes before sending. If still timing out, the message isn't reaching the handler — likely devtools is intercepting. Run with `-Dcompose.reload.devToolsEnabled=false`.

2. **"No running Hot Reload instance found"**: The PID file wasn't found. Check `find samples/counter -name '*.pid'`.

3. **Control characters in JSON**: The accessibility API may return text with special chars. Use `python3 -c "import re; ..."` to sanitize.

---

## Architecture Summary

```
MCP Server (stdio JSON-RPC)
  → connects to orchestration via PID file discovery
  → sends GetUITreeRequest / GetErrorsRequest
  → collects response via asFlow().onStart { sendBlocking() }.first()

Agent (premain → mcpHandlers.kt)
  → listens on orchestration.messages.withType<>().invokeOnValue
  → GetUITreeRequest: Window.getWindows() → accessibleContext → traverse on EDT
  → GetErrorsRequest: returns buffered errors from ErrorCollector
  → Passive: collects BuildTaskResult/ReloadClassesResult errors

Orchestration (TCP broadcast)
  → Server mode (no devtools): app IS the server
  → Client mode (with devtools): devtools is server, DROPS unknown messages
```

## Files Changed

| File | What |
|------|------|
| `hot-reload-orchestration/.../OrchestrationMessage.kt` | +4 message classes, +2 data classes |
| `hot-reload-orchestration/.../orchestrationMessageEncoders.kt` | +4 encoders |
| `hot-reload-orchestration/.../META-INF/services/...` | +4 encoder registrations |
| `hot-reload-agent/.../agent.kt` | +`launchMcpHandlers()` call |
| `hot-reload-agent/.../mcpHandlers.kt` | **NEW** — handlers for GetUITree, GetErrors, error collection |
| `hot-reload-mcp-server/` | **NEW MODULE** — MCP server with 7 tools |
| `settings.gradle.kts` | +`include(":hot-reload-mcp-server")` |
| `gradle.properties` | version → `1.1.0-mcp1` |
| `samples/counter/settings.gradle.kts` | version → `1.1.0-mcp1` |
