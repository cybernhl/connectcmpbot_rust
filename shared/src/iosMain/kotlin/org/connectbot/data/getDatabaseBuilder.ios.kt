package org.connectbot.data

import androidx.room.Room
import androidx.room.RoomDatabase
import platform.Foundation.NSDocumentDirectory
import platform.Foundation.NSFileManager
import platform.Foundation.NSUserDomainMask

/** iOS Room builder：DB 放在 app Documents 目錄（BundledSQLiteDriver 由 App.kt 掛）。 */
actual fun getDatabaseBuilder(): RoomDatabase.Builder<ConnectBotDatabase> {
    val documentsUrl = NSFileManager.defaultManager.URLsForDirectory(
        NSDocumentDirectory,
        NSUserDomainMask,
    ).firstOrNull() as? platform.Foundation.NSURL
        ?: error("iOS Documents directory not available")
    val dbPath = documentsUrl.path + "/connectbot.db"
    return Room.databaseBuilder<ConnectBotDatabase>(
        name = dbPath,
    )
}
