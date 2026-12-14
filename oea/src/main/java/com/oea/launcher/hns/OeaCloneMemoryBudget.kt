package com.oea.launcher.hns

import java.io.File

/**
 * How much of the clone builder's process heap a build may plan to use.
 *
 * The builder runs in `com.oea.launcher:clone`, which Android starts with the
 * same 128 MiB max heap as every other process of the app. AEM Store reached it
 * while ARSCLib was indexing `resources.arsc`:
 *
 * ```
 * OutOfMemoryError: Failed to allocate a 56 byte allocation with 64944 free
 * bytes and 63KB until OOM, target footprint 134217728, growth limit 134217728
 * ```
 *
 * The allocation that failed was 56 bytes — the graph was already as large as
 * the heap. Two things follow. First, every product of a rewritten binary
 * (the input array, ARSCLib's parsed graph and its serialised output) is alive
 * at the same time, so the largest table that can be rewritten is a fraction of
 * the heap, not the whole of it. Second, the `largeHeap` that the manifest
 * declares is worth honouring: on most phones it is 256 MiB or more, which
 * turns "AEM Store cannot be cloned" into a build that fits.
 *
 * The estimate is deliberately rough and openly labelled as such: it is a
 * safety margin, not a measurement. Its job is to refuse a build that cannot
 * fit *before* the phone is close to an OOM, so the failure is an explanation
 * instead of a stack trace.
 */
internal object OeaCloneMemoryBudget {
    /** Fraction of the heap a rewrite may plan to hold at its peak. */
    const val REWRITE_SHARE = 0.5

    /** A build that cannot fit in the minimum plan is refused outright. */
    const val MIN_BUDGET_BYTES = 48L * 1024L * 1024L

    /**
     * ARSCLib's parsed table plus its serialised output, alongside the exact
     * input array [OeaCloneHeapPolicy.readExact] holds: roughly three to four
     * times the file. `4x` is the number used for the refusal below.
     */
    const val REWRITE_FACTOR = 4L

    data class Plan(val budgetBytes: Long, val maxRewriteBytes: Long, val maxDexBytes: Long) {
        fun describe(): String = buildString {
            append("heap budget ${mb(budgetBytes)} MB; ")
            append("largest rewritable entry ${mb(maxRewriteBytes)} MB")
        }

        companion object {
            fun mb(bytes: Long): Long = bytes / (1024L * 1024L)
        }
    }

    /**
     * [runtimeMaxBytes] is `Runtime.maxMemory()` of the process that will do the
     * work — its real ceiling, not a guess at the device's RAM.
     */
    fun plan(runtimeMaxBytes: Long): Plan {
        val budget = (runtimeMaxBytes * REWRITE_SHARE).toLong().coerceAtLeast(0L)
        val maxRewrite = (budget / REWRITE_FACTOR).coerceAtLeast(0L)
        return Plan(
            budgetBytes = budget,
            maxRewriteBytes = maxRewrite,
            // A DEX is read, possibly re-indexed and written; the same margin
            // keeps a single DEX from monopolising the budget.
            maxDexBytes = maxRewrite.coerceAtMost(OeaCloneBinaryRewriter.MAX_DEX_BYTES)
        )
    }

    /** `Runtime.maxMemory()` for the process this code is running in. */
    fun runtimeMaxBytes(): Long = Runtime.getRuntime().maxMemory()

    /**
     * The refusal a person can act on, or null when [declaredBytes] fits.
     *
     * The wording matters: "the phone is out of memory" would be wrong (Home
     * was running, the original app was running) and "try again" would be a
     * lie, because the same build fails the same way. What is true is that this
     * one entry is larger than the heap the isolated builder is given, while
     * the app and Home are untouched.
     */
    fun refuseIfTooLarge(label: String, declaredBytes: Long, plan: Plan): String? {
        if (declaredBytes <= plan.maxRewriteBytes) return null
        if (declaredBytes <= 0) return null
        return "$label is ${Plan.mb(declaredBytes)} MB; the clone builder can safely rewrite " +
            "up to ${Plan.mb(plan.maxRewriteBytes)} MB of one entry in the ${Plan.mb(plan.budgetBytes)} MB " +
            "it plans to use. This app is larger than OEA can clone on this phone, and retrying will " +
            "fail the same way. Your original app is untouched and still launches normally."
    }

    /**
     * Turns a caught OOM into the same kind of sentence, for the case the
     * estimate missed. Kept here so both paths read alike.
     */
    fun explainOutOfMemory(error: OutOfMemoryError, plan: Plan): String =
        "The isolated clone builder ran out of its ${Plan.mb(plan.budgetBytes * 2)} MB planning " +
            "allowance while parsing this APK. Home and the original app stayed running, and nothing " +
            "was installed. Retrying will fail the same way. (${
                error.message.orEmpty().take(240)
            })"

    /**
     * The largest entry a build will be asked to rewrite, from ZIP central
     * directory sizes only — nothing is decompressed or read to find out.
     */
    fun largestEntryBytes(apk: File): Long = runCatching {
        java.util.zip.ZipFile(apk).use { zip ->
            zip.entries().asSequence()
                .filter { !it.isDirectory }
                .maxOfOrNull { it.size }
                ?: 0L
        }
    }.getOrDefault(0L)
}
