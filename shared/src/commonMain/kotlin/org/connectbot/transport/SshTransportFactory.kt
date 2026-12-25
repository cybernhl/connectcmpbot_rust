package org.connectbot.transport

import idv.neo.communication.CommunicationTransport
import idv.neo.communication.SshEngine

/**
 * 依引擎建立 SSH transport。平台實作在 jvmMain/androidMain/iosMain
 * （russh：Android/Desktop 經 JNI、iOS 經 cinterop staticlib；
 * cbssh 經 sshlib 純 JVM jar 只支援 Android/Desktop，iOS 明確拋
 * UnsupportedSshFeature）。
 */
expect fun createSshTransport(engine: SshEngine): CommunicationTransport
