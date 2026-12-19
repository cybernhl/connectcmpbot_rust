/*
 * ConnectBot Terminal
 * Copyright 2025 Kenny Root
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package org.connectbot.terminal

/**
 * Interface for controlling terminal compose mode.
 */
interface ComposeController {
    /**
     * Whether compose mode is currently active.
     */
    val isComposeModeActive: Boolean

    /**
     * Start compose mode.
     */
    fun startComposeMode()

    /**
     * Stop compose mode and commit any buffered text.
     */
    fun stopComposeMode()

    /**
     * Toggle compose mode.
     */
    fun toggleComposeMode()

    /**
     * Get the currently buffered text.
     */
    fun getComposedText(): String

    /**
     * Get the pending dead character (if any).
     */
    val pendingDeadChar: Int
}
