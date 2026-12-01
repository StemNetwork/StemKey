package org.stem.wallet

import android.app.Service
import android.content.Intent
import android.os.Binder
import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import android.os.Process
import com.nervosnetwork.ckblightclient.LightClientNative as Node
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import okio.ByteString.Companion.toByteString
import org.json.JSONArray
import org.json.JSONObject
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

internal data class CkbLightProfile(val genesis: String, val spec: String, val sha256: String, val peer: String, val tunnel: String) {
    fun encode() = JSONObject().put("genesis", genesis).put("spec", spec).put("sha256", sha256)
        .put("peer", peer).put("tunnel", tunnel)

    companion object {
        fun read(value: JSONObject): CkbLightProfile {
            val genesis = value.getString("genesis")
            val spec = value.getString("spec")
            val hash = value.getString("sha256")
            val peer = value.getString("peer")
            val tunnel = value.getString("tunnel")
            require(Regex("0x[0-9a-f]{64}").matches(genesis) && Regex("[0-9a-f]{64}").matches(hash)) {
                "Invalid CKB light client genesis or chain specification digest"
            }
            require(ckbRpcUrl(spec, allowHttp = false) != null &&
                tunnel.startsWith("wss://") && ckbRpcUrl("https://" + tunnel.removePrefix("wss://"), allowHttp = false) != null &&
                Regex("[1-9A-HJ-NP-Za-km-z]{46,64}").matches(peer)) { "Invalid CKB light client peer" }
            return CkbLightProfile(genesis, spec, hash, peer, tunnel)
        }

        fun fromProfile(ckb: JSONObject): CkbLightProfile? = ckb.optJSONObject("light_client")?.let {
            read(JSONObject(it.toString()).put("genesis", ckb.getString("genesis")))
        }
    }
}

/** Native verification owns its database in a separate process. No local HTTP API is exposed. */
internal class CkbLightService : Service() {
    companion object {
        const val DESCRIPTOR = "org.stem.wallet.CkbLightService"
        const val CALL = IBinder.FIRST_CALL_TRANSACTION
        const val RESET = CALL + 1
        const val MAX_REPLY = 16 * 1024 * 1024
    }

    private val monitor = Any()
    private val http = OkHttpClient.Builder().followRedirects(false).followSslRedirects(false)
        .connectTimeout(10, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS)
        .callTimeout(20, TimeUnit.SECONDS).pingInterval(25, TimeUnit.SECONDS).build()
    private var active: CkbLightProfile? = null
    private var genesisHeader: String? = null
    private var peerTunnel: CkbPeerTunnel? = null

    private val serviceBinder = object : Binder() {
        override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean {
            if (code != CALL && code != RESET) return super.onTransact(code, data, reply, flags)
            check(getCallingUid() == Process.myUid()) { "CKB verifier belongs to StemKey" }
            data.enforceInterface(DESCRIPTOR)
            if (code == RESET) {
                // The upstream CKB runtime cannot replace its process-global chain or database in place.
                thread(name = "ckb-light-reset", isDaemon = true) {
                    synchronized(monitor) { peerTunnel?.close(); Node.nativeStop() }
                    Process.killProcess(Process.myPid())
                }
                return true
            }
            val response = checkNotNull(reply)
            try {
                val config = CkbLightProfile.read(JSONObject(checkNotNull(data.readString())))
                val method = checkNotNull(data.readString())
                val args = JSONArray(checkNotNull(data.readString()))
                val result = synchronized(monitor) {
                    initialize(config)
                    query(method, args)
                }
                val bytes = result.toByteArray()
                check(bytes.size <= MAX_REPLY) { "CKB light client response exceeds the size limit" }
                // Transaction and block replies may exceed Android's Binder transaction buffer.
                val file = File.createTempFile("ckb-reply-", ".json", cacheDir)
                try {
                    file.writeBytes(bytes)
                    ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { descriptor ->
                        response.writeInt(0)
                        descriptor.writeToParcel(response, 0)
                    }
                } finally { file.delete() }
            } catch (failure: Exception) {
                response.writeInt(1)
                response.writeString(failure.message?.take(240) ?: "CKB light client request failed")
            }
            return true
        }
    }

    override fun onBind(intent: Intent?) = serviceBinder

