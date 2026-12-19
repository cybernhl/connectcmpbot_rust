package com.live.lang.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
public data class BgInfo(//OS: iOS & Android
    @SerialName("bg")
    val bg: String?,
    @SerialName("bg_head")
    val bgHead: String?,
    @SerialName("bg_tail")
    val bgTail: String?
) {
}