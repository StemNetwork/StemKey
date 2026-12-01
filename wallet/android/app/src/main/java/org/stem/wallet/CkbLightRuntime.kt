package org.stem.wallet

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.IBinder
import android.os.Parcel
import android.os.ParcelFileDescriptor
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Routes CKB wallet reads to the verified local store for a light-client profile. */
internal object CkbLightRuntime {
    @Volatile private var context: Context? = null
    private val monitor = Any()
    private var binding: Binding? = null

    fun attach(context: Context) {
        this.context = context.applicationContext
    }

    fun call(config: CkbLightProfile, method: String, vararg args: Any): Any {
        val binder = connect(config)
        val command = Parcel.obtain()
        val reply = Parcel.obtain()
        try {
            command.writeInterfaceToken(CkbLightService.DESCRIPTOR)
            command.writeString(config.encode().toString())
            command.writeString(method)
            command.writeString(JSONArray(args.toList()).toString())
            check(binder.transact(CkbLightService.CALL, command, reply, 0)) { "CKB light client is unavailable" }
            check(reply.readInt() == 0) { reply.readString() ?: "CKB light client request failed" }
            val descriptor = ParcelFileDescriptor.CREATOR.createFromParcel(reply)
            val body = ParcelFileDescriptor.AutoCloseInputStream(descriptor).use { stream ->
                stream.bufferedReader().readText()
            }
            return JSONTokener(body).nextValue()
        } finally {
            reply.recycle()
            command.recycle()
        }
    }

    private fun connect(config: CkbLightProfile): IBinder = synchronized(monitor) {
        val app = checkNotNull(context) { "CKB light client has not been attached to the wallet" }
        binding?.let { previous ->
            val remote = previous.remote
            if (previous.config == config && remote?.isBinderAlive == true) return remote
            if (previous.config != config && remote?.isBinderAlive == true) previous.reset()
            app.unbindService(previous)
            binding = null
        }
        val next = Binding(config)
        check(app.bindService(Intent(app, CkbLightService::class.java), next, Context.BIND_AUTO_CREATE)) {
            "Cannot connect to the CKB light client"
        }
        try {
            check(next.ready.await(8, TimeUnit.SECONDS)) { "Timed out connecting to the CKB light client" }
            checkNotNull(next.remote) { "CKB light client process disconnected" }.also { binding = next }
        } finally {
            if (binding !== next) app.unbindService(next)
        }
    }

    private class Binding(val config: CkbLightProfile) : ServiceConnection {
        val ready = CountDownLatch(1)
        @Volatile var remote: IBinder? = null
        override fun onServiceConnected(name: ComponentName, service: IBinder) {
            remote = service
            ready.countDown()
        }

        override fun onServiceDisconnected(name: ComponentName) { remote = null }

        override fun onNullBinding(name: ComponentName) { ready.countDown() }

        fun reset() {
            val service = remote ?: return
            val command = Parcel.obtain()
            val stopped = CountDownLatch(1)
            val recipient = IBinder.DeathRecipient { stopped.countDown() }
            try {
                service.linkToDeath(recipient, 0)
                command.writeInterfaceToken(CkbLightService.DESCRIPTOR)
                service.transact(CkbLightService.RESET, command, null, IBinder.FLAG_ONEWAY)
                check(stopped.await(8, TimeUnit.SECONDS)) { "Could not change the CKB light client network" }
            } catch (_: android.os.DeadObjectException) {
                // A dead service leaves the next binding free to load its own chain.
            } finally {
                command.recycle()
                if (service.isBinderAlive) service.unlinkToDeath(recipient, 0)
            }
        }
    }
}

internal class CkbLightSyncing(val processed: String, val tip: String) :
    java.io.IOException("CKB light client is syncing ($processed/$tip)")

internal class CkbLightQueries(private val config: CkbLightProfile) {
    private fun call(method: String, vararg args: Any) = CkbLightRuntime.call(config, method, *args)

    fun register(lock: JSONObject): JSONObject {
        var scripts = (call("scripts") as JSONArray).objects()
        fun registered() = scripts.firstOrNull { it.optString("script_type") == "lock" && it.getJSONObject("script").sameCkbScript(lock) }
        registered()?.let { return it }
        val scriptsJson = JSONArray().put(JSONObject().put("script_type", "lock").put("script", lock).put("block_number", "0x0"))
        call("register", scriptsJson.toString())
        scripts = (call("scripts") as JSONArray).objects()
        return checkNotNull(registered()) { "CKB light client did not register this wallet" }
    }

    fun indexerTip(lock: JSONObject): JSONObject {
        val registration = register(lock)
        val snapshot = call("history", lock.toString()) as? JSONObject
        if (snapshot == null) {
            val tip = get("get_tip_header", emptyArray()) as JSONObject
            throw CkbLightSyncing(hexNumber(registration.getString("block_number")), hexNumber(tip.getString("number")))
        }
        check(snapshot.getBoolean("complete") && snapshot.getString("genesisHash") == config.genesis &&
            snapshot.getString("startHeight") == "0" && snapshot.getJSONObject("script").sameCkbScript(lock)) {
            "CKB light client history belongs to another wallet or scan range"
        }
        return JSONObject().put("block_number", "0x" + snapshot.getString("tipHeight").toBigInteger().toString(16))
            .put("block_hash", snapshot.getString("tipHash"))
    }

    fun supports(method: String) = method in setOf("get_block_hash", "get_tip_header", "get_tip_block_number",
        "get_header", "get_header_by_number", "get_cells", "get_transaction", "get_transactions", "send_transaction")

