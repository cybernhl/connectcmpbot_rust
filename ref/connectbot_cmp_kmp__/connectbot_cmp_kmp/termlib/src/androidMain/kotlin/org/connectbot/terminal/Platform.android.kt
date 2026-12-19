/*
 * ConnectBot Terminal
 * Copyright 2025 Kenny Root
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package org.connectbot.terminal

import android.content.Context
import android.util.Log
import android.view.KeyCharacterMap
import android.view.KeyEvent
import android.view.accessibility.AccessibilityManager
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView

internal actual fun now(): Long = System.nanoTime()

internal actual fun currentTimeMillis(): Long = System.currentTimeMillis()

internal actual fun isCombiningCharacter(char: Char): Boolean =
    Character.getType(char).toByte() == Character.NON_SPACING_MARK

internal actual fun isFullwidthCharacter(char: Char): Boolean =
    android.text.AndroidCharacter.getEastAsianWidth(char) == android.text.AndroidCharacter.EAST_ASIAN_WIDTH_WIDE

internal actual fun isFullwidthCodepoint(codepoint: Int): Boolean =
    android.icu.lang.UCharacter.getIntPropertyValue(codepoint, android.icu.lang.UProperty.EAST_ASIAN_WIDTH) ==
        android.icu.lang.UCharacter.EastAsianWidth.WIDE ||
        android.icu.lang.UCharacter.getIntPropertyValue(codepoint, android.icu.lang.UProperty.EAST_ASIAN_WIDTH) ==
        android.icu.lang.UCharacter.EastAsianWidth.FULLWIDTH

internal actual fun postToMainThread(block: () -> Unit) {
    android.os.Handler(android.os.Looper.getMainLooper()).post(block)
}

internal actual fun postFrameCallback(block: () -> Unit) {
    android.view.Choreographer.getInstance().postFrameCallback { block() }
}

internal actual fun logE(tag: String, message: String) {
    Log.e(tag, message)
}

internal actual fun logD(tag: String, message: String) {
    Log.d(tag, message)
}

internal actual fun normalizeNfc(text: String): String {
    return java.text.Normalizer.normalize(text, java.text.Normalizer.Form.NFC)
}

internal actual val isAndroid: Boolean = true

internal actual val defaultUnicodeCharLookup: (deviceId: Int, keyCode: Int, metaState: Int) -> Int =
    { deviceId, keyCode, metaState ->
        try {
            KeyCharacterMap.load(deviceId)
        } catch (_: KeyCharacterMap.UnavailableException) {
            KeyCharacterMap.load(KeyCharacterMap.VIRTUAL_KEYBOARD)
        }.get(keyCode, metaState)
    }

internal actual fun resolveEventModifierState(event: androidx.compose.ui.input.key.KeyEvent, rightAltMode: RightAltMode): EventModifierState {
    val nativeEvent = event.nativeKeyEvent
    val rightAltPressed = nativeEvent.hasModifiers(KeyEvent.META_ALT_RIGHT_ON)
    val rightAltIsMeta = rightAltPressed && rightAltMode == RightAltMode.Meta
    val leftAltPressed = nativeEvent.hasModifiers(KeyEvent.META_ALT_LEFT_ON) ||
        (!rightAltPressed && nativeEvent.metaState and KeyEvent.META_ALT_ON != 0)

    return EventModifierState(
        alt = leftAltPressed || rightAltIsMeta,
        stripAltGr = rightAltIsMeta,
    )
}

internal actual fun getCharactersFromKeyEvent(event: androidx.compose.ui.input.key.KeyEvent): String? {
    val nativeEvent = event.nativeKeyEvent
    return if (nativeEvent.action == KeyEvent.ACTION_MULTIPLE &&
        nativeEvent.keyCode == KeyEvent.KEYCODE_UNKNOWN
    ) {
        nativeEvent.characters
    } else {
        null
    }
}

@Composable
internal actual fun rememberAccessibilityState(): State<Boolean> {
    val context = LocalContext.current
    val accessibilityManager = remember {
        context.getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager
    }
    val accessibilityState = remember {
        mutableStateOf(accessibilityManager.isEnabled)
    }

    DisposableEffect(accessibilityManager) {
        val listener = AccessibilityManager.AccessibilityStateChangeListener { enabled ->
            accessibilityState.value = enabled
        }
        accessibilityManager.addAccessibilityStateChangeListener(listener)
        onDispose {
            accessibilityManager.removeAccessibilityStateChangeListener(listener)
        }
    }
    return accessibilityState
}

@Composable
internal actual fun TerminalIme(
    enabled: Boolean,
    keyboardHandler: KeyboardHandler,
    focusRequester: FocusRequester,
    modifier: Modifier,
    onImeInputViewCreated: (Any) -> Unit,
) {
    if (enabled) {
        AndroidView(
            factory = { context ->
                ImeInputView(context, keyboardHandler).apply {
                    setOnKeyListener { _, _, event ->
                        if (event.action == KeyEvent.ACTION_DOWN) {
                            resetImeBuffer()
                        }
                        keyboardHandler.onKeyEvent(
                            androidx.compose.ui.input.key.KeyEvent(event),
                        )
                    }
                    onImeInputViewCreated(this)
                }
            },
            modifier = modifier
                .focusRequester(focusRequester),
        )
    }
}

internal actual fun getCodePointFromPlatform(
    event: androidx.compose.ui.input.key.KeyEvent,
    extraShift: Boolean,
    stripAlt: Boolean,
    currentDeadChar: Int,
    unicodeCharLookup: (deviceId: Int, keyCode: Int, metaState: Int) -> Int,
    onDeadKey: (dead: Int) -> Unit,
): Long? {
    val nativeEvent = event.nativeKeyEvent
    val rightAltMask = if (stripAlt) KeyEvent.META_ALT_RIGHT_ON else 0
    val stripMask = (
        KeyEvent.META_CTRL_MASK or
            KeyEvent.META_ALT_LEFT_ON or KeyEvent.META_ALT_ON or
            rightAltMask
        ).inv()
    val metaState = (nativeEvent.metaState and stripMask) or
        if (extraShift) KeyEvent.META_SHIFT_ON else 0
    val raw = unicodeCharLookup(nativeEvent.deviceId, nativeEvent.keyCode, metaState)

    if (raw == 0) {
        return null
    }

    val base: Int
    if (raw and KeyCharacterMap.COMBINING_ACCENT != 0) {
        base = raw and KeyCharacterMap.COMBINING_ACCENT_MASK
        if (currentDeadChar == 0) {
            onDeadKey(base)
            return 0L
        }
    } else {
        base = raw
    }

    if (currentDeadChar != 0) {
        val composed = KeyCharacterMap.getDeadChar(currentDeadChar, base)
        if (composed != 0) return composed.toLong()

        // Combination not possible: emit dead then base
        return (1L shl 63) or (currentDeadChar.toLong() shl 32) or base.toLong()
    }

    return base.toLong()
}
