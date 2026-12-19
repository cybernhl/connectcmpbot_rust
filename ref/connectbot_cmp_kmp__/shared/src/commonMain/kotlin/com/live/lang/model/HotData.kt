package com.live.lang.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
public data class HotData(
    @SerialName("list")
    val list: List<Anchor>? = null,
    @SerialName("pindex")
    val pindex: Int,
    @SerialName("pnum")
    val pnum: Int,
    @SerialName("psize")
    val psize: Int,
    @SerialName("total")
    val total: Int
) {
}