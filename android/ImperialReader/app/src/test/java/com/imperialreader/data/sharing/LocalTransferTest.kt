package com.imperialreader.data.sharing

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.UUID
import java.util.Random
import java.io.RandomAccessFile
import java.io.FileInputStream
import java.security.MessageDigest
import kotlin.concurrent.thread
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

class LocalTransferTest {
    @Test
    fun hotspotJoinRequiresWifiToBeEnabled() {
        val error = assertThrows(IOException::class.java) {
            NearbyWifiTransfer.requireWifiEnabled(false)
        }
        assertTrue(error.message.orEmpty().contains("Turn on Wi-Fi"))
        NearbyWifiTransfer.requireWifiEnabled(true)
    }

    @Test
    fun hotspotAddressPrefersAndroidHotspotSubnet() {
        assertEquals(
            "192.168.43.1",
            NearbyWifiTransfer.selectHotspotAddress(
                listOf("10.0.0.5", "192.168.49.1", "192.168.43.1")
            )
        )
        assertEquals(
            "192.168.49.1",
            NearbyWifiTransfer.selectHotspotAddress(listOf("10.0.0.5", "192.168.49.1"))
        )
        assertTrue(NearbyWifiTransfer.selectHotspotAddress(emptyList()) == null)
    }

    @Test
    fun transfersFileAbovePreviousMediaLimitWithChecksumIntegrity() = runBlocking {
        val directory = createTempDir(prefix = "local-transfer-large-test")
        val source = File(directory, "large.bin")
        val size = 257L * 1024 * 1024
        val random = Random(123456)
        val pattern = ByteArray(64 * 1024) { (random.nextInt(256)).toByte() }
        RandomAccessFile(source, "rw").use { file ->
            file.setLength(size)
            var offset = 0L
            file.seek(offset)
            while (offset < size) {
                val count = minOf(pattern.size.toLong(), size - offset).toInt()
                file.write(pattern, 0, count)
                offset += count
            }
        }

        val expectedDigest = digestFile(source)
        val received = File(directory, "received.bin")
        val session = LocalTransferSession.start(source)
        try {
            LocalTransferClient.receive(session.descriptor, received)
            assertEquals(size, received.length())
            assertEquals(expectedDigest, digestFile(received))
        } finally {
            session.close()
            directory.deleteRecursively()
        }
    }

    @Test
    fun notifiesSenderWhenReceiverAuthenticates() = runBlocking {
        val directory = createTempDir(prefix = "local-transfer-connected-test")
        val source = File(directory, "package.bin").apply { writeBytes(ByteArray(128) { it.toByte() }) }
        val received = File(directory, "received.bin")
        val connected = CountDownLatch(1)
        val session = LocalTransferSession.start(source, onClientConnected = { connected.countDown() })
        try {
            LocalTransferClient.receive(session.descriptor, received)
            assertTrue("sender did not report the authenticated receiver", connected.await(1, TimeUnit.SECONDS))
            assertArrayEquals(source.readBytes(), received.readBytes())
        } finally {
            session.close()
            directory.deleteRecursively()
        }
    }

    @Test
    fun rejectsReplayedClientNonceAndUsesDistinctChunkNonces() {
        val nonce = ByteArray(16) { it.toByte() }
        val usedNonces = mutableSetOf<String>()
        assertTrue(registerFreshTransferNonce(nonce, usedNonces))
        assertFalse(registerFreshTransferNonce(nonce.copyOf(), usedNonces))
        assertFalse(registerFreshTransferNonce(ByteArray(15), usedNonces))

        val ivs = (0L..4L).map(::transferChunkIv)
        assertEquals(5, ivs.map { it.toList() }.toSet().size)
        assertFalse(transferChunkIv(0).contentEquals(transferChunkIv(1)))
        assertThrows(IllegalArgumentException::class.java) {
            transferChunkIv(-1)
        }
    }

