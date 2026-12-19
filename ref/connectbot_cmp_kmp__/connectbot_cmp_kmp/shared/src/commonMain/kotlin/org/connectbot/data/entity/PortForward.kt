/*
 * ConnectBot: simple, powerful, open-source SSH client for Android
 * Copyright 2025 Kenny Root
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
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey
import androidx.room.Ignore

@Entity(
    tableName = "port_forwards",
    foreignKeys = [
        ForeignKey(
            entity = Host::class,
            parentColumns = ["id"],
            childColumns = ["host_id"],
            onDelete = ForeignKey.CASCADE,
        ),
    ],
    indices = [Index("host_id")],
)
data class PortForward(
    @PrimaryKey(autoGenerate = true)
    val id: Long = 0,

    @ColumnInfo(name = "host_id")
    val hostId: Long,

    val nickname: String,

    val type: String,

    @ColumnInfo(name = "source_addr", defaultValue = "localhost")
    val sourceAddr: String = "localhost",

    @ColumnInfo(name = "source_port")
    val sourcePort: Int,

    @ColumnInfo(name = "dest_addr")
    val destAddr: String?,

    @ColumnInfo(name = "dest_port")
    val destPort: Int,
) {
    @Ignore
    private var enabled: Boolean = false

    @Ignore
    private var identifier: Any? = null

    fun getDescription(): String = "$nickname ($type)"

    fun isEnabled(): Boolean = enabled

    fun setEnabled(value: Boolean) {
        enabled = value
    }

    fun getIdentifier(): Any? = identifier

    fun setIdentifier(value: Any?) {
        identifier = value
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other == null || this::class != other::class) return false

        other as PortForward

        if (id != other.id) return false
        if (hostId != other.hostId) return false
        if (nickname != other.nickname) return false
        if (type != other.type) return false
        if (sourceAddr != other.sourceAddr) return false
        if (sourcePort != other.sourcePort) return false
        if (destAddr != other.destAddr) return false
        if (destPort != other.destPort) return false

        return true
    }

    override fun hashCode(): Int {
        var result = id.hashCode()
        result = 31 * result + hostId.hashCode()
        result = 31 * result + nickname.hashCode()
        result = 31 * result + type.hashCode()
        result = 31 * result + sourceAddr.hashCode()
        result = 31 * result + sourcePort
        result = 31 * result + (destAddr?.hashCode() ?: 0)
        result = 31 * result + destPort
        return result
    }
}
