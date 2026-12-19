package com.live.lang.model

import com.live.lang.model.BgInfo
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
public data class DefaultTag(
    @SerialName("android")
    val android: BgInfo,
    @SerialName("bg")
    val bg: String,
    @SerialName("ios")
    val ios: BgInfo,
    @SerialName("tag")
    val tag: String,
    @SerialName("tag_cr")
    val tagCr: String,
//    @SerialName("v6.1.8")//New Tag
//    val v618: DefaultTag?,
    @SerialName("type")
    val type: Int?
)