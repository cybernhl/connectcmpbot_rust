/*
 * ConnectBot Terminal
 * Copyright 2025 Kenny Root
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package org.connectbot.terminal

/**
 * Controls how the right-alt key (AltGr) is interpreted.
 */
enum class RightAltMode {
    /**
     * Right-alt acts as a character modifier (AltGr) for international layouts.
     */
    CharacterModifier,

    /**
     * Right-alt acts as Meta (Escape prefix), like left-alt.
     */
    Meta,
}
