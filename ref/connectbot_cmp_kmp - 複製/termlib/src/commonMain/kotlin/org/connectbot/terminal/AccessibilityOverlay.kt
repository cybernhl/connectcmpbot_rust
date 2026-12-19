/*
 * ConnectBot Terminal
 * Copyright 2025 Kenny Root
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package org.connectbot.terminal

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.launch

/**
 * Invisible overlay that provides semantic structure for screen readers.
 */
@Composable
internal fun AccessibilityOverlay(
    screenState: TerminalScreenState,
    charHeight: Float,
    lazyListState: LazyListState = rememberLazyListState(),
    modifier: Modifier = Modifier,
    onToggleReviewMode: () -> Unit = {},
    isReviewMode: Boolean = false,
) {
    val density = LocalDensity.current
    val clipboardManager = LocalClipboardManager.current
    val coroutineScope = rememberCoroutineScope()

    val announcementText = remember { mutableStateOf("") }
    val announcementCounter = remember { mutableIntStateOf(0) }

    val allLines by remember(screenState) {
        derivedStateOf { screenState.snapshot.scrollback + screenState.snapshot.lines }
    }

    LaunchedEffect(screenState.scrollbackPosition) {
        if (!lazyListState.isScrollInProgress) {
            val targetIndex = screenState.snapshot.scrollback.size - screenState.scrollbackPosition
            if (targetIndex >= 0 && targetIndex < allLines.size) {
                lazyListState.scrollToItem(targetIndex)
            }
        }
    }

    val counter = announcementCounter.intValue
    if (counter > 0) {
        Box(
            modifier = Modifier
                .height(with(density) { 0.dp })
                .semantics {
                    contentDescription = announcementText.value
                    liveRegion = LiveRegionMode.Polite
                },
        )
    }

    LazyColumn(
        state = lazyListState,
        modifier = modifier,
        userScrollEnabled = false,
    ) {
        items(
            count = allLines.size,
            key = { index -> allLines[index].row to allLines[index].lastModified },
        ) { index ->
            val line = allLines[index]
            val isCurrentlyFocused = isReviewMode &&
                lazyListState.firstVisibleItemIndex == index

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(with(density) { charHeight.toDp() })
                    .then(
                        if (isCurrentlyFocused) {
                            Modifier.background(Color(0x1A4CAF50))
                        } else {
                            Modifier
                        },
                    )
                    .semantics {
                        if (line.semanticSegments.isEmpty() ||
                            line.semanticSegments.all { it.semanticType == SemanticType.DEFAULT }
                        ) {
                            text = AnnotatedString(line.text)
                        } else {
                            text = buildSemanticAnnotatedString(line)
                        }

                        customActions = buildList {
                            add(
                                CustomAccessibilityAction("Copy Line") {
                                    clipboardManager.setText(buildAnnotatedString { append(line.text) })
                                    true
                                },
                            )

                            add(
                                CustomAccessibilityAction("Read Last Output") {
                                    val outputText = getLastCommandOutput(allLines)
                                    if (outputText != null) {
                                        announcementText.value = outputText
                                        announcementCounter.intValue++
                                        true
                                    } else {
                                        false
                                    }
                                },
                            )

                            add(
                                CustomAccessibilityAction("Jump to Next Prompt") {
                                    coroutineScope.launch {
                                        val nextPromptIndex = findNextLineWithSegmentType(
                                            allLines,
                                            currentIndex = index,
                                            semanticType = SemanticType.PROMPT,
                                            forward = true,
                                        )
                                        if (nextPromptIndex != -1) {
                                            lazyListState.animateScrollToItem(nextPromptIndex)
                                        }
                                    }
                                    true
                                },
                            )

                            add(
                                CustomAccessibilityAction("Jump to Previous Prompt") {
                                    coroutineScope.launch {
                                        val prevPromptIndex = findNextLineWithSegmentType(
                                            allLines,
                                            currentIndex = index,
                                            semanticType = SemanticType.PROMPT,
                                            forward = false,
                                        )
                                        if (prevPromptIndex != -1) {
                                            lazyListState.animateScrollToItem(prevPromptIndex)
                                        }
                                    }
                                    true
                                },
                            )

                            if (line.getSegmentsOfType(SemanticType.COMMAND_OUTPUT).isNotEmpty()) {
                                add(
                                    CustomAccessibilityAction("Jump to Next Output") {
                                        coroutineScope.launch {
                                            val nextOutputIndex = findNextLineWithSegmentType(
                                                allLines,
                                                currentIndex = index,
                                                semanticType = SemanticType.COMMAND_OUTPUT,
                                                forward = true,
                                            )
                                            if (nextOutputIndex != -1) {
                                                lazyListState.animateScrollToItem(nextOutputIndex)
                                            }
                                        }
                                        true
                                    },
                                )
                            }
                        }
                    },
            )
        }
    }
}

