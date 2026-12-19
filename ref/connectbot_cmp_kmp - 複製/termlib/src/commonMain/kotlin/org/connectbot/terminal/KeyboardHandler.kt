/*
 * ConnectBot Terminal
 * Copyright 2025 Kenny Root
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package org.connectbot.terminal

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isAltPressed
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.key.KeyEvent as ComposeKeyEvent

/**
 * Handles keyboard input conversion for terminal emulation.
 */
internal class KeyboardHandler(
    private val terminalEmulator: TerminalEmulator,
    var modifierManager: ModifierManager? = null,
    var selectionController: SelectionController? = null,
    var onInputProcessed: (() -> Unit)? = null,
    var onInterceptKey: ((ComposeKeyEvent) -> Boolean)? = null,
    var rightAltMode: RightAltMode = RightAltMode.CharacterModifier,
    var delKeyMode: DelKeyMode = DelKeyMode.Delete,
    internal var unicodeCharLookup: (deviceId: Int, keyCode: Int, metaState: Int) -> Int = defaultUnicodeCharLookup,
) {
    var composeMode: ComposeMode? = null
        set(value) {
            if (field != value) {
                pendingDeadChar = 0
            }
            field = value
        }

    var pendingDeadChar: Int by mutableStateOf(0)
        internal set

    fun onKeyEvent(event: ComposeKeyEvent): Boolean {
        if (onInterceptKey?.invoke(event) == true) {
            return true
        }

        val characters = getCharactersFromKeyEvent(event)
        if (!characters.isNullOrEmpty()) {
            // Filter out control characters that are handled by mapToVTermKey
            val firstChar = characters[0]
            if (firstChar >= ' ' || firstChar == '\n' || firstChar == '\r' || firstChar == '\t') {
                onTextInput(characters.encodeToByteArray())
                return true
            }
        }

        if (event.type == KeyEventType.KeyUp) {
            return false
        }

        val key = event.key
        val ctrl = event.isCtrlPressed
        val shift = event.isShiftPressed
        val modifierState = resolveEventModifierState(event, rightAltMode)
        val alt = modifierState.alt
        val stripAltGr = modifierState.stripAltGr

        // If compose mode is active, intercept all input
        val compose = composeMode
        if (compose != null && compose.isActive) {
            when (key) {
                Key.Enter -> {
                    val text = compose.commit()
                    text?.let { t ->
                        // Simple codepoint iteration for JVM-based platforms
                        var i = 0
                        while (i < t.length) {
                            val cp = t.codePointAt(i)
                            terminalEmulator.dispatchCharacter(0, cp)
                            i += Character.charCount(cp)
                        }
                    }
                    val modifiers = buildModifierMask(ctrl, alt, shift)
                    terminalEmulator.dispatchKey(modifiers, VTermKey.ENTER)
                    modifierManager?.clearTransients()
                    onInputProcessed?.invoke()
                }

                Key.Escape -> {
                    if (compose.buffer.isNotEmpty()) {
                        compose.cancel()
                    } else {
                        val modifiers = buildModifierMask(ctrl, alt, shift)
                        terminalEmulator.dispatchKey(modifiers, VTermKey.ESCAPE)
                        modifierManager?.clearTransients()
                        onInputProcessed?.invoke()
                    }
                }

                Key.Backspace -> {
                    if (compose.buffer.isNotEmpty()) {
                        compose.deleteLastChar()
                    } else {
                        val modifiers = buildModifierMask(ctrl, alt, shift)
                        if (delKeyMode is DelKeyMode.Backspace) {
                            terminalEmulator.dispatchCharacter(modifiers, 0x08)
                        } else {
                            terminalEmulator.dispatchKey(modifiers, VTermKey.BACKSPACE)
                        }
                        modifierManager?.clearTransients()
                        onInputProcessed?.invoke()
                    }
                }

                else -> {
                    if (!ctrl && !event.isAltPressed) {
                        val codepoint = getCodePointFromKeyEvent(event)
                        if (codepoint != null) {
                            dispatchCodePoint(codepoint) { cp ->
                                if (Character.isBmpCodePoint(cp)) {
                                    compose.appendChar(cp.toChar())
                                } else {
                                    compose.appendChar(Character.highSurrogate(cp))
                                    compose.appendChar(Character.lowSurrogate(cp))
                                }
                            }
                        }
                    }
                }
            }
            return true
        }

        // If selection is active, intercept arrow keys for selection movement
        val selection = selectionController
        if (selection != null && selection.isSelectionActive) {
            when (key) {
                Key.DirectionUp -> {
                    selection.moveSelectionUp()
                    return true
                }

                Key.DirectionDown -> {
                    selection.moveSelectionDown()
                    return true
                }

                Key.DirectionLeft -> {
                    selection.moveSelectionLeft()
                    return true
                }

                Key.DirectionRight -> {
                    selection.moveSelectionRight()
                    return true
                }

                Key.Enter -> {
                    selection.finishSelection()
                    return true
                }

                Key.Escape -> {
                    selection.clearSelection()
                    return true
                }

                else -> {
                    selection.clearSelection()
                }
            }
        }

        if (delKeyMode is DelKeyMode.Backspace) {
            when (key) {
                Key.Backspace -> {
                    val modifiers = buildModifierMask(ctrl, alt, shift)
                    pendingDeadChar = 0
                    terminalEmulator.dispatchCharacter(modifiers, 0x08)
                    modifierManager?.clearTransients()
                    onInputProcessed?.invoke()
                    return true
                }

                Key.Delete -> {
                    val modifiers = buildModifierMask(ctrl, alt, shift)
                    pendingDeadChar = 0
                    terminalEmulator.dispatchKey(modifiers, VTermKey.BACKSPACE)
                    modifierManager?.clearTransients()
                    onInputProcessed?.invoke()
                    return true
                }

                else -> {}
            }
        }

        val vtermKey = mapToVTermKey(key)
        if (vtermKey != null) {
            val modifiers = buildModifierMask(ctrl, alt, shift)
            pendingDeadChar = 0
            terminalEmulator.dispatchKey(modifiers, vtermKey)
            modifierManager?.clearTransients()
            onInputProcessed?.invoke()
            return true
        }

        val stickyShift = modifierManager?.isShiftActive() == true
        val codepoint = getCodePointFromKeyEvent(event, extraShift = stickyShift, stripAlt = stripAltGr)
        if (codepoint != null) {
            val modifiers = buildModifierMask(ctrl, alt, shift)
            dispatchCodePoint(codepoint) { cp -> terminalEmulator.dispatchCharacter(modifiers, cp) }
            modifierManager?.clearTransients()
            onInputProcessed?.invoke()
            return true
        }

        return false
    }

    fun onCharacterInput(char: Char, ctrl: Boolean = false, alt: Boolean = false): Boolean {
        val compose = composeMode
        if (compose != null && compose.isActive) {
            compose.appendChar(char)
            return true
        }

        val modifiers = buildModifierMask(ctrl, alt, false)
        dispatchCodepointOrEnter(modifiers, char.code)
        modifierManager?.clearTransients()
        onInputProcessed?.invoke()
        return true
    }

    fun onTextInput(bytes: ByteArray) {
        if (bytes.isEmpty()) return

        val raw = bytes.decodeToString()
        val text = normalizeNfc(raw)

        val compose = composeMode
        if (compose != null && compose.isActive) {
            compose.appendText(text)
            return
        }

        val modifiers = getModifierMask()
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            dispatchCodepointOrEnter(modifiers, cp)
            i += Character.charCount(cp)
        }
        modifierManager?.clearTransients()
        onInputProcessed?.invoke()
    }

    fun onCommittedText(text: String) {
        if (text.isEmpty()) return

        val normalized = normalizeNfc(text)
        val modifiers = getModifierMask()

        var index = 0
        while (index < normalized.length) {
            when (val ch = normalized[index]) {
                '\n' -> {
                    terminalEmulator.dispatchKey(modifiers, VTermKey.ENTER)
                    index += 1
                }

                '\r' -> {
                    terminalEmulator.dispatchKey(modifiers, VTermKey.ENTER)
                    index += if (index + 1 < normalized.length && normalized[index + 1] == '\n') 2 else 1
                }

                else -> {
                    val codepoint = normalized.codePointAt(index)
                    terminalEmulator.dispatchCharacter(modifiers, codepoint)
                    index += Character.charCount(codepoint)
                }
            }
        }

        modifierManager?.clearTransients()
        onInputProcessed?.invoke()
    }

    private fun buildModifierMask(ctrl: Boolean, alt: Boolean, shift: Boolean): Int {
        var mask = getModifierMask()
        if (shift) mask = mask or 1
        if (alt) mask = mask or 2
        if (ctrl) mask = mask or 4
        return mask
    }

    fun getModifierMask(): Int {
        return modifierManager?.let {
            var mask = 0
            if (it.isShiftActive()) mask = mask or 1
            if (it.isAltActive()) mask = mask or 2
            if (it.isCtrlActive()) mask = mask or 4
            return mask
        } ?: 0
    }

    private fun getCodePointFromKeyEvent(
        event: ComposeKeyEvent,
        extraShift: Boolean = false,
        stripAlt: Boolean = false,
    ): Long? {
        return getCodePointFromPlatform(
            event,
            extraShift,
            stripAlt,
            pendingDeadChar,
            unicodeCharLookup,
            { dead -> pendingDeadChar = dead }
        )
    }

    private fun dispatchCodepointOrEnter(modifiers: Int, codepoint: Int) {
        if (codepoint == '\n'.code) {
            terminalEmulator.dispatchKey(modifiers, VTermKey.ENTER)
        } else {
            terminalEmulator.dispatchCharacter(modifiers, codepoint)
        }
    }

    private fun dispatchCodePoint(codepoint: Long, dispatch: (Int) -> Unit) {
        if (codepoint == 0L) return
        if (codepoint < 0) {
            val accent = ((codepoint ushr 32) and 0x7FFFFFFFL).toInt()
            val base = (codepoint and 0xFFFFFFFFL).toInt()
            dispatch(accent)
            dispatch(base)
        } else {
            dispatch(codepoint.toInt())
        }
    }

    private fun mapToVTermKey(key: Key): Int? = when (key) {
        Key.F1 -> VTermKey.FUNCTION_1
        Key.F2 -> VTermKey.FUNCTION_2
        Key.F3 -> VTermKey.FUNCTION_3
        Key.F4 -> VTermKey.FUNCTION_4
        Key.F5 -> VTermKey.FUNCTION_5
        Key.F6 -> VTermKey.FUNCTION_6
        Key.F7 -> VTermKey.FUNCTION_7
        Key.F8 -> VTermKey.FUNCTION_8
        Key.F9 -> VTermKey.FUNCTION_9
        Key.F10 -> VTermKey.FUNCTION_10
        Key.F11 -> VTermKey.FUNCTION_11
        Key.F12 -> VTermKey.FUNCTION_12
        Key.DirectionUp -> VTermKey.UP
        Key.DirectionDown -> VTermKey.DOWN
        Key.DirectionLeft -> VTermKey.LEFT
        Key.DirectionRight -> VTermKey.RIGHT
        Key.Insert -> VTermKey.INS
        Key.Delete -> VTermKey.DEL
        Key.MoveHome -> VTermKey.HOME
        Key.MoveEnd -> VTermKey.END
        Key.PageUp -> VTermKey.PAGEUP
        Key.PageDown -> VTermKey.PAGEDOWN
        Key.Enter -> VTermKey.ENTER
        Key.Tab -> VTermKey.TAB
        Key.Backspace -> VTermKey.BACKSPACE
        Key.Escape -> VTermKey.ESCAPE
        Key.NumPad0 -> VTermKey.KP_0
        Key.NumPad1 -> VTermKey.KP_1
        Key.NumPad2 -> VTermKey.KP_2
        Key.NumPad3 -> VTermKey.KP_3
        Key.NumPad4 -> VTermKey.KP_4
        Key.NumPad5 -> VTermKey.KP_5
        Key.NumPad6 -> VTermKey.KP_6
        Key.NumPad7 -> VTermKey.KP_7
        Key.NumPad8 -> VTermKey.KP_8
        Key.NumPad9 -> VTermKey.KP_9
        Key.NumPadMultiply -> VTermKey.KP_MULT
        Key.NumPadAdd -> VTermKey.KP_PLUS
        Key.NumPadComma -> VTermKey.KP_COMMA
        Key.NumPadSubtract -> VTermKey.KP_MINUS
        Key.NumPadDot -> VTermKey.KP_PERIOD
        Key.NumPadDivide -> VTermKey.KP_DIVIDE
        Key.NumPadEnter -> VTermKey.KP_ENTER
        Key.NumPadEquals -> VTermKey.KP_EQUAL
        else -> null
    }
}

