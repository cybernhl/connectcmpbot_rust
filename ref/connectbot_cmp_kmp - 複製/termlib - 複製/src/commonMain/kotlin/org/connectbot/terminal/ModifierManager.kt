/*
 * ConnectBot Terminal
 * Copyright 2025 Kenny Root
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package org.connectbot.terminal

/**
 * Manages modifier key state for terminal keyboard input.
 */
interface ModifierManager {
    fun isCtrlActive(): Boolean
    fun isAltActive(): Boolean
    fun isShiftActive(): Boolean
    fun clearTransients()
}

/**
 * Default implementation of [ModifierManager].
 */
class DefaultModifierManager : ModifierManager {
    private var ctrl = false
    private var alt = false
    private var shift = false

    override fun isCtrlActive(): Boolean = ctrl
    override fun isAltActive(): Boolean = alt
    override fun isShiftActive(): Boolean = shift
    override fun clearTransients() {
        ctrl = false
        alt = false
        shift = false
    }

    fun setCtrl(active: Boolean) { ctrl = active }
    fun setAlt(active: Boolean) { alt = active }
    fun setShift(active: Boolean) { shift = active }
}