    private fun headerAt(number: Any): JSONObject {
        val hex = number as String
        if (hex == "0x0") return call("genesis") as JSONObject
        val tip = call("tip") as JSONObject
        return tip.takeIf { it.getString("number") == hex } ?: call("header_number", hex) as JSONObject
    }

    fun get(method: String, args: Array<out Any>): Any = when (method) {
        "get_block_hash" -> headerAt(args[0]).getString("hash")
        "get_tip_header" -> call("tip")
        "get_tip_block_number" -> (call("tip") as JSONObject).getString("number")
        "get_header" -> call("header", args[0])
        "get_header_by_number" -> headerAt(args[0])
        "get_cells" -> {
            val search = args[0] as JSONObject
            if (search.optString("script_type") == "lock") register(search.getJSONObject("script"))
            val cursor = args.getOrNull(3)?.takeUnless { it === JSONObject.NULL } ?: ""
            call("cells", search.toString(), args[1], args[2].toString().removePrefix("0x").toInt(16), cursor)
        }
        "get_transaction" -> fetchTransaction(args[0].toString())
        "get_transactions" -> transactions(args)
        "send_transaction" -> call("send", args[0].toString())
        else -> error("Unsupported CKB light client method")
    }

    private fun fetchTransaction(id: String): JSONObject {
        val result = call("transaction", id) as JSONObject
        if (!result.isNull("transaction")) return result
        // Queue proof retrieval on the peer connection. Keep pending receipts and cached history visible.
        call("fetch_transaction", id)
        return result
    }

    private fun transactions(args: Array<out Any>): JSONObject {
        val search = args[0] as JSONObject
        val lock = search.getJSONObject("script")
        require(search.getString("script_type") == "lock") { "CKB light client activity requires a wallet Lock" }
        register(lock)
        val order = args[1].toString()
        val cap = args[2].toString().removePrefix("0x").toInt(16)
        var cursor = args.getOrNull(3)?.takeUnless { it === JSONObject.NULL }?.toString().orEmpty()
        val group = search.optBoolean("group_by_transaction")
        val filter = search.optJSONObject("filter")
        val blockRange = filter?.optJSONArray("block_range")
        val asset = filter?.optJSONObject("script")
        val output = JSONArray()
        var last: JSONObject? = null
        val transactions = mutableMapOf<String, JSONObject>()
        val seen = mutableSetOf<String>()
        for (batch in 0 until 32) {
            val page = call("transactions", search.toString(), order, 12, cursor) as JSONObject
            val rows = page.getJSONArray("objects").objects()
            if (rows.isEmpty()) {
                return JSONObject().put("objects", output).put("last_cursor", cursor.takeIf { output.length() == cap } ?: "0x")
            }
            val returned = page.getString("last_cursor")
            check(returned.length >= 36 && returned != cursor && seen.add(returned)) { "CKB light client cursor did not advance" }
            val prefix = returned.dropLast(34)
            for (row in rows) {
                val transaction = row.getJSONObject("transaction")
                val id = transaction.getString("hash")
                val height = row.getString("block_number")
                val heightValue = height.removePrefix("0x").toLong(16)
                val index = row.getString("io_index").removePrefix("0x").toInt(16)
                val side = row.getString("io_type")
                val cell = if (side == "input") {
                    val point = transaction.getJSONArray("inputs").getJSONObject(index).getJSONObject("previous_output")
                    val sourceId = point.getString("tx_hash")
                    val source = transactions.getOrPut(sourceId) {
                        (call("transaction", sourceId) as JSONObject).getJSONObject("transaction")
                    }
                    source.getJSONArray("outputs").getJSONObject(point.getString("index").removePrefix("0x").toInt(16))
                } else transaction.getJSONArray("outputs").getJSONObject(index)
                val correctRange = blockRange == null || heightValue in
                    blockRange.getString(0).removePrefix("0x").toLong(16) until blockRange.getString(1).removePrefix("0x").toLong(16)
                if (correctRange && cell.getJSONObject("lock").sameCkbScript(lock) &&
                    (asset == null || cell.optJSONObject("type")?.sameCkbScript(asset) == true)) {
                    if (!group || last?.getString("tx_hash") != id) {
                        if (output.length() == cap) return JSONObject().put("objects", output).put("last_cursor", cursor)
                        val next = JSONObject().put("tx_hash", id).put("block_number", height).put("tx_index", row.getString("tx_index"))
                        last = next
                        output.put(next)
                    }
                    if (group) {
                        val current = checkNotNull(last)
                        val cells = current.optJSONArray("cells") ?: JSONArray().also { current.put("cells", it) }
                        cells.put(JSONArray().put(side).put(row.getString("io_index")))
                    } else {
                        checkNotNull(last).put("io_type", side).put("io_index", row.getString("io_index"))
                    }
                }
                cursor = prefix + heightValue.toString(16).padStart(16, '0') +
                    row.getString("tx_index").removePrefix("0x").padStart(8, '0') +
                    index.toString(16).padStart(8, '0') + if (side == "input") "00" else "01"
            }
            check(cursor == returned) { "CKB light client returned an invalid activity cursor" }
        }
        error("CKB light client activity scan exceeded its page budget")
    }

    private fun hexNumber(wire: String) = wire.removePrefix("0x").toBigInteger(16).toString()
}

private fun JSONObject.sameCkbScript(other: JSONObject) =
    getString("code_hash") == other.getString("code_hash") && getString("hash_type") == other.getString("hash_type") &&
        getString("args") == other.getString("args")
