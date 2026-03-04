/*
 * Copyright 2024-2025 JetBrains s.r.o. and Compose Hot Reload contributors.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE file.
 */

package org.jetbrains.compose.reload.mcp

import kotlinx.serialization.json.*
import java.io.BufferedReader
import java.io.InputStreamReader
import java.io.PrintWriter
import kotlinx.coroutines.runBlocking

private val json = Json { ignoreUnknownKeys = true }
private val tools = McpTools()

fun main() {
    val reader = BufferedReader(InputStreamReader(System.`in`))
    val writer = PrintWriter(System.out, true)

    while (true) {
        val line = reader.readLine() ?: break
        if (line.isBlank()) continue

        try {
            val request = json.parseToJsonElement(line).jsonObject
            val id = request["id"]
            val method = request["method"]?.jsonPrimitive?.content
            val params = request["params"]?.jsonObject

            // Notifications (no id) — skip
            if (id == null) continue

            val result: JsonElement = when (method) {
                "initialize" -> buildJsonObject {
                    put("protocolVersion", "2024-11-05")
                    put("capabilities", buildJsonObject { put("tools", buildJsonObject {}) })
                    put("serverInfo", buildJsonObject {
                        put("name", "compose-hot-reload-mcp")
                        put("version", "1.0.0")
                    })
                }
                "tools/list" -> buildJsonObject {
                    put("tools", tools.listTools())
                }
                "tools/call" -> {
                    val toolName = params?.get("name")?.jsonPrimitive?.content ?: ""
                    val arguments = params?.get("arguments")?.jsonObject ?: buildJsonObject {}
                    val toolResult = runBlocking { tools.callTool(toolName, arguments) }
                    buildJsonObject {
                        put("content", buildJsonArray {
                            add(buildJsonObject {
                                put("type", "text")
                                put("text", json.encodeToString(JsonElement.serializer(), toolResult))
                            })
                        })
                    }
                }
                "notifications/initialized" -> continue
                else -> buildJsonObject {
                    put("error", buildJsonObject {
                        put("code", -32601)
                        put("message", "Method not found: $method")
                    })
                }
            }

            val response = buildJsonObject {
                put("jsonrpc", "2.0")
                put("id", id)
                put("result", result)
            }
            writer.println(json.encodeToString(JsonElement.serializer(), response))
        } catch (e: Exception) {
            // Silently skip malformed input
            System.err.println("MCP error: ${e.message}")
        }
    }
}
