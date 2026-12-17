package org.lenslink.camera

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.SystemClock
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONObject
import java.io.*
import java.net.*
import java.nio.ByteBuffer
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.MessageDigest
import java.security.Principal
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.spec.ECGenParameterSpec
import java.security.cert.X509Certificate
import java.util.ArrayDeque
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.net.ssl.*
import javax.security.auth.x500.X500Principal

internal const val VIDEO_PORT = 47826
internal const val DISCOVERY_PORT = 47827

internal class PairRequest(val name: String, val code: String) {
    private val ready = CountDownLatch(1)
    @Volatile private var accepted = false
    fun finish(allow: Boolean) { accepted = allow; ready.countDown() }
    fun waitForApproval() = ready.await(60, TimeUnit.SECONDS) && accepted
}

internal class Link(private val context: Context, private val controls: (Int) -> Unit,
                    private val receiverLimit: (Boolean) -> Unit,
                    private val cameraCommand: (JSONObject, (String?) -> Unit) -> Unit) {
    private val random = SecureRandom()
    private val prefs = context.getSharedPreferences("lenslink", Context.MODE_PRIVATE)
    private val connectivity = context.getSystemService(ConnectivityManager::class.java)
    private val cameraName = Build.MODEL.take(64)
    private val queue = ArrayDeque<AccessUnit>()
    private val lock = Object()
    @Volatile private var closed = false
    @Volatile private var target: Wifi? = null
    @Volatile private var listening: SSLServerSocket? = null
    @Volatile private var discovery: DatagramSocket? = null
    @Volatile private var pending: SSLSocket? = null
    @Volatile private var authenticated = false
    @Volatile private var professional = false
    @Volatile private var writeStarted = 0L
    @Volatile private var needsKey = true
    @Volatile private var reconnect = true
    @Volatile private var connectedToken: String? = null
    private var lastCongestion = 0L
    private var lastStable = 0L

    private data class Wifi(val network: android.net.Network, val ip: Inet4Address, val prefix: Int) {
        fun contains(peer: InetAddress): Boolean {
            if (peer !is Inet4Address || prefix !in 1..32) return false
            val mask = -1 shl (32 - prefix)
            return ByteBuffer.wrap(peer.address).int and mask == ByteBuffer.wrap(ip.address).int and mask
        }
    }

    private fun wifi(): Wifi? = connectivity.allNetworks.firstNotNullOfOrNull { network ->
        if (connectivity.getNetworkCapabilities(network)?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) != true)
            null
        else connectivity.getLinkProperties(network)?.linkAddresses?.firstNotNullOfOrNull { link ->
            (link.address as? Inet4Address)?.let { Wifi(network, it, link.prefixLength) }
        }
    }

    fun start() {
        Thread(::watch, "LensLink Wi-Fi").apply { isDaemon = true; start() }
        Thread(::serve, "LensLink TLS").apply { isDaemon = true; start() }
    }

    private fun watch() {
        var current: Wifi? = null
        while (!closed) {
            val actual = wifi()
            if (current != actual) {
                current = actual
                target = actual
                LensState.ip = actual?.ip?.hostAddress.orEmpty()
                runCatching { pending?.close() }
                runCatching { listening?.close() }
                runCatching { discovery?.close() }
                if (actual != null)
                    Thread({ advertise(actual) }, "LensLink discovery").apply { isDaemon = true; start() }
            }
            val now = SystemClock.elapsedRealtime()
            if (writeStarted != 0L && now - writeStarted > 1200) runCatching { pending?.close() }
            Thread.sleep(300)
        }
    }

    private fun advertise(wifi: Wifi) {
        val socket = DatagramSocket(null)
        try {
            socket.reuseAddress = true
            wifi.network.bindSocket(socket)
            socket.bind(InetSocketAddress(DISCOVERY_PORT))
            discovery = socket
            socket.soTimeout = 1000
            val payload = ByteArray(128)
            val bytes = "LENSLINK/1 HERE $cameraName".toByteArray(Charsets.UTF_8)
            while (!closed && wifi == target) {
                val packet = DatagramPacket(payload, payload.size)
                try { socket.receive(packet) } catch (_: SocketTimeoutException) { continue }
                if (!reconnect || !wifi.contains(packet.address) || listening == null) continue
                if (String(payload, 0, packet.length, Charsets.US_ASCII) != "LENSLINK/1 FIND") continue
                socket.send(DatagramPacket(bytes, bytes.size, packet.address, packet.port))
            }
        } catch (_: IOException) {
            // Manual IP remains available if UDP broadcast is filtered.
        } finally {
            socket.close()
            if (discovery === socket) discovery = null
        }
    }

    private fun serve() {
        val tls = try { LinkIdentity.create() } catch (failure: Exception) {
            LensState.linkError = failure.message ?: "Could not initialize device identity"
            return
        }
        while (!closed) {
            val wifi = target
            if (wifi == null || !reconnect) { Thread.sleep(300); continue }
            try {
                (tls.context.serverSocketFactory.createServerSocket() as SSLServerSocket).use { server ->
                    server.reuseAddress = true
                    server.enabledProtocols = server.supportedProtocols.filter { it == "TLSv1.2" || it == "TLSv1.3" }.toTypedArray()
                    server.enabledCipherSuites = server.enabledCipherSuites.filter {
                        it.startsWith("TLS_AES_") || it == "TLS_CHACHA20_POLY1305_SHA256" ||
                            (it.startsWith("TLS_ECDHE_RSA_WITH_AES_") || it.startsWith("TLS_ECDHE_ECDSA_WITH_AES_")) &&
                            "_GCM_" in it
                    }.toTypedArray()
                    server.bind(InetSocketAddress(wifi.ip, VIDEO_PORT), 2)
                    listening = server
                    LensState.linkError = ""
                    while (!closed && wifi == target && reconnect) {
                        val client = server.accept() as SSLSocket
                        client.use {
                            if (!wifi.contains(client.inetAddress)) return@use
                            pending = client
                            try { session(client, tls.fingerprint) }
                            catch (failure: IOException) {
                                if (authenticated && wifi == target && !closed) LensState.linkError = "Connection lost"
                            } finally {
                                if (authenticated && !prefs.getBoolean("reconnect", true)) reconnect = false
                                authenticated = false
                                professional = false
                                receiverLimit(false)
                                connectedToken = null
                                pending = null
                                writeStarted = 0
                                LensState.computer = ""
                                LensState.pairing?.finish(false)
                                LensState.pairing = null
                                synchronized(lock) { queue.clear(); needsKey = true }
                            }
                        }
                    }
                }
            } catch (failure: IOException) {
                if (!closed && wifi == target) {
                    LensState.linkError = failure.message ?: "Could not open Wi-Fi listener"
                    Thread.sleep(1000)
                }
            } finally { listening = null }
        }
    }

    private fun session(client: SSLSocket, fingerprint: ByteArray) {
        client.tcpNoDelay = true
        client.sendBufferSize = 192 * 1024
        client.soTimeout = 8000
        client.startHandshake()
        val input = DataInputStream(BufferedInputStream(client.inputStream, 8192))
        val output = DataOutputStream(BufferedOutputStream(client.outputStream, 32768))
        val (kind, hello) = read(input, 256)
        if (kind != 1 || hello.size < 34 || hello[0] != 1.toByte()) throw IOException("Unsupported LensLink handshake")
        val token = hello.copyOfRange(1, 33)
        // v1 receivers remove these trailing C0 characters from the computer name.
        val version2 = hello.size >= 36 && hello[hello.lastIndex - 1] == 0.toByte() && hello.last() == 2.toByte()
        val name = String(hello, 33, hello.size - 33, Charsets.UTF_8).filterNot(Char::isISOControl).trim().take(64)
        if (name.isBlank()) throw IOException("Missing computer name")
        val trusted = token.any { it != 0.toByte() }
        var tokenId = tokenKey(token)
        if (trusted) {
            if (!prefs.contains(tokenId)) {
                send(output, 8, "Pairing revoked. Forget this phone and pair again.".toByteArray())
                return
            }
        } else {
            // Commit before receiving the peer nonce so neither side can choose both inputs to the code.
            val secret = ByteArray(32).also(random::nextBytes)
            val commitment = digest(commitDomain, fingerprint, secret)
            send(output, 2, commitment)
            val (challenge, nonce) = read(input, 64)
            if (challenge != 3 || nonce.size != 32) throw IOException("Invalid pairing nonce")
            val code = ((ByteBuffer.wrap(digest(codeDomain, fingerprint, secret, nonce)).int.toLong() and 0xffffffffL) %
                100_000_000L)
            val request = PairRequest(name, String.format(Locale.ROOT, "%08d", code))
            LensState.pairing = request
            send(output, 4, secret)
            client.soTimeout = 65000
            val (confirmation, payload) = read(input, 32)
            if (confirmation != 5 || payload.isNotEmpty() || !request.waitForApproval()) {
                send(output, 8, "Pairing declined or timed out".toByteArray())
                return
            }
            random.nextBytes(token)
            tokenId = tokenKey(token)
            if (!prefs.edit().putString(tokenId, name).commit()) throw IOException("Could not save pairing")
            LensState.pairing = null
        }
        send(output, 6, token + cameraName.toByteArray(Charsets.UTF_8))
        if (version2) send(output,23,deviceInfo().put("kind","device").put("protocol",2)
            .put("cameraControls",true).toString().toByteArray(Charsets.UTF_8))
        client.soTimeout = 9000
        LensState.linkError = ""
        LensState.computer = name
        connectedToken = tokenId
        professional = version2
        receiverLimit(!version2)
        authenticated = true
        needsKey = true
        controls(1)
        if (prefs.getBoolean("autoBlack", false)) LensState.blackSignal++
        val pongs = java.util.concurrent.ArrayBlockingQueue<ByteArray>(4)
        val replies = java.util.concurrent.ArrayBlockingQueue<ByteArray>(12)
        val inflight = java.util.concurrent.Semaphore(4)
        fun reply(id: Long, error: String?) {
            val payload = JSONObject().put("kind","ack").put("id",id).put("ok",error == null)
            if (error != null) payload.put("reason",error)
            if (!replies.offer(payload.toString().toByteArray(Charsets.UTF_8))) runCatching { client.close() }
            synchronized(lock) { lock.notifyAll() }
        }
        val reader = Thread({
            try {
                while (!client.isClosed) {
                    val (command, data) = read(input, if (version2) 4096 else 64)
                    when {
                        command == 20 && data.size == 1 && data[0].toInt() in 1..3 -> controls(data[0].toInt())
                        command == 21 && data.size == 8 -> pongs.offer(data)
                        command == 24 && version2 -> {
                            val message = runCatching { JSONObject(String(data,Charsets.UTF_8)) }.getOrNull()
                                ?: throw IOException("Invalid camera command")
                            val id = message.optLong("id",0)
                            if (id !in 1..Int.MAX_VALUE.toLong()) throw IOException("Invalid command ID")
                            if (!inflight.tryAcquire()) reply(id,"Camera is busy. Try again.")
                            else cameraCommand(message) { error ->
                                inflight.release()
                                reply(id,error)
                            }
                        }
                        else -> throw IOException("Invalid control packet")
                    }
                }
            } catch (_: IOException) {
                runCatching { client.close() }
                synchronized(lock) { lock.notifyAll() }
            }
        }, "LensLink controls").apply { isDaemon = true; start() }
        var sentPanel: CameraPanel? = null
        var sentTelemetry = ""
        try {
            while (!closed && !client.isClosed) {
                writeStarted = SystemClock.elapsedRealtime()
                pongs.poll()?.let { send(output, 22, it) }
                if (version2) {
                    replies.poll()?.let { send(output,23,it) }
                    val panel = LensState.panel
                    if (panel != null && panel !== sentPanel) {
                        send(output,23,panel.json().toString().toByteArray(Charsets.UTF_8))
                        sentPanel = panel
                    }
                    val telemetry = LensState.telemetry
                    if (telemetry.isNotEmpty() && telemetry != sentTelemetry) {
                        send(output,23,telemetry.toByteArray(Charsets.UTF_8))
                        sentTelemetry = telemetry
                    }
                }
                writeStarted = 0
                val frame = synchronized(lock) {
                    if (queue.isEmpty()) lock.wait(60)
                    queue.pollFirst()
                } ?: continue
                writeStarted = SystemClock.elapsedRealtime()
                output.writeByte(16)
                output.writeInt(frame.bytes.size + 14)
                output.writeShort(frame.mode.width)
                output.writeShort(frame.mode.height)
                output.writeByte(frame.rotation)
                output.writeBoolean(frame.key)
                output.writeLong(frame.time)
                output.write(frame.bytes)
                output.flush()
                writeStarted = 0
            }
        } finally {
            client.close()
            reader.join(600)
        }
    }

    fun publish(frame: AccessUnit) {
        if (!authenticated || frame.bytes.size > 4 * 1024 * 1024 - 14) return
        if (!professional && (frame.mode.width > 1920 || frame.mode.height > 1080 || frame.mode.rate > 30)) return
        val now = SystemClock.elapsedRealtime()
        synchronized(lock) {
            if (!authenticated) return
            if (queue.size >= 3) {
                queue.clear()
                needsKey = true
                if (now - lastCongestion > 1500) { lastCongestion = now; controls(4) }
            }
            if (needsKey && !frame.key) return
            if (frame.key) needsKey = false
            queue.addLast(frame)
            lock.notifyAll()
        }
        if (now - lastCongestion > 10000 && now - lastStable > 10000) {
            lastStable = now
            controls(5)
        }
    }

    fun revoke(key: String) {
        prefs.edit().remove(key).apply()
        if (connectedToken == key) runCatching { pending?.close() }
    }

    fun close() {
        closed = true
        LensState.pairing?.finish(false)
        runCatching { pending?.close() }
        runCatching { listening?.close() }
        runCatching { discovery?.close() }
        synchronized(lock) { queue.clear(); lock.notifyAll() }
    }

    private fun tokenKey(token: ByteArray) = "peer:" + Base64.encodeToString(digest(token), Base64.NO_WRAP)
    private fun digest(vararg parts: ByteArray): ByteArray =
        MessageDigest.getInstance("SHA-256").run { parts.forEach { update(it) }; digest() }

    private fun read(input: DataInputStream, max: Int): Pair<Int, ByteArray> {
        val kind = input.readUnsignedByte()
        val length = input.readInt()
        if (length !in 0..max) throw IOException("Invalid message length")
        return kind to ByteArray(length).also(input::readFully)
    }

    private fun send(output: DataOutputStream, type: Int, bytes: ByteArray) {
        output.writeByte(type)
        output.writeInt(bytes.size)
        output.write(bytes)
        output.flush()
    }

    companion object {
        private val commitDomain = "LensLink pairing commitment v1".toByteArray()
        private val codeDomain = "LensLink pairing code v1".toByteArray()
    }
}