private fun buildSemanticAnnotatedString(line: TerminalLine): AnnotatedString = buildAnnotatedString {
    var lastEndCol = 0

    for (segment in line.semanticSegments.sortedBy { it.startCol }) {
        if (segment.startCol > lastEndCol) {
            val gapText = line.text.substring(
                lastEndCol,
                segment.startCol.coerceAtMost(line.text.length),
            )
            append(gapText)
        }

        val segmentText = line.text.substring(
            segment.startCol.coerceAtMost(line.text.length),
            segment.endCol.coerceAtMost(line.text.length),
        )

        when (segment.semanticType) {
            SemanticType.PROMPT -> {
                append("Prompt: ")
                append(segmentText)
            }

            SemanticType.COMMAND_INPUT -> {
                append("Command: ")
                append(segmentText)
            }

            SemanticType.COMMAND_OUTPUT -> {
                append("Output: ")
                append(segmentText)
            }

            SemanticType.COMMAND_FINISHED -> {
                val exitCode = segment.metadata
                if (exitCode != null) {
                    append("Command finished with exit code $exitCode")
                } else {
                    append("Command finished")
                }
            }

            SemanticType.ANNOTATION -> {
                append("Annotation: ")
                append(segmentText)
            }

            SemanticType.HYPERLINK -> {
                append("Link: ")
                append(segmentText)
                val url = segment.metadata
                if (url != null) {
                    append(", URL: ")
                    append(url)
                }
            }

            SemanticType.DEFAULT -> append(segmentText)
        }

        if (segment != line.semanticSegments.last()) {
            append(" ")
        }

        lastEndCol = segment.endCol
    }

    if (lastEndCol < line.text.length) {
        val remainingText = line.text.substring(lastEndCol)
        append(remainingText)
    }
}

internal fun getLastCommandOutput(lines: List<TerminalLine>): String? {
    var finishedIndex = -1
    var finishedPromptId = -1
    for (i in lines.indices.reversed()) {
        val segments = lines[i].getSegmentsOfType(SemanticType.COMMAND_FINISHED)
        if (segments.isNotEmpty()) {
            finishedIndex = i
            finishedPromptId = segments.first().promptId
            break
        }
    }
    if (finishedIndex < 0) return null

    var inputIndex = -1
    for (i in (0 until finishedIndex).reversed()) {
        val segments = lines[i].getSegmentsOfType(SemanticType.COMMAND_INPUT)
        if (segments.any { it.promptId == finishedPromptId }) {
            inputIndex = i
            break
        }
    }
    if (inputIndex < 0) return null

    val outputStart = inputIndex + 1
    val outputEnd = finishedIndex - 1
    if (outputStart > outputEnd) return null

    val outputText = (outputStart..outputEnd)
        .map { lines[it].text.trimEnd() }
        .joinToString("\n")
        .trimEnd()

    return outputText.ifEmpty { null }
}

private fun findNextLineWithSegmentType(
    lines: List<TerminalLine>,
    currentIndex: Int,
    semanticType: SemanticType,
    forward: Boolean,
): Int {
    val range = if (forward) {
        (currentIndex + 1 until lines.size)
    } else {
        (currentIndex - 1 downTo 0)
    }

    for (i in range) {
        if (lines[i].getSegmentsOfType(semanticType).isNotEmpty()) {
            return i
        }
    }

    return -1
}
