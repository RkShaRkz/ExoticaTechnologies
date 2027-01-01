package exoticatechnologies.util

import com.fs.starfarer.api.combat.ShipVariantAPI
import exoticatechnologies.util.datastructures.Optional
import java.lang.ref.WeakReference

/**
 * Callback for [ModuleSlotPathsUtils.forEachModuleVariantWithSlotPath].
 *
 * A dedicated SAM keeps Java callers free of `Unit.INSTANCE` while letting Kotlin callers pass a
 * lambda, matching [ModuleVariantAction].
 */
fun interface SlotPathVariantAction {
    /**
     * Receives one module and its ship-relative slot path.
     *
     * The path is passed with the variant so callers can key by position without walking the tree
     * a second time to rediscover where that variant instance sat.
     */
    fun accept(variant: ShipVariantAPI, slotPath: String)
}

/**
 * Locates station modules by where they are mounted on their ship.
 *
 * A hullVariantId says what a module is, not which one it is. Ships can mount the same module
 * variant in several slots, so id-only keys collapse distinct modules into one. A slot path is a
 * String built from stable slot ids, so it survives the stock/REFIT/combat object churn that makes
 * variant instances unusable as keys.
 *
 * Format: root is [ROOT_SLOT_PATH] (empty), a root-mounted module is its slot id, and deeper
 * modules join slot ids with `/`, outermost first.
 */
object ModuleSlotPathsUtils {
    /** The root's path is empty because the root is mounted in no slot; callers need one stable root key. */
    const val ROOT_SLOT_PATH: String = ""

    /**
     * Marker for a graph that cannot be placed on the ship.
     *
     * It mirrors VariantTagProvider's EXOTICA_INDICATOR style so an unreadable graph can be read
     * under a key that no hull slot can ever produce, instead of being silently dropped.
     */
    const val UNPLACED_INDICATOR: String = "$\$UNPLACED$$"

    private const val SLOT_SEPARATOR: Char = '/'

    /**
     * Weak identity reference to a variant.
     *
     * The weak reference points directly at the variant, so the GC can reclaim it at any time
     * (combat end, refit churn). `hashCode` is frozen at construction so keys stay stable in a
     * HashMap even after the referent is cleared, and identity is used rather than equals/hashCode
     * so identical sibling modules never collapse into one key.
     */
    private class WeakVariantRef(value: ShipVariantAPI) : WeakReference<ShipVariantAPI>(value) {
        val identityHash: Int = System.identityHashCode(value)

        /**
         * Compares by current referent identity.
         *
         * Returns false when this side has been cleared: a collected key must never match a live
         * one, so stale entries can only be dropped by pruning, not by accidental key collision.
         */
        fun isSameAs(other: WeakVariantRef): Boolean {
            val mine = get() ?: return false
            return mine === other.get()
        }
    }

    /** Pair of (ship root, target variant) weakly held by identity. Values are only Strings/Optionals. */
    private class VariantPathKey(root: ShipVariantAPI, target: ShipVariantAPI) {
        val rootRef = WeakVariantRef(root)
        val targetRef = WeakVariantRef(target)
        private val keyHash: Int = 31 * rootRef.identityHash + targetRef.identityHash

        override fun hashCode(): Int = keyHash

        override fun equals(other: Any?): Boolean {
            if (this === other) return true
            if (other !is VariantPathKey) return false
            return rootRef.isSameAs(other.rootRef) && targetRef.isSameAs(other.targetRef)
        }
    }

    // Stored as String? (null = unplaceable) with containsKey for hit detection: Optional is an
    // inline class over a nullable Any?, so Optional.empty() would erase to null and be
    // indistinguishable from a cache miss if stored directly.
    private val instancePathCache = HashMap<VariantPathKey, String?>()
    private val graphRootPathCache = HashMap<VariantPathKey, String?>()
    private var accessCounter = 0L

    /** Amortized cleanup of key shells whose referents the GC has already reclaimed. */
    private const val PRUNE_INTERVAL = 512L

    /**
     * Drops all memoized slot paths. Needed only at lifecycle boundaries (application/game load);
     * normal cleanup is handled by weak references plus periodic pruning.
     */
    @JvmStatic
    fun clearCache() {
        synchronized(instancePathCache) { instancePathCache.clear() }
        synchronized(graphRootPathCache) { graphRootPathCache.clear() }
    }