internal expect fun getCodePointFromPlatform(
    event: ComposeKeyEvent,
    extraShift: Boolean,
    stripAlt: Boolean,
    currentDeadChar: Int,
    unicodeCharLookup: (deviceId: Int, keyCode: Int, metaState: Int) -> Int,
    onDeadKey: (dead: Int) -> Unit,
): Long?

object VTermKey {
    const val NONE = 0
    const val ENTER = 1
    const val TAB = 2
    const val BACKSPACE = 3
    const val ESCAPE = 4
    const val UP = 5
    const val DOWN = 6
    const val LEFT = 7
    const val RIGHT = 8
    const val INS = 9
    const val DEL = 10
    const val HOME = 11
    const val END = 12
    const val PAGEUP = 13
    const val PAGEDOWN = 14
    const val FUNCTION_0 = 256
    const val FUNCTION_1 = 257
    const val FUNCTION_2 = 258
    const val FUNCTION_3 = 259
    const val FUNCTION_4 = 260
    const val FUNCTION_5 = 261
    const val FUNCTION_6 = 262
    const val FUNCTION_7 = 263
    const val FUNCTION_8 = 264
    const val FUNCTION_9 = 265
    const val FUNCTION_10 = 266
    const val FUNCTION_11 = 267
    const val FUNCTION_12 = 268
    const val KP_0 = 512
    const val KP_1 = 513
    const val KP_2 = 514
    const val KP_3 = 515
    const val KP_4 = 516
    const val KP_5 = 517
    const val KP_6 = 518
    const val KP_7 = 519
    const val KP_8 = 520
    const val KP_9 = 521
    const val KP_MULT = 522
    const val KP_PLUS = 523
    const val KP_COMMA = 524
    const val KP_MINUS = 525
    const val KP_PERIOD = 526
    const val KP_DIVIDE = 527
    const val KP_ENTER = 528
    const val KP_EQUAL = 529
}
