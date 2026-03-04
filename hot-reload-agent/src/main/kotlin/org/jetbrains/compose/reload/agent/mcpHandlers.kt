/*
 * Copyright 2024-2025 JetBrains s.r.o. and Compose Hot Reload contributors.
 * Use of this source code is governed by the Apache 2.0 license that can be found in the LICENSE file.
 */

package org.jetbrains.compose.reload.agent

import org.jetbrains.compose.reload.core.createLogger
import org.jetbrains.compose.reload.core.debug
import org.jetbrains.compose.reload.core.error
import org.jetbrains.compose.reload.core.info
import org.jetbrains.compose.reload.core.warn
import org.jetbrains.compose.reload.core.invokeOnValue
import org.jetbrains.compose.reload.core.withType
import org.jetbrains.compose.reload.orchestration.OrchestrationMessage
import org.jetbrains.compose.reload.orchestration.StructuredError
import org.jetbrains.compose.reload.orchestration.UITreeNode
import java.awt.Robot
import java.io.ByteArrayOutputStream
import java.util.concurrent.ConcurrentLinkedDeque
import java.util.concurrent.atomic.AtomicInteger
import javax.accessibility.AccessibleContext
import javax.accessibility.AccessibleText
import javax.imageio.ImageIO

private val logger = createLogger("McpHandlers")

// Error collection buffer
private const val MAX_ERRORS = 50
private val compileErrors = ConcurrentLinkedDeque<StructuredError>()
private val runtimeErrors = ConcurrentLinkedDeque<StructuredError>()
private val reloadErrors = ConcurrentLinkedDeque<StructuredError>()

private fun addError(deque: ConcurrentLinkedDeque<StructuredError>, error: StructuredError) {
    deque.addLast(error)
    while (deque.size > MAX_ERRORS) deque.pollFirst()
}

internal fun launchMcpHandlers() {
    logger.info("Starting MCP handlers")

    // GetUITreeRequest — build tree from accessibility API on EDT
    orchestration.messages.withType<OrchestrationMessage.GetUITreeRequest>().invokeOnValue { request ->
        logger.debug("Received GetUITreeRequest")
        try {
            val windows = java.awt.Window.getWindows()
            val targetWindow = windows.firstOrNull { it.isVisible }
            if (targetWindow == null) {
                OrchestrationMessage.UITreeResponse(
                    requestId = request.messageId, success = false,
                    errorMessage = "No visible window found",
                ).sendAsync()
                return@invokeOnValue
            }

            // Traverse accessibility tree — retry on ConcurrentModificationException
            var nodes = mutableListOf<UITreeNode>()
            var nextId = AtomicInteger(0)
            var lastError: Exception? = null
            for (attempt in 1..3) {
                try {
                    nodes = mutableListOf()
                    nextId = AtomicInteger(0)
                    val ctx = targetWindow.accessibleContext
                    if (ctx != null) {
                        traverseAccessible(ctx, nodes, nextId, 0, request.maxDepth)
                    }
                    lastError = null
                    break
                } catch (e: java.util.ConcurrentModificationException) {
                    lastError = e
                    logger.debug("ConcurrentModificationException on attempt $attempt, retrying...")
                    Thread.sleep(100)
                }
            }
            if (lastError != null) {
                logger.warn("Accessibility traversal failed after 3 attempts: ${lastError.message}")
            }

            logger.info("UI tree: ${nodes.size} nodes from ${targetWindow.javaClass.simpleName}")
            OrchestrationMessage.UITreeResponse(
                requestId = request.messageId, success = true,
                windowId = null,
                windowWidth = targetWindow.width,
                windowHeight = targetWindow.height,
                nodes = nodes, totalNodeCount = nodes.size,
            ).sendAsync()
        } catch (e: Exception) {
            logger.error("GetUITreeRequest failed", e)
            OrchestrationMessage.UITreeResponse(
                requestId = request.messageId, success = false,
                errorMessage = "Error: ${e.message}",
            ).sendAsync()
        }
    }

    // TakeScreenshotRequest — capture the visible window as a PNG screenshot
    orchestration.messages.withType<OrchestrationMessage.TakeScreenshotRequest>().invokeOnValue { request ->
        logger.debug("Received TakeScreenshotRequest")
        try {
            val windows = java.awt.Window.getWindows()
            val targetWindow = windows.firstOrNull { it.isVisible }
            if (targetWindow == null) {
                logger.warn("TakeScreenshotRequest: No visible window found")
                return@invokeOnValue
            }

            val bounds = targetWindow.bounds
            if (bounds.width <= 0 || bounds.height <= 0) {
                logger.warn("TakeScreenshotRequest: Window has zero size (${bounds.width}x${bounds.height})")
                return@invokeOnValue
            }

            val robot = Robot()
            val image = robot.createScreenCapture(bounds)

            val baos = ByteArrayOutputStream()
            ImageIO.write(image, "png", baos)

            logger.info("Screenshot captured: ${bounds.width}x${bounds.height}, ${baos.size()} bytes")
            OrchestrationMessage.Screenshot("png", baos.toByteArray()).sendAsync()
        } catch (e: Exception) {
            logger.error("TakeScreenshotRequest failed", e)
        }
    }

    // GetErrorsRequest
    orchestration.messages.withType<OrchestrationMessage.GetErrorsRequest>().invokeOnValue { request ->
        logger.debug("Received GetErrorsRequest")
        OrchestrationMessage.ErrorsResponse(
            requestId = request.messageId, success = true,
            compileErrors = compileErrors.toList(),
            runtimeErrors = runtimeErrors.toList(),
            reloadErrors = reloadErrors.toList(),
        ).sendAsync()
    }

    // Passive error collection
    orchestration.messages.withType<OrchestrationMessage.BuildTaskResult>().invokeOnValue { msg ->
        if (!msg.isSuccess) msg.failures.forEach { f ->
            val fileMatch = Regex("""(\S+\.kt):(\d+)""").find(f.description ?: "")
            addError(compileErrors, StructuredError(
                type = "compile", message = f.message,
                file = fileMatch?.groupValues?.get(1),
                lineNumber = fileMatch?.groupValues?.get(2)?.toIntOrNull(),
                stacktrace = f.description?.let { listOf(it) },
                timestamp = msg.endTime ?: System.currentTimeMillis(),
            ))
        }
    }

    orchestration.messages.withType<OrchestrationMessage.ReloadClassesResult>().invokeOnValue { msg ->
        if (!msg.isSuccess) addError(reloadErrors, StructuredError(
            type = "reload", message = msg.errorMessage,
            stacktrace = msg.errorStacktrace?.map { it.toString() },
            timestamp = System.currentTimeMillis(),
        ))
    }

    logger.info("MCP handlers ready")
}

