package com.imperialreader.data.sharing

import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException
import java.util.UUID

class LocalTransferDescriptorTest {
    @Test
    fun encodesAndDecodesShortLivedPrivateLanDescriptor() {
        val descriptor = LocalTransferDescriptor(
            host = "192.168.1.25",
            port = 48122,
            sessionId = UUID.randomUUID().toString(),
            token = ByteArray(LocalTransferDescriptor.TOKEN_BYTES) { it.toByte() },
            expiresAt = System.currentTimeMillis() + 60_000
        )

        val decoded = LocalTransferDescriptor.fromCode(descriptor.toCode())

        assertEquals(descriptor.host, decoded.host)
        assertEquals(descriptor.port, decoded.port)
        assertEquals(descriptor.sessionId, decoded.sessionId)
        assertArrayEquals(descriptor.token, decoded.token)
    }

    @Test
    fun rejectsExpiredMalformedAndPublicAddressDescriptors() {
        val expired = LocalTransferDescriptor(
            host = "192.168.1.25",
            port = 48122,
            sessionId = UUID.randomUUID().toString(),
            token = ByteArray(LocalTransferDescriptor.TOKEN_BYTES),
            expiresAt = 1L
        )
        assertThrows(IOException::class.java) {
            LocalTransferDescriptor.fromCode(expired.toCode())
        }

        val public = LocalTransferDescriptor(
            host = "8.8.8.8",
            port = 48122,
            sessionId = UUID.randomUUID().toString(),
            token = ByteArray(LocalTransferDescriptor.TOKEN_BYTES),
            expiresAt = System.currentTimeMillis() + 60_000
        )
        assertThrows(IOException::class.java) {
            LocalTransferDescriptor.fromCode(public.toCode())
        }
        assertThrows(IOException::class.java) {
            LocalTransferDescriptor.fromCode("IRNET2:not-base64")
        }
    }

    @Test
    fun refusesToReceiveWithAnExpiredDescriptorWithoutCreatingOutput() = runBlocking {
        val directory = createTempDir(prefix = "expired-transfer-test")
        val output = File(directory, "received.bin")
        val expired = LocalTransferDescriptor(
            host = "192.168.1.25",
            port = 48122,
            sessionId = UUID.randomUUID().toString(),
            token = ByteArray(LocalTransferDescriptor.TOKEN_BYTES),
            expiresAt = System.currentTimeMillis() - 1
        )
        try {
            val failure = runCatching {
                LocalTransferClient.receive(expired, output)
            }.exceptionOrNull()

            assertTrue(failure is IOException)
            assertFalse(output.exists())
        } finally {
            directory.deleteRecursively()
        }
    }
}
