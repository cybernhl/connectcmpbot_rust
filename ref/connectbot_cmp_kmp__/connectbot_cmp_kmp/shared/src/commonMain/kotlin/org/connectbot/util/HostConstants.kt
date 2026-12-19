package org.connectbot.util

/**
 * Constants for Host management.
 */
object HostConstants {
    /*
     * IP version preferences for connections
     */
    const val IPVERSION_IPV4_AND_IPV6: String = "IPV4_AND_IPV6"
    const val IPVERSION_IPV4_ONLY: String = "IPV4_ONLY"
    const val IPVERSION_IPV6_ONLY: String = "IPV6_ONLY"

    /**
     * Checks if the given hostname is an IPv4 address.
     */
    fun isIpv4Address(hostname: String): Boolean {
        val trimmed = hostname.trim()
        return trimmed.matches(Regex("^\\d+\\.\\d+\\.\\d+\\.\\d+$"))
    }

    /**
     * Checks if the given hostname is an IPv6 address.
     */
    fun isIpv6Address(hostname: String): Boolean {
        val cleanHostname = hostname.trim().trim('[', ']')
        return cleanHostname.contains(':')
    }

    /**
     * Checks if the given hostname is an IP address (either IPv4 or IPv6).
     */
    fun isIpAddress(hostname: String): Boolean = isIpv4Address(hostname) || isIpv6Address(hostname)

    /**
     * Legacy database names for backup purposes.
     * Note: The actual database is now managed by Room as ConnectBot.db,
     * but this constant is kept for backward compatibility with backups.
     */
    const val LEGACY_DB_NAME: String = "hosts"

    /*
     * Possible colors for hosts in the list.
     */
    const val COLOR_RED: String = "red"
    const val COLOR_GREEN: String = "green"
    const val COLOR_BLUE: String = "blue"
    const val COLOR_GRAY: String = "gray"

    /*
     * Possible keys for what is send when backspace is pressed.
     */
    const val DELKEY_DEL: String = "del"
    const val DELKEY_BACKSPACE: String = "backspace"

    const val DEFAULT_FG_COLOR: Int = 7
    const val DEFAULT_BG_COLOR: Int = 0

    /*
     * Port forward types
     */
    const val PORTFORWARD_LOCAL: String = "local"
    const val PORTFORWARD_REMOTE: String = "remote"
    const val PORTFORWARD_DYNAMIC4: String = "dynamic4"
    const val PORTFORWARD_DYNAMIC5: String = "dynamic5"

    /*
     * Auth agent usage
     */
    const val AUTHAGENT_NO: String = "no"
    const val AUTHAGENT_CONFIRM: String = "confirm"
    const val AUTHAGENT_YES: String = "yes"

    /*
     * Magic pubkey IDs
     */
    val PUBKEYID_NEVER: Long = -2
    val PUBKEYID_ANY: Long = -1
}
