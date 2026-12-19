/*
 * ConnectBot: simple, powerful, open-source SSH client for Android
 * Copyright 2025 Kenny Root
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 */

package org.connectbot.data

import androidx.room.Room
import androidx.room.RoomDatabase
import java.io.File

actual fun getDatabaseBuilder(): RoomDatabase.Builder<ConnectBotDatabase> {
    val dbFile = File(System.getProperty("user.home"), ".connectbot.db")
    return Room.databaseBuilder<ConnectBotDatabase>(
        name = dbFile.absolutePath,
    )
}
