package com.imperialreader.data.sharing

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.job
import org.json.JSONObject
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

data class LocalTransferDescriptor(
    val host: String,
    val port: Int,
    val sessionId: String,
    val token: ByteArray,
    val expiresAt: Long,
    val transport: String = TRANSPORT_LOCAL_WIFI,
    val wifiSsid: String? = null,
    val wifiPassphrase: String? = null
) {
    fun toCode(): String {
        require(token.size == TOKEN_BYTES)
        require(transport == TRANSPORT_LOCAL_WIFI || transport == TRANSPORT_HOTSPOT)
        require(
            if (transport == TRANSPORT_HOTSPOT) {
                !wifiSsid.isNullOrBlank() && wifiSsid.toByteArray(Charsets.UTF_8).size <= 32 &&
                    !wifiPassphrase.isNullOrBlank() && wifiPassphrase.length in 8..63
            } else {
                wifiSsid == null && wifiPassphrase == null
            }
        )
        val json = JSONObject()
            .put("version", TRANSFER_VERSION)
            .put("host", host)
            .put("port", port)
            .put("session", sessionId)
            .put("token", Base64.getUrlEncoder().withoutPadding().encodeToString(token))
            .put("expiresAt", expiresAt)
            .put("transport", transport)
        wifiSsid?.let { json.put("ssid", it) }
        wifiPassphrase?.let { json.put("passphrase", it) }
        val encoded = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(json.toString().toByteArray(Charsets.UTF_8))
        return "$CODE_PREFIX$encoded"
    }

    companion object {
        const val TOKEN_BYTES = 32
        const val CODE_PREFIX = "IRNET3:"
        const val LEGACY_CODE_PREFIX = "IRNET2:"
        const val TRANSPORT_LOCAL_WIFI = "wifi"
        const val TRANSPORT_HOTSPOT = "hotspot"
        private const val TRANSFER_VERSION = 3

        fun isTransferCode(code: String): Boolean =
            code.startsWith(CODE_PREFIX) || code.startsWith(LEGACY_CODE_PREFIX)

        fun fromCode(code: String): LocalTransferDescriptor {
            if (code.length > 2_048 || !isTransferCode(code)) {
                throw IOException("Invalid local transfer code")
            }
            val prefix = if (code.startsWith(CODE_PREFIX)) CODE_PREFIX else LEGACY_CODE_PREFIX
            val json = try {
                JSONObject(
                    Base64.getUrlDecoder().decode(code.removePrefix(prefix))
                        .toString(Charsets.UTF_8)
                )
            } catch (e: Exception) {
                throw IOException("Invalid local transfer code", e)
            }
            val version = json.optInt("version", -1)
            if ((prefix == CODE_PREFIX && version != TRANSFER_VERSION) ||
                (prefix == LEGACY_CODE_PREFIX && version != 2)
            ) {
                throw IOException("Unsupported local transfer version")
            }
            val host = json.optString("host")
            val port = json.optInt("port", -1)
            val sessionId = json.optString("session")
            val token = try {
                Base64.getUrlDecoder().decode(json.optString("token"))
            } catch (e: IllegalArgumentException) {
                throw IOException("Invalid local transfer token", e)
            }
            val expiresAt = json.optLong("expiresAt", 0L)
            val transport = if (version == 2) TRANSPORT_LOCAL_WIFI
                else json.optString("transport", TRANSPORT_LOCAL_WIFI)
            val wifiSsid = json.optString("ssid").takeIf { it.isNotBlank() }
            val wifiPassphrase = json.optString("passphrase").takeIf { it.isNotBlank() }
            val address = if (IPV4_LITERAL.matches(host)) {
                runCatching { InetAddress.getByName(host) }.getOrNull()
            } else {
                null
            }
            if (address !is Inet4Address || !address.isSiteLocalAddress ||
                address.isLoopbackAddress || address.isLinkLocalAddress ||
                host.length > 128 || port !in 1..65535 ||
                runCatching { UUID.fromString(sessionId) }.isFailure ||
                token.size != TOKEN_BYTES || expiresAt <= System.currentTimeMillis() ||
                transport !in setOf(TRANSPORT_LOCAL_WIFI, TRANSPORT_HOTSPOT) ||
                (transport == TRANSPORT_HOTSPOT &&
                    (wifiSsid.isNullOrBlank() || wifiSsid.toByteArray(Charsets.UTF_8).size > 32 ||
                        wifiPassphrase.isNullOrBlank() || wifiPassphrase.length !in 8..63)) ||
                (transport == TRANSPORT_LOCAL_WIFI && (wifiSsid != null || wifiPassphrase != null))
            ) throw IOException("Invalid or expired local transfer details")
            val normalizedHost = address.hostAddress ?: throw IOException("Invalid local transfer address")
            return LocalTransferDescriptor(
                normalizedHost, port, sessionId, token, expiresAt, transport, wifiSsid, wifiPassphrase
            )
        }
    }
}

