package com.nervosnetwork.ckblightclient

/** The verified read and broadcast entry points of the bundled Pocket Node JNI library. */
object LightClientNative {
    init { System.loadLibrary("ckb_light_client_lib") }

    interface StatusCallback {
        fun onStatusChange(status: String, data: String)
    }

    external fun nativeInit(configPath: String, statusCallback: StatusCallback): Boolean
    external fun nativeStart(): Boolean
    external fun nativeStop(): Boolean
    external fun nativeGetTipHeader(): String?
    external fun nativeGetGenesisBlock(): String?
    external fun nativeGetHeader(hash: String): String?
    external fun nativeGetHeaderByNumber(blockNumber: String): String?
    external fun nativeFetchHeader(hash: String): String?
    external fun nativeSetScripts(scriptsJson: String, command: Int): Boolean
    external fun nativeGetScripts(): String?
    external fun nativeGetHistoryAnchor(scriptJson: String): String?
    external fun nativeGetCells(searchKeyJson: String, order: String, limit: Int, cursor: String?): String?
    external fun nativeGetTransactions(searchKeyJson: String, order: String, limit: Int, cursor: String?): String?
    external fun nativeGetTransaction(hash: String): String?
    external fun nativeFetchTransaction(hash: String): String?
    external fun nativeSendTransaction(txJson: String): String?
    external fun nativeGetPeers(): String?
}
