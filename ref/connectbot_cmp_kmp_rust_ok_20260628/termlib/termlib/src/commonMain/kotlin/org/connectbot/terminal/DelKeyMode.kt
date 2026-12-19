/*
 * ConnectBot Terminal
 * Copyright 2025 Kenny Root
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */
package org.connectbot.terminal

/**
 * Controls whether the backspace key sends DEL (0x7f) or ^H (0x08).
 */
sealed class DelKeyMode {
    /**
     * Backspace sends DEL (0x7f), Delete sends ESC [ 3 ~.
     */
    data object Delete : DelKeyMode()

    /**
     * Backspace sends ^H (0x08), Delete sends DEL (0x7f).
     */
    data object Backspace : DelKeyMode()
}
