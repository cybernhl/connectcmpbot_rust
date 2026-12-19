package idv.neo.russh.ffi

interface Platform {
    val name: String
}

expect fun getPlatform(): Platform