    @Test
    fun rejectsReplayedNonceOnAnActiveTransferSession() = runBlocking {
        val directory = createTempDir(prefix = "local-transfer-replay-test")
        val source = File(directory, "source.bin").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val session = LocalTransferSession.start(source)
        val nonce = ByteArray(16) { (it + 1).toByte() }
        val request = authenticatedRequest(session.descriptor, nonce)
        try {
            source.writeBytes(byteArrayOf())
            assertEquals(1, sendRequestAndReadStatus(session.descriptor, request))

            source.writeBytes(byteArrayOf(1, 2, 3))
            assertEquals(1, sendRequestAndReadStatus(session.descriptor, request))

            val freshNonce = ByteArray(16) { (it + 17).toByte() }
            assertEquals(
                0,
                sendRequestAndReadStatus(
                    session.descriptor,
                    authenticatedRequest(session.descriptor, freshNonce)
                )
            )
        } finally {
            session.close()
            directory.deleteRecursively()
        }
    }

    @Test
    fun streamsAuthenticatedEncryptedPayloadWithoutChangingBytes() = runBlocking {
        val directory = createTempDir(prefix = "local-transfer-test")
        val source = File(directory, "source.bin")
        val expected = ByteArray(256 * 1024) { (it * 31).toByte() }
        source.writeBytes(expected)
        val received = File(directory, "received.bin")
        val session = LocalTransferSession.start(source)
        try {
            LocalTransferClient.receive(session.descriptor, received)
            assertArrayEquals(expected, received.readBytes())
            assertThrows(IOException::class.java) {
                Socket().use {
                    it.connect(
                        InetSocketAddress(session.descriptor.host, session.descriptor.port),
                        2_000
                    )
                }
            }
        } finally {
            session.close()
            directory.deleteRecursively()
        }
        Unit
    }

    @Test
    fun rejectsInvalidAuthenticationToken() = runBlocking {
        val directory = createTempDir(prefix = "local-transfer-test")
        val source = File(directory, "source.bin").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val received = File(directory, "received.bin")
        val session = LocalTransferSession.start(source)
        try {
            val invalid = session.descriptor.copy(token = session.descriptor.token.copyOf().apply {
                this[0] = (this[0].toInt() xor 0x7f).toByte()
            })
            assertThrows(IOException::class.java) {
                runBlocking { LocalTransferClient.receive(invalid, received) }
            }
            org.junit.Assert.assertFalse(received.exists())
            LocalTransferClient.receive(session.descriptor, received)
            assertArrayEquals(byteArrayOf(1, 2, 3), received.readBytes())
        } finally {
            session.close()
            directory.deleteRecursively()
        }
    }

    @Test
    fun closingSenderSessionClosesPendingUnauthenticatedConnection() = runBlocking {
        val directory = createTempDir(prefix = "local-transfer-cancel-test")
        val source = File(directory, "source.bin").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val session = LocalTransferSession.start(source)
        val client = Socket()
        try {
            client.connect(
                InetSocketAddress(session.descriptor.host, session.descriptor.port),
                2_000
            )
            client.soTimeout = 2_000
            DataOutputStream(client.getOutputStream()).apply {
                writeInt(0x49525332)
                writeUTF(session.descriptor.sessionId)
                flush()
            }
            session.close()
            val disconnected = try {
                client.getInputStream().read() == -1
            } catch (_: IOException) {
                true
            }
            assertTrue(disconnected)
            assertThrows(IOException::class.java) {
                Socket().use {
                    it.connect(
                        InetSocketAddress(session.descriptor.host, session.descriptor.port),
                        2_000
                    )
                }
            }
        } finally {
            session.close()
            client.close()
            directory.deleteRecursively()
        }
        Unit
    }

