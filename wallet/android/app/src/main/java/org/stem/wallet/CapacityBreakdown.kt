package org.stem.wallet

import org.json.JSONObject
import java.math.BigInteger

internal data class CapacityBreakdown(
    val height: Long,
    val complete: Boolean,
    val available: BigInteger,
    val pending: BigInteger,
    val held: BigInteger,
    val immature: BigInteger,
) {
    val total: BigInteger get() = available + pending + held + immature

    companion object {
        fun read(rows: JSONObject, height: Long, complete: Boolean, reserved: Set<String>, immature: Set<String>): CapacityBreakdown {
            var available = BigInteger.ZERO
            var pending = BigInteger.ZERO
            var held = BigInteger.ZERO
            var immatureCapacity = BigInteger.ZERO
            for (row in rows.getJSONArray("cells").objects()) {
                val key = row.getJSONObject("out_point").outPointBytes()
                val capacity = row.getString("capacity").toBigInteger()
                when {
                    key in reserved -> pending += capacity
                    !row.getBoolean("plain") -> held += capacity
                    key in immature -> immatureCapacity += capacity
                    else -> available += capacity
                }
            }
            return CapacityBreakdown(height, complete, available, pending, held, immatureCapacity)
        }
    }
}
