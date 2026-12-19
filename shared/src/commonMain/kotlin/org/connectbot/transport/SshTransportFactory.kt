package org.connectbot.transport

import idv.neo.communication.CommunicationTransport
import idv.neo.communication.SshEngine

/**
 * 依引擎建立 SSH transport。平台實作在 jvmMain/androidMain
 * （russh 經 JNI；iOS 之後走 cinterop 再補 actual）。
 * CBSSH 尚未接入，actual 會明確拋錯，不假裝可用。
 */
expect fun createSshTransport(engine: SshEngine): CommunicationTransport
