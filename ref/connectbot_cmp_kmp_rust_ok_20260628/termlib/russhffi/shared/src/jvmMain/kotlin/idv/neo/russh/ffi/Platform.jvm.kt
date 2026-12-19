package idv.neo.russh.ffi

class JVMPlatform: Platform {
    override val name: String = "Java ${java.lang.System.getProperty("java.version")} (${java.lang.System.getProperty("os.name")} ${java.lang.System.getProperty("os.version")})"
}

actual fun getPlatform(): Platform = JVMPlatform()