    @Test
    fun closingSenderSessionClosesAcceptedSocketAndRemovesPartialOutput() = runBlocking {
        val directory = createTempDir(prefix = "local-transfer-active-cancel-test")
        val source = File(directory, "source.bin").apply {
            writeBytes(ByteArray(2 * 1024 * 1024) { (it * 31).toByte() })
        }
        val received = File(directory, "received.bin")
        val firstChunkSent = CountDownLatch(1)
        val releaseSender = CountDownLatch(1)
        val session = LocalTransferSession.start(source) { sent, _ ->
            if (sent == 64L * 1024L) {
                firstChunkSent.countDown()
                releaseSender.await()
            }
        }
        val receiver = async(Dispatchers.IO) {
            runCatching { LocalTransferClient.receive(session.descriptor, received) }
        }
        try {
            assertTrue(firstChunkSent.await(5, TimeUnit.SECONDS))
            session.close()
            releaseSender.countDown()

            val result = receiver.await()
            assertTrue(result.isFailure)
            assertTrue(result.exceptionOrNull() is IOException)
            assertFalse(received.exists())
            assertThrows(IOException::class.java) {
                Socket().use {
                    it.connect(
                        InetSocketAddress(session.descriptor.host, session.descriptor.port),
                        2_000
                    )
                }
            }
        } finally {
            session.close()
            releaseSender.countDown()
            if (receiver.isActive) receiver.cancelAndJoin()
            directory.deleteRecursively()
        }
        Unit
    }

    @Test
    fun rejectsCorruptedEncryptedChunkAndDeletesPartialOutput() = runBlocking {
        val directory = createTempDir(prefix = "local-transfer-corruption-test")
        val server = ServerSocket(0, 1, InetAddress.getByName("127.0.0.1"))
        val output = File(directory, "received.bin")
        val descriptor = LocalTransferDescriptor(
            host = "127.0.0.1",
            port = server.localPort,
            sessionId = UUID.randomUUID().toString(),
            token = ByteArray(LocalTransferDescriptor.TOKEN_BYTES) { it.toByte() },
            expiresAt = System.currentTimeMillis() + 60_000
        )
        val fakeSender = thread {
            server.accept().use { socket ->
                val request = DataInputStream(socket.getInputStream())
                request.readInt()
                request.readUTF()
                request.readFully(ByteArray(16))
                request.readFully(ByteArray(32))
                DataOutputStream(socket.getOutputStream()).use { response ->
                    response.writeByte(0)
                    response.writeLong(1L)
                    response.writeInt(1)
                    response.write(ByteArray(17))
                    response.flush()
                }
            }
        }
        try {
            assertThrows(IOException::class.java) {
                runBlocking { LocalTransferClient.receive(descriptor, output) }
            }
            assertFalse(output.exists())
        } finally {
            server.close()
            fakeSender.join(2_000)
            directory.deleteRecursively()
        }
    }

    private fun authenticatedRequest(
        descriptor: LocalTransferDescriptor,
        nonce: ByteArray
    ): ByteArray {
        val proof = Mac.getInstance("HmacSHA256").run {
            init(SecretKeySpec(descriptor.token, "HmacSHA256"))
            update("imperial-reader-local-transfer-auth-v1:".toByteArray(Charsets.UTF_8))
            update(descriptor.sessionId.toByteArray(Charsets.UTF_8))
            doFinal(nonce)
        }
        return ByteArrayOutputStream().also { bytes ->
            DataOutputStream(bytes).use { request ->
                request.writeInt(0x49525332)
                request.writeUTF(descriptor.sessionId)
                request.write(nonce)
                request.write(proof)
            }
        }.toByteArray()
    }

    private fun sendRequestAndReadStatus(
        descriptor: LocalTransferDescriptor,
        request: ByteArray
    ): Int = Socket().use { socket ->
        socket.connect(InetSocketAddress(descriptor.host, descriptor.port), 2_000)
        socket.soTimeout = 2_000
        socket.getOutputStream().write(request)
        DataInputStream(socket.getInputStream()).readUnsignedByte()
    }

    private fun digestFile(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        FileInputStream(file).use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val count = input.read(buffer)
                if (count < 0) break
                digest.update(buffer, 0, count)
            }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}
