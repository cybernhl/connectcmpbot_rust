/*
 * ConnectBot Terminal
 * Copyright 2025 Kenny Root
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package org.connectbot.terminal

import androidx.compose.foundation.layout.Box
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.text
import androidx.compose.ui.text.AnnotatedString
import kotlinx.coroutines.delay

/**
 * Invisible live region that announces new terminal output to screen readers.
 */
@Composable
internal fun LiveOutputRegion(
    screenState: TerminalScreenState,
    enabled: Boolean = true,
    debounceMs: Long = 300L,
    linesToMonitor: Int = 3,
    modifier: Modifier = Modifier
) {
    val snapshot = screenState.snapshot

    var lastAnnouncedText by remember { mutableStateOf("") }
    var pendingText by remember { mutableStateOf("") }

    LaunchedEffect(snapshot.lines, enabled) {
        if (!enabled) return@LaunchedEffect

        val recentLines = snapshot.lines.takeLast(linesToMonitor)
        val currentText = recentLines.joinToString("\n") { it.text }

        if (currentText != lastAnnouncedText) {
            pendingText = currentText
            delay(debounceMs)
            lastAnnouncedText = pendingText
        }
    }

    Box(
        modifier = modifier.semantics {
            liveRegion = LiveRegionMode.Polite
            text = AnnotatedString(lastAnnouncedText)
        }
    )
}