private data class LinkIdentity(val context: SSLContext, val fingerprint: ByteArray) {
    companion object {
        fun create(): LinkIdentity {
            val ellipticCurve = Build.VERSION.SDK_INT >= 28
            val alias = if (ellipticCurve) "lenslink-wifi-identity-ec-v2" else "lenslink-wifi-identity-v2"
            val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
            if (!store.containsAlias(alias)) {
                val parameters = KeyGenParameterSpec.Builder(alias, if (ellipticCurve) KeyProperties.PURPOSE_SIGN
                    else KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_DECRYPT)
                    // Oreo's TLS provider can submit a pre-hashed RSA signature to AndroidKeyStore.
                    .setDigests(KeyProperties.DIGEST_NONE, KeyProperties.DIGEST_SHA256,
                        KeyProperties.DIGEST_SHA384, KeyProperties.DIGEST_SHA512)
                    .setCertificateSubject(X500Principal("CN=LensLink"))
                if (ellipticCurve) parameters.setAlgorithmParameterSpec(ECGenParameterSpec("secp256r1"))
                else parameters.setKeySize(2048)
                    .setSignaturePaddings(KeyProperties.SIGNATURE_PADDING_RSA_PKCS1, KeyProperties.SIGNATURE_PADDING_RSA_PSS)
                    .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_RSA_PKCS1)
                KeyPairGenerator.getInstance(if (ellipticCurve) KeyProperties.KEY_ALGORITHM_EC else
                    KeyProperties.KEY_ALGORITHM_RSA, "AndroidKeyStore").apply {
                    initialize(parameters.build())
                    generateKeyPair()
                }
            }
            val cert = store.getCertificate(alias) as X509Certificate
            val key = store.getKey(alias, null) as PrivateKey
            val keys = object : X509ExtendedKeyManager() {
                private fun supports(keyType: String?) = if (ellipticCurve) keyType == "EC" || keyType == "ECDSA"
                    else keyType == "RSA"
                override fun getClientAliases(keyType: String?, issuers: Array<out Principal>?) = null
                override fun chooseClientAlias(keyType: Array<out String>?, issuers: Array<out Principal>?, socket: Socket?) = null
                override fun getServerAliases(keyType: String?, issuers: Array<out Principal>?) =
                    if (supports(keyType)) arrayOf(alias) else null
                override fun chooseServerAlias(keyType: String?, issuers: Array<out Principal>?, socket: Socket?) =
                    if (supports(keyType)) alias else null
                override fun chooseEngineServerAlias(keyType: String?, issuers: Array<out Principal>?, engine: SSLEngine?) =
                    if (supports(keyType)) alias else null
                override fun getCertificateChain(requested: String?) = if (requested == alias) arrayOf(cert) else null
                override fun getPrivateKey(requested: String?) = if (requested == alias) key else null
            }
            val tls = SSLContext.getInstance("TLS").apply { init(arrayOf(keys), null, null) }
            return LinkIdentity(tls, MessageDigest.getInstance("SHA-256").digest(cert.encoded))
        }
    }
}
