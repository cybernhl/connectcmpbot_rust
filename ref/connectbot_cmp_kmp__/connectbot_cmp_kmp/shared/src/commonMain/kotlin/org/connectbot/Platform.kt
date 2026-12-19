package org.connectbot

interface Platform {
    val name: String
}

expect fun getPlatform(): Platform