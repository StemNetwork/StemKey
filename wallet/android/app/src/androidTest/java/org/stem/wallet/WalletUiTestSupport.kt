package org.stem.wallet

import android.app.Application
import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.util.Base64
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.ComposeContentTestRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performSemanticsAction
import androidx.core.app.ActivityOptionsCompat
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URI

internal fun walletFixtureRpc(rpc: URI, method: String, vararg params: Any): Any {
    val request = JSONObject().put("jsonrpc", "2.0").put("id", 1).put("method", method).put("params", JSONArray(params.toList()))
    val connection = rpc.toURL().openConnection() as HttpURLConnection
    try {
        connection.connectTimeout = 4_000
        connection.readTimeout = 4_000
        connection.requestMethod = "POST"
        connection.doOutput = true
        connection.outputStream.use { it.write(request.toString().toByteArray()) }
        return JSONObject(connection.inputStream.bufferedReader().use { it.readText() }).get("result")
    } finally { connection.disconnect() }
}

internal fun ComposeContentTestRule.navigateUp(destination: String, scroll: Boolean = false) {
    val link = onNode(hasTestTag("wallet-up-link") and hasText(destination))
    if (scroll) link.performScrollTo()
    link.assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
}

internal fun ComposeContentTestRule.chooseAssetNetwork(action: String, chain: String) {
    onNodeWithTag("wallet-$action").performScrollTo().assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
    if (action == "send") onNodeWithTag("wallet-send-options").performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
    onNodeWithTag("wallet-$action-$chain").assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
}

internal fun ComposeContentTestRule.openAssetOptions() {
    onNodeWithTag("asset-options").performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
}

internal fun ComposeContentTestRule.chooseAssetOption(tag: String) {
    openAssetOptions()
    onNodeWithTag(tag).assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
}

internal fun ComposeContentTestRule.setActivityFiltersVisible(visible: Boolean) {
    val tag = "activity-search-toggle"
    onNodeWithTag("wallet-activity").performScrollToNode(hasTestTag(tag))
    val panelOpen = onAllNodes(hasTestTag("activity-search-panel")).fetchSemanticsNodes().isNotEmpty()
    if (panelOpen != visible) onNodeWithTag(tag).performSemanticsAction(SemanticsActions.OnClick)
}

internal fun ComposeContentTestRule.chooseActivityFilter(tag: String, keepOpen: Boolean = false) {
    val list = onNodeWithTag("wallet-activity")
    val toggle = "activity-filters-toggle"
    list.performScrollToNode(hasTestTag(toggle))
    if (onAllNodes(hasTestTag("activity-filters-panel")).fetchSemanticsNodes().isEmpty()) {
        onNodeWithTag(toggle).performSemanticsAction(SemanticsActions.OnClick)
    }
    list.performScrollToNode(hasTestTag(tag))
    onNodeWithTag(tag).performSemanticsAction(SemanticsActions.OnClick)
    if (!keepOpen) onNodeWithTag(toggle).performSemanticsAction(SemanticsActions.OnClick)
}

internal fun writeSporeTestCover(file: File): File {
    val image = android.graphics.Bitmap.createBitmap(560, 560, android.graphics.Bitmap.Config.ARGB_8888)
    try {
        val canvas = android.graphics.Canvas(image)
        val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)
        paint.shader = android.graphics.RadialGradient(280f, 265f, 390f,
            intArrayOf(0xff203b9b.toInt(), 0xff130e3b.toInt(), 0xff060b1c.toInt()), null, android.graphics.Shader.TileMode.CLAMP)
        canvas.drawRect(0f, 0f, 560f, 560f, paint)
        paint.shader = null
        for (ring in 1..7) {
            val radius = 60f + ring * 28f
            paint.style = android.graphics.Paint.Style.STROKE
            paint.strokeWidth = if (ring % 3 == 0) 2.5f else 1f
            paint.color = if (ring % 3 == 0) 0xaca16eff.toInt() else 0x7973a4ff
            canvas.drawCircle(280f, 280f, radius, paint)
        }
        for (ring in 8 downTo 0) {
            val radius = 26f + ring * 18f
            val shape = android.graphics.Path()
            for (corner in 0..5) {
                val angle = Math.PI * (corner / 3.0 - .5 + ring * .028)
                val x = 280f + (kotlin.math.cos(angle) * radius).toFloat()
                val y = 280f + (kotlin.math.sin(angle) * radius).toFloat()
                if (corner == 0) shape.moveTo(x, y) else shape.lineTo(x, y)
            }
            shape.close()
            paint.style = android.graphics.Paint.Style.FILL
            paint.color = if (ring == 0) 0xffc6fdff.toInt() else 0xff10284c.toInt() + (8 - ring) * 0x030705
            canvas.drawPath(shape, paint)
            paint.style = android.graphics.Paint.Style.STROKE
            paint.color = if (ring % 2 == 0) 0xff7cf4ff.toInt() else 0xff8b7dff.toInt()
            paint.strokeWidth = 2f
            canvas.drawPath(shape, paint)
        }
        check(file.outputStream().use { image.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it) })
    } finally { image.recycle() }
    return file
}

