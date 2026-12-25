package org.connectbot.transport

import idv.neo.communication.CommunicationTransport
import idv.neo.communication.SshEngine

/**
 * 依引擎建立 SSH transport。平台實作在 jvmMain/androidMain
 * （russh 經 JNI、cbssh 經 sshlib 純 JVM jar，兩者 Android/Desktop
 * 共用； iOS 之後走 cinterop 再補 actual）。
 */
expect fun createSshTransport(engine: SshEngine): CommunicationTransport
