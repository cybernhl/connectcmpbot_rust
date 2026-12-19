/*
 * ConnectBot Terminal
 * Copyright 2025 Kenny Root
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package org.connectbot.terminal

import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import javax.swing.SwingUtilities
import java.awt.event.KeyEvent as AwtKeyEvent

internal actual fun now(): Long = System.nanoTime()

internal actual fun currentTimeMillis(): Long = System.currentTimeMillis()

internal actual fun isCombiningCharacter(char: Char): Boolean =
    Character.getType(char).toByte() == Character.NON_SPACING_MARK

internal actual fun isFullwidthCharacter(char: Char): Boolean {
    // Basic implementation for JVM, can be improved with ICU4J if needed
    val type = Character.UnicodeBlock.of(char)
    return type == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS ||
           type == Character.UnicodeBlock.CJK_COMPATIBILITY_IDEOGRAPHS ||
           type == Character.UnicodeBlock.CJK_UNIFIED_IDEOGRAPHS_EXTENSION_A ||
           type == Character.UnicodeBlock.CJK_SYMBOLS_AND_PUNCTUATION ||
           type == Character.UnicodeBlock.HALFWIDTH_AND_FULLWIDTH_FORMS
}

internal actual fun isFullwidthCodepoint(codepoint: Int): Boolean {
    return isFullwidthCharacter(codepoint.toChar())
}

internal actual fun postToMainThread(block: () -> Unit) {
    SwingUtilities.invokeLater(block)
}

internal actual fun postFrameCallback(block: () -> Unit) {
    // In Desktop/JVM, we might not have Choreographer. 
    // This is often used for animations/refresh.
    // For now, just use invokeLater or a Timer.
    SwingUtilities.invokeLater(block)
}

internal actual fun logE(tag: String, message: String) {
    System.err.println("[$tag] ERROR: $message")
}

internal actual fun logD(tag: String, message: String) {
    println("[$tag] DEBUG: $message")
}

internal actual fun normalizeNfc(text: String): String {
    return java.text.Normalizer.normalize(text, java.text.Normalizer.Form.NFC)
}

internal actual val isAndroid: Boolean = false

internal actual val defaultUnicodeCharLookup: (deviceId: Int, keyCode: Int, metaState: Int) -> Int =
    { _, keyCode, _ ->
        // On JVM we don't easily have Android's KeyCharacterMap.
        keyCode 
    }

internal actual fun resolveEventModifierState(event: androidx.compose.ui.input.key.KeyEvent, rightAltMode: RightAltMode): EventModifierState {
    val awtEvent = getAwtKeyEvent(event) ?: return EventModifierState(alt = event.isAltPressed, stripAltGr = false)
    val altGraphPressed = awtEvent.isAltGraphDown
    val rightAltIsMeta = altGraphPressed && rightAltMode == RightAltMode.Meta
    
    return EventModifierState(
        alt = awtEvent.isAltDown || rightAltIsMeta,
        stripAltGr = rightAltIsMeta,
    )
}

internal actual fun getCharactersFromKeyEvent(event: androidx.compose.ui.input.key.KeyEvent): String? {
    if (event.type != androidx.compose.ui.input.key.KeyEventType.KeyDown) return null
    
    // For basic printable characters without modifiers, we can handle them here.
    // If Ctrl or Alt is pressed, we prefer getCodePointFromPlatform to handle it with modifiers.
    if (event.isCtrlPressed || event.isAltPressed) return null

    val awtEvent = getAwtKeyEvent(event) ?: return null
    val char = awtEvent.keyChar
    if (char != AwtKeyEvent.CHAR_UNDEFINED) {
        val code = char.code
        // Only handle printable characters and some basic controls
        if (code >= 32 || code == 10 || code == 13 || code == 9) {
            return char.toString()
        }
    }
    return null
}

@Composable
internal actual fun rememberAccessibilityState(): State<Boolean> {
    return remember { mutableStateOf(false) }
}

@Composable
internal actual fun TerminalIme(
    enabled: Boolean,
    keyboardHandler: KeyboardHandler,
    focusRequester: FocusRequester,
    modifier: Modifier,
    onImeInputViewCreated: (Any) -> Unit,
) {
    // Desktop implementation of IME is handled by the main Terminal Box's focus and key listeners.
}

internal actual fun getCodePointFromPlatform(
    event: androidx.compose.ui.input.key.KeyEvent,
    extraShift: Boolean,
    stripAlt: Boolean,
    currentDeadChar: Int,
    unicodeCharLookup: (deviceId: Int, keyCode: Int, metaState: Int) -> Int,
    onDeadKey: (dead: Int) -> Unit,
): Long? {
    if (event.type != androidx.compose.ui.input.key.KeyEventType.KeyDown) return null
    val awtEvent = getAwtKeyEvent(event) ?: return null
    
    val char = awtEvent.keyChar
    if (char != AwtKeyEvent.CHAR_UNDEFINED) {
        val code = char.code
        
        // Handle control characters produced by Ctrl+key (AWT maps Ctrl+A to 1, etc.)
        if (code in 1..26 && event.isCtrlPressed) {
            // Map back to base character (1 -> 'a', etc.)
            // The emulator will then receive 'a' + Ctrl modifier.
            return (code + 96).toLong()
        }

        // Return the character code if it's printable or one of the allowed controls
        if (code >= 32 || code == 10 || code == 13 || code == 9 || code == 27) {
            return code.toLong()
        }
    }
    
    // Fallback: Use keyCode for some common keys if keyChar is undefined
    val keyCode = awtEvent.keyCode
    if (keyCode in AwtKeyEvent.VK_A..AwtKeyEvent.VK_Z) {
        return (keyCode - AwtKeyEvent.VK_A + 97).toLong() // Return lowercase 'a'-'z'
    }
    if (keyCode in AwtKeyEvent.VK_0..AwtKeyEvent.VK_9) {
        return (keyCode - AwtKeyEvent.VK_0 + 48).toLong() // Return '0'-'9'
    }

    return null
}

private fun getAwtKeyEvent(event: androidx.compose.ui.input.key.KeyEvent): AwtKeyEvent? {
    val native = event.nativeKeyEvent
    if (native is AwtKeyEvent) return native
    
    // Fallback reflection search
    var currentClass: Class<*>? = native.javaClass
    while (currentClass != null && currentClass != Any::class.java) {
        for (field in currentClass.declaredFields) {
            try {
                field.isAccessible = true
                val value = field.get(native)
                if (value is AwtKeyEvent) return value
            } catch (_: Exception) {}
        }
        currentClass = currentClass.superclass
    }
    
    // Try common method names
    for (methodName in listOf("getNativeEvent", "getAwtEvent", "getEvent", "getOrigin")) {
        try {
            val method = native.javaClass.getMethod(methodName)
            val value = method.invoke(native)
            if (value is AwtKeyEvent) return value
        } catch (_: Exception) {}
    }

    return null
}