    /**
     * Periodically prunes both caches on the lookup path.
     *
     * Per-frame reads call these caches constantly, so an access-based cadence avoids a dedicated
     * lifecycle hook while keeping GC-cleared key shells from accumulating without bound.
     */
    private fun pruneIfNeeded() {
        if (++accessCounter % PRUNE_INTERVAL != 0L) return
        prune(instancePathCache)
        prune(graphRootPathCache)
    }

    /**
     * Removes entries whose root or target variant has been garbage-collected.
     *
     * The HashMap keeps the key shell reachable, but the weak referents inside it do not; once a
     * referent is cleared the entry is unrecoverable and only wastes map space.
     */
    private fun prune(cache: HashMap<VariantPathKey, String?>) {
        synchronized(cache) {
            val iter = cache.entries.iterator()
            while (iter.hasNext()) {
                val key = iter.next().key
                if (key.rootRef.get() == null || key.targetRef.get() == null) {
                    iter.remove()
                }
            }
        }
    }

    /**
     * Returns a cached slot path for a (root, target) pair, or null when the pair was not seen.
     *
     * `null` return means cache miss; a present `Optional` means a cached hit (empty = known
     * unplaceable). This preserves negative results without colliding with the cache-miss signal.
     */
    private fun cachedPath(
        cache: HashMap<VariantPathKey, String?>,
        root: ShipVariantAPI,
        target: ShipVariantAPI
    ): Optional<String>? {
        pruneIfNeeded()
        return synchronized(cache) {
            val key = VariantPathKey(root, target)
            if (cache.containsKey(key)) Optional.ofNullable(cache[key]) else null
        }
    }

    /**
     * Stores a resolved slot path for a (root, target) pair.
     *
     * Empty paths are stored as `null` so unplaceable results are memoized as first-class hits;
     * the Optional wrapper is only the caller-facing form, not the storage form.
     */
    private fun rememberPath(
        cache: HashMap<VariantPathKey, String?>,
        root: ShipVariantAPI,
        target: ShipVariantAPI,
        path: Optional<String>
    ) {
        synchronized(cache) { cache[VariantPathKey(root, target)] = path.orElse(null) }
    }

    /**
     * Builds a child path from its parent path.
     *
     * Direct children avoid allocation because they are the common case; deeper paths need the
     * separator to remain unambiguous.
     */
    @JvmStatic
    fun childSlotPath(parentSlotPath: String, slotId: String): String {
        return if (parentSlotPath.isEmpty()) {
            slotId
        } else {
            parentSlotPath + SLOT_SEPARATOR + slotId
        }
    }

    /**
     * Joins a graph-relative path onto the path of the graph's root.
     *
     * This lets one graph's internal node be named on the whole ship without guessing from ids.
     */
    @JvmStatic
    fun joinSlotPaths(parentSlotPath: String, relativeSlotPath: String): String {
        return if (relativeSlotPath.isEmpty()) {
            parentSlotPath
        } else {
            childSlotPath(parentSlotPath, relativeSlotPath)
        }
    }

    /**
     * Walks every module descendant with its path.
     *
     * Callers that already stand on a node need the path at the same time as the node; otherwise
     * they would repeat the walk to reconstruct a key. The receiver itself is not visited, matching
     * [ShipVariantAPI.forEachModuleVariant].
     */
    @JvmStatic
    fun forEachModuleVariantWithSlotPath(root: ShipVariantAPI, rootSlotPath: String, action: SlotPathVariantAction) {
        val stationModules: Map<String, String>? = root.stationModules
        if (stationModules == null) {
            return
        }
        for (slotId in stationModules.keys) {
            val child: ShipVariantAPI? = root.getModuleVariant(slotId)
            if (child != null) {
                val childPath = childSlotPath(rootSlotPath, slotId)
                action.accept(child, childPath)
                forEachModuleVariantWithSlotPath(child, childPath, action)
            }
        }
    }

    /**
     * Finds where a variant instance sits in a tree, memoized by (shipRoot, target) identity.
     *
     * Slot paths rarely change for a given pair of objects, while per-frame readers call this
     * repeatedly (combat/campaign hullmod callbacks). Weak keys keep the memo bounded to live
     * object graphs; a refit/fixVariant replacement produces a new root instance and thus a new
     * key, so no stale path survives a refit.
     *
     * Identity is used only for this lookup and never stored: two equal modules may still be
     * different slots, while a shared stock object can appear in several slots and then has one
     * physical set of tags.
     */
    fun findInstanceSlotPath(shipRoot: ShipVariantAPI, target: ShipVariantAPI): Optional<String> {
        cachedPath(instancePathCache, shipRoot, target)?.let { return Optional.of(it) }
        val path = if (shipRoot === target) {
            Optional.of(ROOT_SLOT_PATH)
        } else {
            findInstanceSlotPathBelow(shipRoot, ROOT_SLOT_PATH, target)
        }
        rememberPath(instancePathCache, shipRoot, target, path)
        return path
    }

