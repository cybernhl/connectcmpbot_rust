package com.live.lang.shared

interface platformShared {
    val name: String
}

expect fun getPlatformShared(): platformShared