private fun traverseAccessible(
    ctx: AccessibleContext, nodes: MutableList<UITreeNode>,
    nextId: AtomicInteger, depth: Int, maxDepth: Int?,
): Int? {
    if (maxDepth != null && depth > maxDepth) return null

    val nodeId = nextId.getAndIncrement()
    val childIds = mutableListOf<Int>()

    val role = ctx.accessibleRole?.toDisplayString() ?: "unknown"
    val name = ctx.accessibleName
    val text = readText(ctx)

    val component = ctx.accessibleComponent
    val bounds = component?.bounds

    // Traverse children
    for (i in 0 until ctx.accessibleChildrenCount) {
        val child = ctx.getAccessibleChild(i) ?: continue
        val childCtx = child.accessibleContext ?: continue
        val childId = traverseAccessible(childCtx, nodes, nextId, depth + 1, maxDepth)
        if (childId != null) childIds.add(childId)
    }

    val displayName = name ?: if (text != null) "Text" else role

    // Skip empty internal nodes
    if (displayName == "unknown" && text == null && childIds.isEmpty()) return null

    nodes.add(UITreeNode(
        id = nodeId,
        name = displayName,
        text = text,
        role = role,
        testTag = ctx.accessibleDescription,
        boundsX = bounds?.x,
        boundsY = bounds?.y,
        boundsWidth = bounds?.width,
        boundsHeight = bounds?.height,
        childIds = childIds,
    ))
    return nodeId
}

private fun readText(ctx: AccessibleContext): String? {
    val at = ctx.accessibleText ?: return null
    return try {
        val count = at.charCount
        if (count in 1..500) {
            buildString {
                for (i in 0 until count.coerceAtMost(200)) {
                    val c = at.getAtIndex(AccessibleText.CHARACTER, i)
                    if (c != null) append(c)
                }
            }.ifEmpty { null }
        } else null
    } catch (_: Exception) { null }
}