    /**
     * Recursive helper for [findInstanceSlotPath].
     *
     * Keeping the recursion separate lets the public API express the root special case once.
     */
    private fun findInstanceSlotPathBelow(parent: ShipVariantAPI, parentSlotPath: String, target: ShipVariantAPI): Optional<String> {
        val stationModules: Map<String, String>? = parent.stationModules
        if (stationModules == null) {
            return Optional.empty()
        }
        for (slotId in stationModules.keys) {
            val child: ShipVariantAPI? = parent.getModuleVariant(slotId)
            if (child != null) {
                val childPath = childSlotPath(parentSlotPath, slotId)
                if (child === target) {
                    return Optional.of(childPath)
                }
                val deeper = findInstanceSlotPathBelow(child, childPath, target)
                if (deeper.isPresent()) {
                    return deeper
                }
            }
        }
        return Optional.empty()
    }

    /**
     * Finds the variant mounted at a path in a particular object graph.
     *
     * Resolving by path is what lets writes and reads hit the same module across stock, refit, and
     * display graphs even though their variant objects differ.
     */
    fun findVariantAtSlotPath(shipRoot: ShipVariantAPI, slotPath: String): Optional<ShipVariantAPI> {
        return if (slotPath.isEmpty()) {
            Optional.of(shipRoot)
        } else {
            findVariantBelowSlotPath(shipRoot, ROOT_SLOT_PATH, slotPath)
        }
    }

    /**
     * Recursive helper for [findVariantAtSlotPath].
     *
     * Prefix pruning avoids walking subtrees that cannot contain the requested path.
     */
    private fun findVariantBelowSlotPath(parent: ShipVariantAPI, parentSlotPath: String, wantedSlotPath: String): Optional<ShipVariantAPI> {
        val stationModules: Map<String, String>? = parent.stationModules
        if (stationModules == null) {
            return Optional.empty()
        }
        for (slotId in stationModules.keys) {
            val child: ShipVariantAPI? = parent.getModuleVariant(slotId)
            if (child != null) {
                val childPath = childSlotPath(parentSlotPath, slotId)
                if (childPath == wantedSlotPath) {
                    return Optional.of(child)
                }
                if (isBelow(wantedSlotPath, childPath)) {
                    val deeper = findVariantBelowSlotPath(child, childPath, wantedSlotPath)
                    if (deeper.isPresent()) {
                        return deeper
                    }
                }
            }
        }
        return Optional.empty()
    }

    /**
     * True when one path names a descendant of another.
     *
     * Checking the separator after the prefix prevents `SEGMENT1` from falsely containing
     * `SEGMENT10`.
     */
    private fun isBelow(slotPath: String, ancestorSlotPath: String): Boolean {
        return slotPath.length > ancestorSlotPath.length
                && slotPath[ancestorSlotPath.length] == SLOT_SEPARATOR
                && slotPath.startsWith(ancestorSlotPath)
    }

    /**
     * Re-expresses a ship-relative path relative to an ancestor.
     *
     * A graph rooted at a module needs paths inside that graph, not paths from the ship root.
     */
    fun findRelativeSlotPath(slotPath: String, ancestorSlotPath: String): Optional<String> {
        if (ancestorSlotPath.isEmpty()) {
            return Optional.of(slotPath)
        }
        if (slotPath == ancestorSlotPath) {
            return Optional.of(ROOT_SLOT_PATH)
        }
        return if (isBelow(slotPath, ancestorSlotPath)) {
            Optional.of(slotPath.substring(ancestorSlotPath.length + 1))
        } else {
            Optional.empty()
        }
    }

    /**
     * Finds the only variant carrying a hull id.
     *
     * Refusing ambiguous ids is the point: choosing the first identical module is the original
     * cross-module clobber bug. Exact matches take precedence over fuzzy ones, and each pass
     * counts and locates in a single tree walk so "first match" can never become "best guess".
     */
    fun findOnlyVariantSlotPathWithHullId(shipRoot: ShipVariantAPI, hullVariantId: String): Optional<String> {
        val exact = UniqueMatch()
        collectUniqueMatch(shipRoot, ROOT_SLOT_PATH, hullVariantId, false, exact)
        if (exact.count == 1) {
            return Optional.of(exact.path!!)
        }
        if (exact.count == 0) {
            val fuzzy = UniqueMatch()
            collectUniqueMatch(shipRoot, ROOT_SLOT_PATH, hullVariantId, true, fuzzy)
            if (fuzzy.count == 1) {
                return Optional.of(fuzzy.path!!)
            }
        }
        return Optional.empty()
    }

