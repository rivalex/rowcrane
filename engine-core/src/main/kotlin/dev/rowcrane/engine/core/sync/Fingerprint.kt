package dev.rowcrane.engine.core.sync

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.math.BigDecimal
import java.math.BigInteger
import java.security.MessageDigest

/**
 * SHA-256 (hex) over a canonical encoding of a sync request and its changes. Every value carries a type tag
 * and a length prefix, so two different inputs never encode equal.
 */
public object Fingerprint {

    private const val FORMAT_VERSION = 1

    /**
     * @param changes changes per table name; changes whose key is excluded in the request are left out.
     */
    public fun compute(request: SyncRequest, changes: Map<String, List<Change>>): String {
        val bytes = ByteArrayOutputStream()
        val out = DataOutputStream(bytes)
        out.writeInt(FORMAT_VERSION)
        listOf(
            request.sourceId, request.sourceDatabase, request.sourceSchema,
            request.targetId, request.targetDatabase, request.targetSchema,
        ).forEach { string(out, it) }
        out.writeInt(request.operations.size)
        request.operations.sortedBy { it.ordinal }.forEach { string(out, it.name) }
        out.writeInt(request.tables.size)
        for (table in request.tables) {
            string(out, table.name)
            strings(out, table.key)
            strings(out, table.compare)
            strings(out, table.keepTarget)
            val excluded = (request.excluded[table.name] ?: emptySet()).map { encode(it) }.toSet()
            out.writeInt(excluded.size)
            excluded.sorted().forEach { string(out, it) }
            val kept = (changes[table.name] ?: emptyList()).filter { encode(it.key) !in excluded }
            out.writeInt(kept.size)
            for (change in kept) {
                when (change) {
                    is Insert -> {
                        string(out, Operation.INSERT.name)
                        values(out, change.key)
                        values(out, change.after)
                    }
                    is Update -> {
                        string(out, Operation.UPDATE.name)
                        values(out, change.key)
                        values(out, change.after)
                    }
                    is Delete -> {
                        string(out, Operation.DELETE.name)
                        values(out, change.key)
                        values(out, emptyList())
                    }
                }
            }
        }
        out.flush()
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes.toByteArray())
        return digest.joinToString("") { "%02x".format(it) }
    }

    private fun encode(values: List<Any?>): String {
        val bytes = ByteArrayOutputStream()
        values(DataOutputStream(bytes), values)
        return String(bytes.toByteArray(), Charsets.ISO_8859_1)
    }

    private fun strings(out: DataOutputStream, values: List<String>) {
        out.writeInt(values.size)
        values.forEach { string(out, it) }
    }

    private fun string(out: DataOutputStream, value: String) = tagged(out, 1, value.toByteArray(Charsets.UTF_8))

    private fun values(out: DataOutputStream, values: List<Any?>) {
        out.writeInt(values.size)
        for (v in values) {
            when (v) {
                null -> tagged(out, 0, ByteArray(0))
                is String -> string(out, v)
                is BigDecimal, is BigInteger, is Int, is Long, is Short, is Byte ->
                    tagged(out, 2, number(v).toByteArray(Charsets.UTF_8))
                is ByteArray -> tagged(out, 3, v)
                else -> tagged(out, 4, v.toString().toByteArray(Charsets.UTF_8))
            }
        }
    }

    private fun number(v: Any): String {
        val d = toBigDecimal(v)
        return if (d.signum() == 0) "0" else d.stripTrailingZeros().toPlainString()
    }

    private fun tagged(out: DataOutputStream, tag: Int, bytes: ByteArray) {
        out.writeByte(tag)
        out.writeInt(bytes.size)
        out.write(bytes)
    }
}