    private fun initialize(config: CkbLightProfile) {
        if (active == config) return
        check(active == null) { "CKB light client is already verifying another configuration" }
        val data = File(filesDir, "ckb-light/${config.genesis}").also { check(it.isDirectory || it.mkdirs()) }
        val spec = File(data, "chain-${config.sha256}.toml")
        if (!spec.isFile || digest(spec.readBytes()) != config.sha256) {
            val request = Request.Builder().url(config.spec).get().build()
            val specBytes = http.newCall(request).execute().use { response ->
                check(response.isSuccessful) { "Cannot download the CKB chain specification" }
                response.body?.byteStream()?.let { stream ->
                    val buffer = java.io.ByteArrayOutputStream()
                    val chunk = ByteArray(4096)
                    while (true) {
                        val size = stream.read(chunk)
                        if (size < 0) break
                        check(buffer.size() + size <= 64 * 1024) { "CKB chain specification exceeds the size limit" }
                        buffer.write(chunk, 0, size)
                    }
                    buffer.toByteArray()
                } ?: error("Missing CKB chain specification")
            }
            check(digest(specBytes) == config.sha256) { "CKB chain specification digest differs from the network profile" }
            val pending = File.createTempFile("spec-", ".toml", data)
            try {
                pending.writeBytes(specBytes)
                check(pending.renameTo(spec)) { "Cannot save the verified CKB chain specification" }
            } finally { pending.delete() }
        }
        val relay = CkbPeerTunnel(http, config.tunnel)
        val toml = File(data, "light-client.toml")
        fun quoted(path: File) = JSONObject.quote(path.path).replace("\\/", "/")
        toml.writeText(
            """
            chain = ${quoted(spec)}
            expected_genesis = ${JSONObject.quote(config.genesis)}
            [store]
            path = ${quoted(File(data, "store.db"))}
            [network]
            path = ${quoted(File(data, "network"))}
            listen_addresses = []
            bootnodes = ["/ip4/127.0.0.1/tcp/${relay.port}/p2p/${config.peer}"]
            max_peers = 8
            max_outbound_peers = 1
            ping_interval_secs = 30
            ping_timeout_secs = 90
            connect_outbound_interval_secs = 3
            discovery_local_address = true
            upnp = false
            bootnode_mode = false
            [rpc]
            listen_address = "127.0.0.1:9000"
            """.trimIndent()
        )
        try {
            check(Node.nativeInit(toml.path, object : Node.StatusCallback {
                override fun onStatusChange(status: String, data: String) = Unit
            })) { "Cannot initialize the CKB light client" }
            check(Node.nativeStart()) { "Cannot start the CKB light client" }
            val block = JSONObject(checkNotNull(Node.nativeGetGenesisBlock()))
            val header = block.getJSONObject("header")
            check(header.getString("hash") == config.genesis) {
                "CKB light client genesis differs from the network profile"
            }
            genesisHeader = header.toString()
            peerTunnel = relay
            active = config
        } catch (failure: Exception) {
            relay.close()
            throw failure
        }
    }

    private fun query(method: String, args: JSONArray): String = checkNotNull(when (method) {
        "genesis" -> genesisHeader
        "tip" -> Node.nativeGetTipHeader()
        "header" -> Node.nativeGetHeader(args.getString(0))
        "header_number" -> Node.nativeGetHeaderByNumber(args.getString(0))
        "peers" -> Node.nativeGetPeers()
        "scripts" -> Node.nativeGetScripts()
        "register" -> {
            check(Node.nativeSetScripts(args.getString(0), 1)) { "Cannot register the CKB wallet for scanning" }
            "true"
        }
        "history" -> Node.nativeGetHistoryAnchor(args.getString(0)) ?: "null"
        "cells" -> Node.nativeGetCells(args.getString(0), args.getString(1), args.getInt(2),
            args.optString(3).takeIf(String::isNotBlank))
        "transactions" -> Node.nativeGetTransactions(args.getString(0), args.getString(1), args.getInt(2),
            args.optString(3).takeIf(String::isNotBlank))
        "transaction" -> Node.nativeGetTransaction(args.getString(0))
        "fetch_transaction" -> Node.nativeFetchTransaction(args.getString(0))
        "fetch_header" -> Node.nativeFetchHeader(args.getString(0))
        "send" -> Node.nativeSendTransaction(args.getString(0))
        else -> error("Unsupported CKB light client request")
    }) { "CKB light client data is unavailable while syncing" }

    override fun onDestroy() {
        peerTunnel?.close()
        super.onDestroy()
    }

    private fun digest(bytes: ByteArray): String {
        val digits = "0123456789abcdef"
        return buildString(64) {
            for (byte in MessageDigest.getInstance("SHA-256").digest(bytes)) {
                append(digits[(byte.toInt() and 0xff) ushr 4])
                append(digits[byte.toInt() and 0x0f])
            }
        }
    }
}

/** Carry the peer's authenticated CKB stream through a TLS WebSocket on mobile networks. */
private class CkbPeerTunnel(private val client: OkHttpClient, private val endpoint: String) : Closeable {
    private val listener = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
    val port get() = listener.localPort
    @Volatile private var connection: Socket? = null

    init {
        thread(name = "ckb-peer-tunnel", isDaemon = true) {
            while (!listener.isClosed) {
                try {
                    listener.accept().use { socket ->
                        connection = socket
                        if (!listener.isClosed) relay(socket)
                    }
                } catch (_: IOException) {
                    // See the next dial from the native client after either transport closes.
                } finally { connection = null }
            }
        }
    }

    private fun relay(socket: Socket) {
        socket.tcpNoDelay = true
        val ready = CountDownLatch(1)
        val request = Request.Builder().url(endpoint).build()
        val tunnel = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) { ready.countDown() }
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                try {
                    if (bytes.size > CkbLightService.MAX_REPLY) socket.close()
                    else socket.getOutputStream().write(bytes.toByteArray())
                } catch (_: IOException) { socket.close() }
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                socket.close()
                ready.countDown()
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { socket.close() }
        })
        try {
            if (!ready.await(12, TimeUnit.SECONDS)) return
            val buffer = ByteArray(64 * 1024)
            val source = socket.getInputStream()
            while (!socket.isClosed) {
                val count = source.read(buffer)
                if (count < 0 || tunnel.queueSize() > CkbLightService.MAX_REPLY || !tunnel.send(buffer.toByteString(0, count))) break
            }
        } finally { tunnel.close(1000, null) }
    }

    override fun close() {
        listener.close()
        connection?.close()
    }
}
