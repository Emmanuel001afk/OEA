package com.oea.launcher.hns

/**
 * Exact package-semantic mappings collected from every split manifest.
 *
 * This deliberately does NOT replace arbitrary `oldPackage.*` strings: such a
 * string may be a real Java class name. Only known package identities, declared
 * permissions, provider authorities, actions, processes, affinities and explicit
 * URI/file/package contexts are rewritten.
 */
internal data class OeaCloneRewritePlan(
    val oldPackage: String,
    val newPackage: String,
    val literals: Map<String, String>
) {
    fun rewriteLiteral(value: String, protectedClassNames: Set<String> = emptySet()): String? {
        if (value.isEmpty() || value in protectedClassNames) return null
        literals[value]?.let { mapped -> return mapped.takeIf { it != value } }

        if (value.startsWith("content://")) {
            val authorityStart = 10
            val authorityEnd = value.indexOf('/', authorityStart).let { if (it < 0) value.length else it }
            val authority = value.substring(authorityStart, authorityEnd)
            val mapped = literals[authority]
            if (mapped != null) {
                return "content://" + mapped + value.substring(authorityEnd)
            }
        }

        val packageContexts = listOf(
            "package:", "/data/data/", "/data/user/0/", "/data/user/",
            "market://details?id=", "https://play.google.com/store/apps/details?id=",
            "https://market.android.com/details?id="
        )
        var rewritten = value
        var changed = false
        for (context in packageContexts) {
            val token = context + oldPackage
            var from = 0
            while (true) {
                val at = rewritten.indexOf(token, from)
                if (at < 0) break
                val end = at + token.length
                val boundary = end == rewritten.length || rewritten[end] in PACKAGE_CONTEXT_BOUNDARIES
                if (boundary) {
                    rewritten = rewritten.substring(0, at) + context + newPackage + rewritten.substring(end)
                    from = at + context.length + newPackage.length
                    changed = true
                } else {
                    from = end
                }
            }
        }
        return rewritten.takeIf { changed }
    }

    companion object {
        private const val PACKAGE_CONTEXT_BOUNDARIES = "/?&#;:"

        fun from(results: Collection<OeaAxmlPatcher.Result>): OeaCloneRewritePlan {
            require(results.isNotEmpty()) { "No patched manifests" }
            val first = results.first()
            val merged = LinkedHashMap<String, String>()
            results.forEach { result ->
                require(result.oldPackage == first.oldPackage && result.newPackage == first.newPackage) {
                    "Every split must belong to the same original and clone package"
                }
                result.literalRewrites.forEach { (old, new) ->
                    val previous = merged.putIfAbsent(old, new)
                    require(previous == null || previous == new) {
                        "Ambiguous compiled literal '$old' is used by two different Android contracts"
                    }
                }
            }
            merged.putIfAbsent(first.oldPackage, first.newPackage)
            return OeaCloneRewritePlan(first.oldPackage, first.newPackage, merged)
        }
    }
}