internal fun isolatedApplication(context: Context, directory: File): Application {
    check(directory.exists() || directory.mkdirs())
    return object : Application() {
        init { attachBaseContext(context) }
        override fun getNoBackupFilesDir(): File = directory
    }
}

internal fun testWalletModel(context: Application, store: ViewModelStore): WalletModel = ViewModelProvider.create(store,
    viewModelFactory { initializer { WalletModel(context) } })[WalletModel::class]

internal fun testHash(byte: String) = "0x" + byte.repeat(32)

internal fun testOfflineVaultProposal(profile: JSONObject, name: String, title: String,
    proposer: ByteArray, payee: ByteArray, amount: String = "155"): Pair<SharedSpace, SpaceProposal> {
    val first = NativeWallet.json("account", profile, proposer).getString("ckb")
    val second = NativeWallet.json("account", profile, payee).getString("ckb")
    val definition = JSONObject().put("format", SPACE_FORMAT).put("genesis", testHash("01"))
        .put("name", name).put("threshold", 2).put("unlock_at", 0).put("members", JSONArray(listOf(first, second)))
    val request = JSONObject().put("profile", profile).put("definition", definition)
    val policy = NativeWallet.json("space_policy", request)
    val output = JSONObject().put("capacity", "0x6fc23ac00").put("lock", policy.getJSONObject("lock")).put("type", JSONObject.NULL)
    val origin = JSONObject().put("version", "0x0").put("cell_deps", JSONArray()).put("header_deps", JSONArray())
        .put("inputs", JSONArray(listOf(JSONObject().put("previous_output", outPoint(testHash("12"))).put("since", "0x0"))))
        .put("outputs", JSONArray(listOf(output))).put("outputs_data", JSONArray(listOf("0x"))).put("witnesses", JSONArray())
    val hash = NativeWallet.run("ckb_transaction_hash", origin) as String
    val material = JSONObject().put("out_point", outPoint(hash)).put("output", output).put("output_data", "0x")
    val packet = NativeWallet.json("space_compose", request.put("title", title).put("recipient", second).put("amount", amount)
        .put("fee", "0.01").put("approval_deadline", peerNow() + 86400).put("cells", JSONArray(listOf(material)))).getJSONObject("packet")
    packet.put("origins", JSONArray(listOf(origin)))
    val approved = NativeWallet.json("space_approve", JSONObject().put("profile", profile).put("packet", packet), proposer)
    return SharedSpace.read(policy) to SpaceProposal.read(approved)
}


internal fun testPortableWebsiteResult() = SavedWebsiteResult("1b95ec00-c962-47e6-98b0-7eed608a9320",
    "${testHash("01")}/${testHash("04")}", "https://studio.example", 1, AppRequestKind.PAYMENT, "Workshop payment",
    JSONObject().put("chain", "stem").put("txId", testHash("42")).put("transaction", "0x1234").toString())

internal fun testWalletProfile(name: String): JSONObject = JSONObject().put("version", 1).put("name", name)
    .put("ckb", JSONObject().put("rpc", "https://ckb.invalid").put("hrp", "ckt").put("genesis", testHash("01"))
        .put("secp_dep", outPoint(testHash("03"))))
    .put("stem", JSONObject().put("host", "stem.invalid").put("port", 4000).put("network", testHash("02"))
        .put("genesis", testHash("04")).put("lock_dep", outPoint(testHash("05"))).put("lock_code", testHash("06"))
        .put("committee", "0x${leHex(0, 8)}${leHex(1, 8)}${"66".repeat(32)}${leHex(1, 8)}"))

internal fun testPaymentAssetProfile(argument: String): JSONObject {
    val fixture = JSONObject(Base64.decode(argument, Base64.DEFAULT).toString(Charsets.UTF_8))
    return testWalletProfile("Workshop devnet").apply {
        getJSONObject("ckb").put("rpc", "http://10.0.2.2:${fixture.getInt("ckb_port")}")
        getJSONObject("stem").put("host", "10.0.2.2").put("port", fixture.getInt("stem_port"))
        put("bridge", fixture.getJSONObject("bridge"))
    }
}

internal fun testStandaloneCkbTokenProfile(argument: String): JSONObject {
    val fixture = JSONObject(Base64.decode(argument, Base64.DEFAULT).toString(Charsets.UTF_8))
    return testWalletProfile("Standalone xUDT devnet").apply {
        getJSONObject("ckb").put("rpc", "http://10.0.2.2:${fixture.getInt("ckb_port")}")
            .put("payment_tokens", fixture.getJSONArray("ckb_payment_tokens"))
        getJSONObject("stem").put("host", "10.0.2.2").put("port", fixture.getInt("stem_port"))
    }
}

internal class TestDocumentPicker : ActivityResultRegistry(), ActivityResultRegistryOwner {
    override val activityResultRegistry: ActivityResultRegistry get() = this
    var result: Uri? = null
    var launches = 0
        private set

    override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?) {
        val selected = result
        result = null
        launches++
        Handler(Looper.getMainLooper()).post { dispatchResult(requestCode, selected) }
    }
}
