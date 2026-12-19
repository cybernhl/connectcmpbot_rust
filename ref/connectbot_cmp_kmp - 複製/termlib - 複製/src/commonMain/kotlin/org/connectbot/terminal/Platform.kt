/*
 * ConnectBot Terminal
 * Copyright 2025 Kenny Root
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package org.connectbot.terminal

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier

/**
 * Returns the current time in nanoseconds.
 */
internal expect fun now(): Long

/**
 * Returns the current time in milliseconds.
 */
internal expect fun currentTimeMillis(): Long

internal expect fun isCombiningCharacter(char: Char): Boolean
internal expect fun isFullwidthCharacter(char: Char): Boolean
internal expect fun isFullwidthCodepoint(codepoint: Int): Boolean

internal expect fun postToMainThread(block: () -> Unit)
internal expect fun postFrameCallback(block: () -> Unit)

internal expect fun logE(tag: String, message: String)
internal expect fun logD(tag: String, message: String)

/**
 * Normalizes string to NFC form.
 */
internal expect fun normalizeNfc(text: String): String

internal expect val isAndroid: Boolean

/**
 * Default Unicode character lookup for the platform.
 */
internal expect val defaultUnicodeCharLookup: (deviceId: Int, keyCode: Int, metaState: Int) -> Int

internal data class EventModifierState(
    val alt: Boolean,
    val stripAltGr: Boolean,
)

internal expect fun resolveEventModifierState(event: androidx.compose.ui.input.key.KeyEvent, rightAltMode: RightAltMode): EventModifierState

internal expect fun getCharactersFromKeyEvent(event: androidx.compose.ui.input.key.KeyEvent): String?

@Composable
internal expect fun TerminalIme(
    enabled: Boolean,
    keyboardHandler: KeyboardHandler,
    focusRequester: androidx.compose.ui.focus.FocusRequester,
    modifier: Modifier,
    onImeInputViewCreated: (Any) -> Unit,
)

/**
 * Remembers whether accessibility is enabled.
 */
@androidx.compose.runtime.Composable
internal expect fun rememberAccessibilityState(): androidx.compose.runtime.State<Boolean>
