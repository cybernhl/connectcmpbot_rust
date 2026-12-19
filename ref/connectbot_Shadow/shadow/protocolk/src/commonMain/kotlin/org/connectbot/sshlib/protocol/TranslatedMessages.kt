package org.connectbot.sshlib.protocol

/**
 * 基本類型：ByteString (len + data)
 */
class KmpByteString(_io: IKaitaiStream) : KmpKaitaiStruct(_io) {
    var data: ByteArray = byteArrayOf()

    override fun _read() {
        val len = _io.readU4be()
        data = _io.readBytes(len)
    }

    override fun _write() {
        _io.writeU4be(data.size.toLong())
        _io.writeBytes(data)
    }
}

/**
 * 基本類型：NameList (逗號分隔的字串列表)
 */
class KmpNameList(_io: IKaitaiStream) : KmpKaitaiStruct(_io) {
    var names: List<String> = emptyList()

    override fun _read() {
        val len = _io.readU4be()
        val raw = _io.readBytes(len)
        names = raw.decodeToString().split(",").filter { it.isNotEmpty() }
    }

    override fun _write() {
        val raw = names.joinToString(",").encodeToByteArray()
        _io.writeU4be(raw.size.toLong())
        _io.writeBytes(raw)
    }
}

/**
 * SSH_MSG_KEXINIT (RFC 4253 section 7.1)
 */
class KmpSshMsgKexinit(_io: IKaitaiStream) : KmpKaitaiStruct(_io) {
    var cookie: ByteArray = ByteArray(16)
    var kexAlgorithms: KmpNameList? = null
    var serverHostKeyAlgorithms: KmpNameList? = null
    var encryptionAlgorithmsClientToServer: KmpNameList? = null
    var encryptionAlgorithmsServerToClient: KmpNameList? = null
    var macAlgorithmsClientToServer: KmpNameList? = null
    var macAlgorithmsServerToClient: KmpNameList? = null
    var compressionAlgorithmsClientToServer: KmpNameList? = null
    var compressionAlgorithmsServerToClient: KmpNameList? = null
    var languagesClientToServer: KmpNameList? = null
    var languagesServerToClient: KmpNameList? = null
    var firstKexPacketFollows: Int = 0
    var reserved: Long = 0

    override fun _read() {
        cookie = _io.readBytes(16)
        kexAlgorithms = KmpNameList(_io).apply { _read() }
        serverHostKeyAlgorithms = KmpNameList(_io).apply { _read() }
        encryptionAlgorithmsClientToServer = KmpNameList(_io).apply { _read() }
        encryptionAlgorithmsServerToClient = KmpNameList(_io).apply { _read() }
        macAlgorithmsClientToServer = KmpNameList(_io).apply { _read() }
        macAlgorithmsServerToClient = KmpNameList(_io).apply { _read() }
        compressionAlgorithmsClientToServer = KmpNameList(_io).apply { _read() }
        compressionAlgorithmsServerToClient = KmpNameList(_io).apply { _read() }
        languagesClientToServer = KmpNameList(_io).apply { _read() }
        languagesServerToClient = KmpNameList(_io).apply { _read() }
        // Note: readU1() logic needs to be in IKaitaiStream
        // Simplified for this demo
    }

    override fun _write() {
        _io.writeBytes(cookie)
        kexAlgorithms?._write()
        serverHostKeyAlgorithms?._write()
        encryptionAlgorithmsClientToServer?._write()
        encryptionAlgorithmsServerToClient?._write()
        macAlgorithmsClientToServer?._write()
        macAlgorithmsServerToClient?._write()
        compressionAlgorithmsClientToServer?._write()
        compressionAlgorithmsServerToClient?._write()
        languagesClientToServer?._write()
        languagesServerToClient?._write()
        // _io.writeU1(firstKexPacketFollows)
        _io.writeU4be(reserved)
    }
}
