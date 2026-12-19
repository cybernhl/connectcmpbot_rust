package idv.neo.utils

interface Platform {
    val name: String
}

expect fun getPlatform(): Platform