class LocalTransferSession private constructor(
    val descriptor: LocalTransferDescriptor,
    private val server: ServerSocket,
    private val sessionJob: Job,
    private val activeSocket: AtomicReference<Socket?>,
    private val closed: AtomicBoolean
) : AutoCloseable {
    override fun close() {
        closed.set(true)
        runCatching { activeSocket.getAndSet(null)?.close() }
        runCatching { server.close() }
        sessionJob.cancel()
    }

    companion object {
        suspend fun start(
            archive: File,
            host: String? = null,
            wifiSsid: String? = null,
            wifiPassphrase: String? = null,
            onClientConnected: () -> Unit = {},
            onProgress: (Long, Long) -> Unit = { _, _ -> }
        ): LocalTransferSession = withContext(Dispatchers.IO) {
            if (!archive.isFile || archive.length() <= 0L) {
                throw IOException("Invalid share package")
            }
            val serverHost = host ?: localIpv4Address()
            val transport = if (wifiSsid != null || wifiPassphrase != null) {
                if (wifiSsid.isNullOrBlank() || wifiPassphrase.isNullOrBlank()) {
                    throw IOException("Hotspot name and passphrase are required")
                }
                LocalTransferDescriptor.TRANSPORT_HOTSPOT
            } else {
                LocalTransferDescriptor.TRANSPORT_LOCAL_WIFI
            }
            val server = ServerSocket(0, 5, InetAddress.getByName(serverHost))
            server.soTimeout = SESSION_LIFETIME_MS.toInt()
            val descriptor = LocalTransferDescriptor(
                host = serverHost,
                port = server.localPort,
                sessionId = UUID.randomUUID().toString(),
                token = ByteArray(LocalTransferDescriptor.TOKEN_BYTES).also(SecureRandom()::nextBytes),
                expiresAt = System.currentTimeMillis() + SESSION_LIFETIME_MS,
                transport = transport,
                wifiSsid = wifiSsid,
                wifiPassphrase = wifiPassphrase
            )
            val sessionJob = SupervisorJob()
            val scope = CoroutineScope(sessionJob + Dispatchers.IO)
            val activeSocket = AtomicReference<Socket?>()
            val closed = AtomicBoolean(false)
            val expiryJob = scope.launch {
                delay(SESSION_LIFETIME_MS)
                if (closed.compareAndSet(false, true)) {
                    runCatching { activeSocket.getAndSet(null)?.close() }
                    runCatching { server.close() }
                }
            }
            scope.launch {
                val usedClientNonces = mutableSetOf<String>()
                try {
                    var attempts = 0
                    while (!closed.get() && System.currentTimeMillis() < descriptor.expiresAt &&
                        attempts < MAX_CONNECTION_ATTEMPTS
                    ) {
                        val socket = try {
                            server.accept()
                        } catch (e: java.net.SocketTimeoutException) {
                            break
                        }
                        attempts++
                        activeSocket.set(socket)
                        if (closed.get()) {
                            runCatching { socket.close() }
                            activeSocket.compareAndSet(socket, null)
                            break
                        }
                        val completed = try {
                            socket.use { client ->
                                try {
                                    client.soTimeout = SOCKET_TIMEOUT_MS
                                    serveOne(
                                        client,
                                        descriptor,
                                        archive,
                                        usedClientNonces,
                                        onProgress,
                                        onClientConnected
                                    )
                                } catch (_: IOException) {
                                    false
                                }
                            }
                        } finally {
                            activeSocket.compareAndSet(socket, null)
                        }
                        if (completed) break
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: IOException) {
                    // Closing the server socket is the normal way to end a sender session.
                } finally {
                    closed.set(true)
                    runCatching { activeSocket.getAndSet(null)?.close() }
                    runCatching { server.close() }
                    expiryJob.cancel()
                }
            }
            LocalTransferSession(descriptor, server, sessionJob, activeSocket, closed)
        }
    }
}

object LocalTransferClient {
    suspend fun receive(
        descriptor: LocalTransferDescriptor,
        output: File,
        onProgress: (Long, Long) -> Unit = { _, _ -> }
    ): File = withContext(Dispatchers.IO) {
        if (descriptor.expiresAt <= System.currentTimeMillis()) throw IOException("Transfer code has expired")
        val socket = Socket()
        val cancellation = currentCoroutineContext().job.invokeOnCompletion { runCatching { socket.close() } }
        try {
            runInterruptible(Dispatchers.IO) {
                socket.connect(InetAddress.getByName(descriptor.host).let { java.net.InetSocketAddress(it, descriptor.port) }, CONNECT_TIMEOUT_MS)
                socket.soTimeout = SOCKET_TIMEOUT_MS
                DataOutputStream(socket.getOutputStream()).use { request ->
                    val nonce = ByteArray(NONCE_BYTES).also(SecureRandom()::nextBytes)
                    request.writeInt(PROTOCOL_MAGIC)
                    request.writeUTF(descriptor.sessionId)
                    request.write(nonce)
                    request.write(authenticationProof(descriptor.token, descriptor.sessionId, nonce))
                    request.flush()
                    val response = DataInputStream(socket.getInputStream())
                    val status = response.readUnsignedByte()
                    if (status != STATUS_OK) throw IOException("Transfer authentication failed or session expired")
                    val totalLength = response.readLong()
                    if (totalLength <= 0L) throw IOException("Transfer package is empty")
                    val key = encryptionKey(descriptor.token, descriptor.sessionId, nonce)
                    output.parentFile?.mkdirs()
                    FileOutputStream(output).use { fileOutput ->
                        val ciphertext = ByteArray(MAX_TRANSFER_CHUNK_BYTES + GCM_TAG_BYTES)
                        var received = 0L
                        var chunkIndex = 0L
                        while (received < totalLength) {
                            val expectedChunkLength =
                                minOf(MAX_TRANSFER_CHUNK_BYTES.toLong(), totalLength - received).toInt()
                            val chunkLength = response.readInt()
                            if (chunkLength != expectedChunkLength) {
                                throw IOException("Transfer contains an invalid chunk length")
                            }
                            val encryptedChunkLength = chunkLength + GCM_TAG_BYTES
                            response.readFully(ciphertext, 0, encryptedChunkLength)
                            val plaintext = try {
                                chunkCipher(
                                    Cipher.DECRYPT_MODE,
                                    key,
                                    descriptor.sessionId,
                                    nonce,
                                    totalLength,
                                    chunkIndex,
                                    chunkLength
                                ).doFinal(ciphertext, 0, encryptedChunkLength)
                            } catch (e: Exception) {
                                throw IOException("Transfer integrity check failed", e)
                            }
                            if (plaintext.size != chunkLength) {
                                throw IOException("Transfer contains an invalid decrypted chunk")
                            }
                            fileOutput.write(plaintext)
                            received += plaintext.size
                            onProgress(received, totalLength)
                            chunkIndex++
                        }
                        if (response.read() != -1) throw IOException("Transfer contains unexpected trailing data")
                        fileOutput.fd.sync()
                    }
                }
            }
            output
        } catch (e: Exception) {
            output.delete()
            if (e is IOException || e is CancellationException) throw e
            throw IOException("Could not receive local transfer", e)
        } finally {
            cancellation.dispose()
            runCatching { socket.close() }
        }
    }
}

private const val PROTOCOL_MAGIC = 0x49525332
private const val STATUS_OK = 0
private const val STATUS_REJECTED = 1
private const val NONCE_BYTES = 16
private const val GCM_IV_BYTES = 12
private const val GCM_TAG_BYTES = 16
private const val MAX_TRANSFER_CHUNK_BYTES = 64 * 1024
private const val SESSION_LIFETIME_MS = 5 * 60 * 1_000L
private const val SOCKET_TIMEOUT_MS = 30_000
private const val CONNECT_TIMEOUT_MS = 8_000
private const val MAX_CONNECTION_ATTEMPTS = 5
private val IPV4_LITERAL = Regex("""(?:\d{1,3}\.){3}\d{1,3}""")

private fun serveOne(
    socket: Socket,
    descriptor: LocalTransferDescriptor,
    archive: File,
    usedClientNonces: MutableSet<String>,
    onProgress: (Long, Long) -> Unit,
    onClientConnected: () -> Unit
): Boolean {
    val input = DataInputStream(socket.getInputStream())
    val output = DataOutputStream(socket.getOutputStream())
    val magic = try {
        input.readInt()
    } catch (_: IOException) {
        return false
    }
    val sessionId = try {
        input.readUTF()
    } catch (_: IOException) {
        output.writeByte(STATUS_REJECTED)
        output.flush()
        return false
    }
    if (magic != PROTOCOL_MAGIC || sessionId != descriptor.sessionId) {
        output.writeByte(STATUS_REJECTED)
        output.flush()
        return false
    }
    val nonce = ByteArray(NONCE_BYTES)
    val proof = ByteArray(32)
    try {
        input.readFully(nonce)
        input.readFully(proof)
    } catch (_: IOException) {
        output.writeByte(STATUS_REJECTED)
        output.flush()
        return false
    }
    if (System.currentTimeMillis() >= descriptor.expiresAt ||
        !MessageDigest.isEqual(proof, authenticationProof(descriptor.token, sessionId, nonce))
    ) {
        output.writeByte(STATUS_REJECTED)
        output.flush()
        return false
    }
    if (!registerFreshTransferNonce(nonce, usedClientNonces)) {
        output.writeByte(STATUS_REJECTED)
        output.flush()
        return false
    }
    val totalLength = archive.length()
    if (totalLength <= 0L) {
        output.writeByte(STATUS_REJECTED)
        output.flush()
        return false
    }
    val key = encryptionKey(descriptor.token, sessionId, nonce)
    output.writeByte(STATUS_OK)
    output.writeLong(totalLength)
    output.flush()
    onClientConnected()
    FileInputStream(archive).use { fileInput ->
        val buffer = ByteArray(MAX_TRANSFER_CHUNK_BYTES)
        var sent = 0L
        var chunkIndex = 0L
        while (sent < totalLength) {
            val wanted = minOf(buffer.size.toLong(), totalLength - sent).toInt()
            val count = fileInput.read(buffer, 0, wanted)
            if (count <= 0) throw IOException("Share package changed during transfer")
            val encryptedChunk = chunkCipher(
                Cipher.ENCRYPT_MODE,
                key,
                sessionId,
                nonce,
                totalLength,
                chunkIndex,
                count
            ).doFinal(buffer, 0, count)
            output.writeInt(count)
            output.write(encryptedChunk)
            sent += count
            onProgress(sent, totalLength)
            chunkIndex++
        }
        if (fileInput.read() != -1) throw IOException("Share package changed during transfer")
    }
    output.flush()
    return true
}

private fun encryptionKey(token: ByteArray, sessionId: String, requestNonce: ByteArray): ByteArray =
    Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(token, "HmacSHA256"))
        update("imperial-reader-local-transfer-encryption-v2:".toByteArray(Charsets.UTF_8))
        update(sessionId.toByteArray(Charsets.UTF_8))
        update(requestNonce)
        doFinal()
    }

