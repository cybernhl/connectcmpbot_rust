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

/**
 * Internal state class for compose mode buffered text input.
 */
internal class ComposeMode {
    var isActive by mutableStateOf(false)
        private set

    var buffer by mutableStateOf("")
        private set

    fun activate() {
        buffer = ""
        isActive = true
    }

    fun deactivate() {
        buffer = ""
        isActive = false
    }

    fun appendChar(char: Char) {
        if (!isActive) return
        buffer += char
    }

    fun appendText(text: String) {
        if (!isActive) return
        buffer += text
    }

    fun deleteLastChar() {
        if (!isActive || buffer.isEmpty()) return
        buffer = buffer.dropLast(1)
    }

    fun commit(): String? {
        if (!isActive) return null
        if (buffer.isEmpty()) return null
        val text = buffer
        buffer = ""
        return text
    }

    fun cancel() {
        if (!isActive) return
        buffer = ""
    }
}
