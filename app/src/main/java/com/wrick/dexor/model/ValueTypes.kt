package com.wrick.dexor.model

import androidx.compose.runtime.Immutable

/**
 * Type-safe zero-overhead wrapper for an Android package name (e.g. "com.wrick.dexor").
 * Unboxed at compile time on ART/JVM while preventing mix-ups with other strings.
 */
@Immutable
@JvmInline
value class PackageName(val value: String) {
    override fun toString(): String = value
}

/**
 * Type-safe zero-overhead wrapper for an ART `cmd package compile -m <mode>` filter ID.
 */
@Immutable
@JvmInline
value class CompileModeId(val value: String) {
    override fun toString(): String = value

    companion object {
        val Verify = CompileModeId("verify")
        val Space = CompileModeId("space")
        val Speed = CompileModeId("speed")
        val Everything = CompileModeId("everything")
    }
}

/**
 * Type-safe zero-overhead wrapper for a reported ART dexopt compiler filter status.
 */
@Immutable
@JvmInline
value class DexStatus(val value: String) {
    override fun toString(): String = value

    companion object {
        val Unknown = DexStatus("unknown")
        val NotAvailable = DexStatus("N/A")
    }
}

/**
 * Type-safe zero-overhead wrapper for a reported ART dexopt compilation trigger reason.
 */
@Immutable
@JvmInline
value class DexReason(val value: String) {
    override fun toString(): String = value

    companion object {
        val Unknown = DexReason("unknown")
        val NotAvailable = DexReason("N/A")
        val Cmdline = DexReason("cmdline")
    }
}