private fun chunkCipher(
    mode: Int,
    key: ByteArray,
    sessionId: String,
    requestNonce: ByteArray,
    totalLength: Long,
    chunkIndex: Long,
    chunkLength: Int
): Cipher {
    return Cipher.getInstance("AES/GCM/NoPadding").apply {
        init(
            mode,
            SecretKeySpec(key, "AES"),
            GCMParameterSpec(128, transferChunkIv(chunkIndex))
        )
        updateAAD(
            chunkAdditionalData(
                sessionId,
                requestNonce,
                totalLength,
                chunkIndex,
                chunkLength
            )
        )
    }
}

private fun chunkAdditionalData(
    sessionId: String,
    requestNonce: ByteArray,
    totalLength: Long,
    chunkIndex: Long,
    chunkLength: Int
): ByteArray {
    val sessionBytes = sessionId.toByteArray(Charsets.UTF_8)
    return ByteBuffer.allocate(8 + sessionBytes.size + requestNonce.size + 20)
        .putInt(PROTOCOL_MAGIC)
        .putInt(sessionBytes.size)
        .put(sessionBytes)
        .put(requestNonce)
        .putLong(totalLength)
        .putLong(chunkIndex)
        .putInt(chunkLength)
        .array()
}

internal fun transferChunkIv(chunkIndex: Long): ByteArray {
    require(chunkIndex >= 0L)
    return ByteBuffer.allocate(GCM_IV_BYTES)
        .putInt(PROTOCOL_MAGIC)
        .putLong(chunkIndex)
        .array()
}

