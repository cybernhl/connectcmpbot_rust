/*
 * ConnectBot: simple, powerful, open-source SSH client for Android
 * Copyright 2025-2026 Kenny Root
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *     http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package org.connectbot.data.entity

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(
    tableName = "profiles",
    indices = [
        Index(value = ["name"], unique = true),
    ],
)
data class Profile(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,

    val name: String,

    @ColumnInfo(name = "icon_color")
    val iconColor: String? = null,

    @ColumnInfo(name = "color_scheme_id", defaultValue = "-1")
    val colorSchemeId: Long = -1L,

    @ColumnInfo(name = "font_family")
    val fontFamily: String? = null,

    @ColumnInfo(name = "font_size", defaultValue = "10")
    val fontSize: Int = 10,

    @ColumnInfo(name = "del_key", defaultValue = "'del'")
    val delKey: String = "del",

    @ColumnInfo(defaultValue = "'UTF-8'")
    val encoding: String = "UTF-8",

    @ColumnInfo(defaultValue = "'xterm-256color'")
    val emulation: String = "xterm-256color",

    @ColumnInfo(name = "force_size_rows")
    val forceSizeRows: Int? = null,

    @ColumnInfo(name = "force_size_columns")
    val forceSizeColumns: Int? = null,
) {
    companion object {
        fun createDefault(): Profile = Profile(
            id = 0,
            name = "Default",
        )
    }
}
