package app.castpanel.capture

/**
 * Pure whitelist resolver (WH018 B2 / WH019 T6 / U11): package names ->
 * UIDs for AudioPlaybackCaptureConfiguration.addMatchingUid. Uninstalled
 * packages and unresolvable UIDs are dropped (caller surfaces them); the
 * input is deduped preserving order; an empty resolution means "refuse cast".
 * Keeping this android-free lets JVM tests drive it with fake lookups.
 */
internal object WhitelistResolver {

    data class Resolution(
        /** (package, uid) pairs actually applied, in whitelist order. */
        val entries: List<Pair<String, Int>>,
        /** Packages dropped because they are uninstalled / have no UID. */
        val dropped: List<String>,
        val duplicatesRemoved: Int,
    ) {
        val uids: List<Int> get() = entries.map { it.second }
        val packages: List<String> get() = entries.map { it.first }
        val isEmpty: Boolean get() = entries.isEmpty()
    }

    fun resolve(packages: List<String>, uidOf: (String) -> Int?): Resolution {
        val seen = LinkedHashSet<String>()
        var dupes = 0
        val entries = mutableListOf<Pair<String, Int>>()
        val dropped = mutableListOf<String>()
        for (pkg in packages) {
            val name = pkg.trim()
            if (name.isEmpty()) continue
            if (!seen.add(name)) {
                dupes++
                continue
            }
            val uid = uidOf(name)
            if (uid == null) dropped += name else entries += name to uid
        }
        return Resolution(entries, dropped, dupes)
    }
}