    /**
     * Mutable accumulator for a single-pass count-and-locate tree walk.
     *
     * Counts matching variants while recording the path only while the match is still unique,
     * so the caller can prove uniqueness before choosing without allocating paths for ambiguous
     * matches or re-walking the tree to locate the single match afterwards.
     */
    private class UniqueMatch {
        var count: Int = 0
        var path: String? = null
    }

    /**
     * Counts matching variants and locates the single match in one pass.
     *
     * A count pass allocates no paths and lets the caller prove uniqueness before choosing;
     * splitting it from the find also keeps "first match" from silently becoming "best guess".
     * The accumulator preserves both guarantees in one tree walk by recording the path only
     * while [match] has exactly one hit.
     */
    private fun collectUniqueMatch(
        root: ShipVariantAPI,
        rootSlotPath: String,
        hullVariantId: String,
        isFuzzy: Boolean,
        match: UniqueMatch
    ) {
        if (hasHullVariantId(root, hullVariantId, isFuzzy)) {
            match.count++
            match.path = if (match.count == 1) rootSlotPath else null
        }
        val stationModules: Map<String, String>? = root.stationModules
        if (stationModules == null) {
            return
        }
        for (slotId in stationModules.keys) {
            val child: ShipVariantAPI? = root.getModuleVariant(slotId)
            if (child != null) {
                collectUniqueMatch(child, childSlotPath(rootSlotPath, slotId), hullVariantId, isFuzzy, match)
            }
        }
    }

    /**
     * Tests exact or fuzzy hull-id identity.
     *
     * Fuzzy comparison exists only for refit/combat suffix renames; it must never be allowed to
     * pick between modules that are actually distinct.
     */
    private fun hasHullVariantId(variant: ShipVariantAPI, hullVariantId: String, isFuzzy: Boolean): Boolean {
        val candidateId: String? = variant.hullVariantId
        if (candidateId == null) {
            return false
        }
        return if (isFuzzy) {
            FleetMemberUtils.fuzzyVariantIdEquals(candidateId, hullVariantId)
        } else {
            candidateId == hullVariantId
        }
    }

    /**
     * Places another object graph's root on the ship, memoized by (shipRoot, graphRoot) identity.
     *
     * Writes must compare the same module across graphs; without a safe placement, an id-only
     * fallback would hit whichever identical sibling happened to be visited first. Weak keys keep
     * the memo tied to live object graphs so combat/campaign readers pay for the walk at most once
     * per pair.
     */
    fun findGraphRootSlotPath(shipRoot: ShipVariantAPI, graphRoot: ShipVariantAPI): Optional<String> {
        cachedPath(graphRootPathCache, shipRoot, graphRoot)?.let { return Optional.of(it) }
        val byInstance = findInstanceSlotPath(shipRoot, graphRoot)
        val path = when {
            byInstance.isPresent() -> byInstance
            isCopyOfShip(shipRoot, graphRoot) -> Optional.of(ROOT_SLOT_PATH)
            else -> {
                val graphRootId: String? = graphRoot.hullVariantId
                if (graphRootId != null) {
                    findOnlyVariantSlotPathWithHullId(shipRoot, graphRootId)
                } else {
                    Optional.empty()
                }
            }
        }
        rememberPath(graphRootPathCache, shipRoot, graphRoot, path)
        return path
    }

    /**
     * Detects another copy of the whole ship.
     *
     * Matching both module slots and the root id prevents a module that merely shares a root
     * prefix from being mistaken for the ship root.
     */
    private fun isCopyOfShip(shipRoot: ShipVariantAPI, candidate: ShipVariantAPI): Boolean {
        val shipSlots: Map<String, String>? = shipRoot.stationModules
        val candidateSlots: Map<String, String>? = candidate.stationModules
        if (shipSlots == null || candidateSlots == null) {
            return false
        }
        if (shipSlots.isEmpty() || shipSlots.keys != candidateSlots.keys) {
            return false
        }
        val shipId: String? = shipRoot.hullVariantId
        val candidateId: String? = candidate.hullVariantId
        if (shipId == null || candidateId == null) {
            return false
        }
        return shipId == candidateId || FleetMemberUtils.fuzzyVariantIdEquals(shipId, candidateId)
    }
}