private fun authenticationProof(token: ByteArray, sessionId: String, nonce: ByteArray): ByteArray =
    Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(token, "HmacSHA256"))
        update("imperial-reader-local-transfer-auth-v1:".toByteArray(Charsets.UTF_8))
        update(sessionId.toByteArray(Charsets.UTF_8))
        doFinal(nonce)
    }

internal fun registerFreshTransferNonce(nonce: ByteArray, usedNonces: MutableSet<String>): Boolean {
    if (nonce.size != NONCE_BYTES) return false
    return usedNonces.add(Base64.getEncoder().encodeToString(nonce))
}

private fun localIpv4Address(): String {
    val interfaces = NetworkInterface.getNetworkInterfaces()
        ?: throw IOException("No network interfaces are available")
    val addresses = interfaces.toList()
        .filter { runCatching { it.isUp && !it.isLoopback }.getOrDefault(false) }
        .filterNot { networkInterface ->
            listOf("tun", "tap", "ppp", "wg", "utun", "tailscale")
                .any { prefix -> networkInterface.name.lowercase().startsWith(prefix) }
        }
        .sortedBy {
            when {
                it.name.lowercase().startsWith("wlan") || it.name.lowercase().startsWith("wifi") -> 0
                it.name.lowercase().startsWith("eth") || it.name.lowercase().startsWith("en") -> 1
                else -> 2
            }
        }
        .flatMap { it.inetAddresses.toList() }
        .filterIsInstance<Inet4Address>()
        .filter { !it.isLoopbackAddress && !it.isLinkLocalAddress && it.isSiteLocalAddress }
    return addresses.firstOrNull()?.hostAddress
        ?: throw IOException("Connect both devices to the same Wi-Fi network and try again")
}
