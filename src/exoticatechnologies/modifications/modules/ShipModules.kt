package exoticatechnologies.modifications.modules

import com.fs.starfarer.api.GameState
import com.fs.starfarer.api.Global
import com.fs.starfarer.api.combat.ShipAPI
import com.fs.starfarer.api.combat.ShipVariantAPI
import com.fs.starfarer.api.fleet.FleetMemberAPI
import com.fs.starfarer.api.loading.VariantSource
import exoticatechnologies.campaign.listeners.CampaignEventListener
import exoticatechnologies.refit.RefitButtonAdder
import exoticatechnologies.util.fixVariant
import org.apache.log4j.Logger
import java.lang.ref.WeakReference
import java.util.Collections
import java.util.IdentityHashMap
import java.util.WeakHashMap

/**
 * One whole ship: the variant at the root of its station-module tree, and the root [FleetMemberAPI] when known.
 *
 * Two refs name the same ship when they share the root variant instance or the root member id. Member ids are
 * stable across the stock -> refit -> combat variant churn; variant ids are not usable for this (see [ShipModules]).
 */
class ShipRef(val rootMember: FleetMemberAPI?, val rootVariant: ShipVariantAPI) {
    fun isSameShip(other: ShipRef): Boolean {
        if (rootVariant === other.rootVariant) return true
        val a = rootMember?.id ?: return false
        return a == other.rootMember?.id
    }

    override fun toString(): String = "ShipRef(member=${rootMember?.id}, root=${rootVariant.hullVariantId})"
}

/**
 * Where a variant sits in a ship: the ship, and the slot ids leading from the root variant down to it. An empty
 * [path] is the root itself (or a single-hull ship).
 */
class ModuleLocation(val ship: ShipRef, val path: List<String>) {
    val isModule: Boolean get() = path.isNotEmpty()

    fun isSameNode(other: ModuleLocation): Boolean = path == other.path && ship.isSameShip(other.ship)

    override fun toString(): String = "ModuleLocation($ship, path=$path)"
}

/**
 * Module topology of multi-module (station module) ships, keyed by variant **instance identity**.
 *
 * ## Why identity, not hullVariantId
 *
 * A module's hullVariantId does not identify it. The ED Shipyards Helltrain puts the same variant
 * (`edshipyard_helltrain_combatfreighter_standard`) in all five of its segment slots; the refit screen renames
 * stock modules it clones to `<hullId>_<index>`; every ship of a hull shares the same ids. Earlier code keyed
 * module maps, caches, de-duplication and tag write-through on hullVariantId (exact and "fuzzy" prefix matches),
 * so segments overwrote each other's data and one ship's state was read for another ship. One result was a ship
 * without exotica stripping the Exotica hullmod off another ship's root.
 *
 * `HullVariantSpec` does not override equals/hashCode, and the game hands out the same instances everywhere it
 * matters (0.98a-RC8):
 * - the refit display builds each module's member from `rootWorkingVariant.getModuleVariant(slot)`;
 * - combat creates each module ship from `rootMember.getVariant().getModuleVariant(slot)`, with a temporary
 *   member whose variant is that same instance. `parentStation` is only set after the ship (and its hullmod
 *   callbacks) were created, so it cannot be relied on in `applyEffectsBeforeShipCreation`.
 *
 * So a variant is placed by finding the tree that contains that exact instance; the slot path then names the same
 * node in every other copy of that ship's tree (the member's variant, the refit working copy, display clones).
 *
 * ## Shared stock instances
 *
 * A module the game never cloned is the shared `SpecStore` variant ([ShipVariantAPI.isStockVariant]): every ship
 * using that variant holds the same instance. Such nodes are never registered, never located and never written:
 * writes first clone the owning tree ([fixVariant]).
 *
 * ## Contract
 *
 * - [locate] never guesses across ships. If no tree holds the instance, the variant is treated as a stand-alone
 *   root: callers then see only its own data, which can under-apply an effect but never touches another ship.
 * - Only whole-ship code paths that hold a [ShipRef] (install/remove, the root's campaign tick) add or strip the
 *   Exotica hullmod; stat callbacks never mutate hullmods.
 */
object ShipModules {
    private val log: Logger = Logger.getLogger(ShipModules::class.java)

    /** Ship roots (besides the refit screen's) the topology scans when a variant is not registered yet. Replaceable for tests. */
    fun interface RootSource {
        fun roots(): List<Pair<FleetMemberAPI?, ShipVariantAPI>>
    }

    /** What the refit screen is showing. Replaceable for tests. */
    interface RefitView {
        /** The ship root the refit screen last displayed, or null outside the refit screen. */
        val rootMember: FleetMemberAPI?
        /** The display's working copy of [rootMember]'s variant tree. */
        val rootVariant: ShipVariantAPI?
        /** The member the refit screen currently displays (a transient member while a module tab is selected). */
        val displayedMember: FleetMemberAPI?
        /** The display's working copy of [displayedMember]'s variant. */
        val displayedVariant: ShipVariantAPI?
    }

    @JvmStatic
    var rootSource: RootSource = RootSource { defaultRoots() }

    @JvmStatic
    var refitView: RefitView = DefaultRefitView

    /** How long a failed placement is remembered before the next scan may retry it. */
    private const val MISS_RETRY_MS = 1000L

    /** Far enough in the past that `now - lastScanAt` cannot overflow. */
    private const val NEVER_SCANNED = Long.MIN_VALUE / 2

    /**
     * [known] is false for a placement that only rests on what a caller handed in: the ship was not in any listed
     * tree at that moment. It is used, but the next scan window may still find the tree the variant really is in.
     */
    private class Entry(
        member: FleetMemberAPI?,
        root: ShipVariantAPI,
        val path: List<String>,
        node: ShipVariantAPI,
        val known: Boolean,
    ) {
        private val memberRef = member?.let { WeakReference(it) }
        private val rootRef = WeakReference(root)
        private val nodeRef = WeakReference(node)
        val member: FleetMemberAPI? get() = memberRef?.get()
        val root: ShipVariantAPI? get() = rootRef.get()
        val node: ShipVariantAPI? get() = nodeRef.get()
    }

    /** Variant -> its place. For a clone the [Entry.node] is the in-tree instance the clone stands for. */
    private val entries = WeakHashMap<ShipVariantAPI, Entry>()

    /**
     * The subset of [entries] that are clones (key !== [Entry.node]): the refit display's working copy of a module,
     * a combat module variant placed by slot. Kept apart so [instancesOf] never has to scan every registered node
     * of every ship.
     */
    private val clones = WeakHashMap<ShipVariantAPI, Entry>()
    private val misses = WeakHashMap<ShipVariantAPI, Long>()
    private var clock: () -> Long = { System.currentTimeMillis() }

    /** When [scanKnownRoots] last ran; repeat misses retry only after the next global scan window. */
    private var lastScanAt = NEVER_SCANNED

    /**
     * Bumped on every change this mod makes to Exotica data or to a ship's tree (tag writes, stock clones,
     * [clear]). Caches built on the topology or the tags (whole-ship modifications) are valid only for the
     * generation they were built in.
     */
    @Volatile
    private var generation = 0L

    @JvmStatic
    val currentGeneration: Long get() = generation

    @JvmStatic
    fun bumpGeneration() {
        generation++
    }

    @JvmStatic
    @Synchronized
    fun clear() {
        entries.clear()
        clones.clear()
        misses.clear()
        lastScanAt = NEVER_SCANNED
        bumpGeneration()
    }

    private fun put(variant: ShipVariantAPI, entry: Entry) {
        entries[variant] = entry
        if (entry.node === variant) clones.remove(variant) else clones[variant] = entry
    }

    private fun drop(variant: ShipVariantAPI) {
        entries.remove(variant)
        clones.remove(variant)
    }

    /** For tests: a controllable clock for miss throttling. */
    @JvmStatic
    @Synchronized
    fun testsOnly_setClock(newClock: () -> Long) {
        clock = newClock
    }

    // ---------------------------------------------------------------------------------------------------------
    // Tree walking
    // ---------------------------------------------------------------------------------------------------------

    /** One node of a tree: its slot path and the instance at that path. */
    class Node(val path: List<String>, val variant: ShipVariantAPI)

    /** Every node of [root]'s tree, root first, in station-module (pre-)order. Shared stock nodes are included. */
    @JvmStatic
    fun nodesOf(root: ShipVariantAPI): List<Node> {
        val out = ArrayList<Node>(8)
        val seen = Collections.newSetFromMap(IdentityHashMap<ShipVariantAPI, Boolean>())
        fun walk(v: ShipVariantAPI, path: List<String>) {
            if (!seen.add(v) && path.isNotEmpty() && !v.isStockVariant) return
            out.add(Node(path, v))
            for (slot in v.stationModules.keys) {
                val child = v.getModuleVariant(slot) ?: continue
                walk(child, path + slot)
            }
        }
        walk(root, emptyList())
        return out
    }

    /** The instance at [path] in [root]'s tree, or null when the tree has no such slot. */
    @JvmStatic
    fun nodeAt(root: ShipVariantAPI, path: List<String>): ShipVariantAPI? {
        var current = root
        for (slot in path) {
            if (!current.stationModules.containsKey(slot)) return null
            current = current.getModuleVariant(slot) ?: return null
        }
        return current
    }

    /** The slot path of [target] inside [root]'s tree by instance identity, or null when it is not in that tree. */
    @JvmStatic
    fun pathOf(root: ShipVariantAPI, target: ShipVariantAPI): List<String>? {
        if (root === target) return emptyList()
        return nodesOf(root).firstOrNull { it.variant === target }?.path
    }

    // ---------------------------------------------------------------------------------------------------------
    // Registration and placement
    // ---------------------------------------------------------------------------------------------------------

    /**
     * Records every node of [root]'s tree as belonging to the ship rooted there. Shared stock nodes are skipped.
     * A node already registered inside another live ship's tree is a shared instance: it is dropped so it can never
     * be attributed to either ship. A node that so far only stood for itself (a module seen before its root) moves
     * into the tree.
     */
    @JvmStatic
    @Synchronized
    fun register(member: FleetMemberAPI?, root: ShipVariantAPI) = registerTree(member, root, known = true)

    private fun registerTree(member: FleetMemberAPI?, root: ShipVariantAPI, known: Boolean) {
        if (root.isStockVariant) return
        val own = validEntry(root)
        // Already placed as a module of another tree: it is not a ship of its own.
        if (own != null && own.node === root && own.path.isNotEmpty()) return
        // Nodes that turn up under a root the scan listed are as well known as the root.
        val isKnown = known || (own != null && own.node === root && own.known)
        val ship = ShipRef(member, root)
        for (node in nodesOf(root)) {
            val v = node.variant
            if (node.path.isNotEmpty() && v.isStockVariant) continue
            val existing = entries[v]
            if (existing != null && existing.node === v) {
                val existingRoot = existing.root
                val standsAlone = existing.path.isEmpty() && node.path.isNotEmpty()
                if (!standsAlone && existingRoot != null && existingRoot !== root && nodeAt(existingRoot, existing.path) === v) {
                    val other = ShipRef(existing.member, existingRoot)
                    if (!other.isSameShip(ship)) {
                        log.warn("Variant ${v.hullVariantId} is shared by $ship and $other; it will not be attributed to either")
                        drop(v)
                        misses[v] = Long.MAX_VALUE
                        continue
                    }
                }
            }
            if (misses[v] == Long.MAX_VALUE) continue
            // Already registered exactly like this: a rescan of a known ship allocates and writes nothing.
            if (existing != null && existing.node === v && existing.root === root && existing.path == node.path &&
                (member == null || existing.member === member) && (existing.known || !isKnown)
            ) continue
            put(v, Entry(member, root, node.path, v, isKnown))
            misses.remove(v)
        }
    }

    /** The entry of [variant] while it still names a node of a live tree. A stale one is dropped. */
    private fun validEntry(variant: ShipVariantAPI): Entry? {
        val entry = entries[variant] ?: return null
        val root = entry.root
        val node = entry.node
        if (root == null || node == null || nodeAt(root, entry.path) !== node) {
            drop(variant)
            return null
        }
        return entry
    }

    private fun locationOf(entry: Entry): ModuleLocation? =
        entry.root?.let { ModuleLocation(ShipRef(entry.member, it), entry.path) }

    /** Registered, still-valid location of [variant], or null. */
    private fun lookup(variant: ShipVariantAPI): ModuleLocation? = validEntry(variant)?.let { locationOf(it) }

    private fun scanKnownRoots() {
        val roots = try {
            rootSource.roots()
        } catch (ex: Throwable) {
            log.warn("Could not list ship roots", ex)
            return
        }
        // A root can be listed more than once (a combat ship and its fleet member share the variant). A repeat
        // without a member adds nothing, so it is not walked again; a repeat with one may still fill in the member.
        val seen = Collections.newSetFromMap(IdentityHashMap<ShipVariantAPI, Boolean>())
        fun registerOnce(member: FleetMemberAPI?, root: ShipVariantAPI) {
            if (root.isStockVariant) return
            if (!seen.add(root) && member == null) return
            register(member, root)
        }
        for ((member, root) in roots) registerOnce(member, root)
        // The ship on the refit screen: its member's tree and the display's working copy of it.
        val view = refitView
        view.rootMember?.let { member ->
            member.variant?.let { registerOnce(member, it) }
            view.rootVariant?.let { registerOnce(member, it) }
        }
    }

    /**
     * Places [variant] in its ship.
     *
     * [hint] is any member known to go with the variant: the variant's own member, the transient member the
     * refit or combat created for a module, or the root member. A variant that is not itself in any known tree
     * but whose [hint]'s variant is (the refit display's working clone of a module, for example) is placed at
     * the hint's node and remembered as a clone of it.
     *
     * Never returns null: a variant that cannot be placed comes back as a stand-alone root of its own ship.
     */
    @JvmStatic
    @JvmOverloads
    @Synchronized
    fun locate(variant: ShipVariantAPI, hint: FleetMemberAPI? = null): ModuleLocation {
        val hintVariant = hint?.variant
        find(variant)?.let { found ->
            if (!found.isModule && hintVariant != null && hintVariant !== variant) {
                placeUnderHint(variant, hint)?.let { return it }
                // A copy placed by an earlier hint that nothing confirmed: place it again through the hint.
                val entry = entries[variant]
                if (entry != null && entry.node !== variant && !entry.known) return@let
            }
            return withMember(found, hint)
        }
        placeUnderHint(variant, hint)?.let { return it }

        if (hintVariant != null && hintVariant !== variant) {
            val hinted = find(hintVariant)
            val inTree = hinted?.let { nodeAt(it.ship.rootVariant, it.path) }
            // The variant stands for the hint's node only when it is a copy of the same hull.
            if (hinted != null && inTree != null && sameHull(inTree, variant)) {
                if (!variant.isStockVariant) {
                    val known = entries[hintVariant]?.known ?: false
                    put(variant, Entry(hinted.ship.rootMember, hinted.ship.rootVariant, hinted.path, inTree, known))
                    misses.remove(variant)
                }
                return hinted
            }
        }

        // Not inside any known tree. A root by structure, or the hint's own variant, is registered as a ship root.
        val member = if (hint != null && hintVariant != null && sameHull(hintVariant, variant)) hint else null
        if (!variant.isStockVariant && (variant.stationModules.isNotEmpty() || (hint != null && hintVariant === variant))) {
            registerTree(member, variant, known = false)
            lookup(variant)?.let { return withMember(it, hint) }
        }
        return ModuleLocation(ShipRef(member, variant), emptyList())
    }

    /**
     * Places [variant] by looking into the tree [hint] holds: the instance is in there, but was put into its slot
     * after the tree was registered (the refit screen saving a module, for example). Null when it is not in there.
     */
    private fun placeUnderHint(variant: ShipVariantAPI, hint: FleetMemberAPI?): ModuleLocation? {
        val hintVariant = hint?.variant ?: return null
        if (hintVariant === variant || variant.isStockVariant || hintVariant.isStockVariant) return null
        if (hintVariant.stationModules.isEmpty() || pathOf(hintVariant, variant) == null) return null
        val ship = find(hintVariant)?.ship ?: ShipRef(hint, hintVariant)
        registerTree(ship.rootMember, ship.rootVariant, known = false)
        return lookup(variant)?.takeIf { it.isModule }
    }

    private fun sameHull(a: ShipVariantAPI, b: ShipVariantAPI): Boolean {
        if (a === b) return true
        val specA = a.hullSpec ?: return false
        val specB = b.hullSpec ?: return false
        return specA.hullId == specB.hullId || specA.baseHullId == specB.baseHullId
    }

    /**
     * Registered location of [variant], scanning the known roots first when it is not registered yet.
     *
     * A shared stock variant is never registered ([register] skips it), so it never scans. A variant seen for the
     * first time scans right away; one that missed before retries only once both its own and the global scan
     * window have passed, so repeat misses cost at most one scan per [MISS_RETRY_MS] in total. A placement that is
     * not [Entry.known] is returned, but retried on the same schedule.
     */
    private fun find(variant: ShipVariantAPI): ModuleLocation? {
        val entry = validEntry(variant)
        if (entry != null && entry.known) return locationOf(entry)
        if (variant.isStockVariant) return null
        val provisional = entry?.let { locationOf(it) }
        val lastMiss = misses[variant]
        if (lastMiss == Long.MAX_VALUE) return provisional
        val now = clock()
        if (lastMiss != null || provisional != null) {
            if (now - (lastMiss ?: NEVER_SCANNED) < MISS_RETRY_MS || now - lastScanAt < MISS_RETRY_MS) return provisional
        }
        scanKnownRoots()
        lastScanAt = now
        val found = validEntry(variant)
        if (found?.known != true && misses[variant] != Long.MAX_VALUE) misses[variant] = now
        return found?.let { locationOf(it) }
    }

    /** Fills in the root member from [hint] when the registered ship has none and the hint is the root itself. */
    private fun withMember(location: ModuleLocation, hint: FleetMemberAPI?): ModuleLocation {
        if (location.ship.rootMember != null || hint == null || location.isModule) return location
        if (hint.variant !== location.ship.rootVariant) return location
        registerTree(hint, location.ship.rootVariant, known = false)
        return ModuleLocation(ShipRef(hint, location.ship.rootVariant), location.path)
    }

    /** The whole ship [variant] belongs to. */
    @JvmStatic
    @JvmOverloads
    fun shipOf(variant: ShipVariantAPI, hint: FleetMemberAPI? = null): ShipRef = locate(variant, hint).ship

    /** Whether [variant] is a station module of some ship (rather than a ship root or a single-hull ship). */
    @JvmStatic
    @JvmOverloads
    fun isModule(variant: ShipVariantAPI, hint: FleetMemberAPI? = null): Boolean = locate(variant, hint).isModule

    /**
     * Places a combat [ship] in its ship tree. Module ships use their own variant (the instance inside the root
     * member's tree); [ShipAPI.getParentStation], once set, is the fallback.
     */
    @JvmStatic
    @Synchronized
    fun locate(ship: ShipAPI): ModuleLocation {
        val parent = ship.parentStation
        val location = locate(ship.variant, ship.fleetMember)
        if (location.isModule || parent == null) return location
        // parentStation is known but the variant could not be placed: place it in the parent's tree by slot.
        val parentLocation = locate(parent)
        val slot = ship.stationSlot?.id ?: return location
        val path = parentLocation.path + slot
        val inTree = nodeAt(parentLocation.ship.rootVariant, path) ?: return location
        if (!ship.variant.isStockVariant) {
            put(ship.variant, Entry(parentLocation.ship.rootMember, parentLocation.ship.rootVariant, path, inTree, known = true))
        }
        return ModuleLocation(parentLocation.ship, path)
    }

    // ---------------------------------------------------------------------------------------------------------
    // Copies of one ship's tree
    // ---------------------------------------------------------------------------------------------------------

    /**
     * Every root instance that holds a copy of [ship]'s tree: the located root, the root member's variant, and the
     * refit screen's working copy when the refit screen is showing this ship.
     */
    @JvmStatic
    @Synchronized
    fun graphRootsOf(ship: ShipRef): List<ShipVariantAPI> {
        val out = IdentityList()
        out.add(ship.rootVariant)
        ship.rootMember?.variant?.let { out.add(it) }
        val view = refitView
        val refitRoot = view.rootVariant
        val refitMember = view.rootMember
        if (refitRoot != null && refitMember != null && ship.rootMember != null && refitMember.id == ship.rootMember.id) {
            out.add(refitRoot)
        }
        return out.list
    }

    /**
     * Every instance standing for the node at [location]: that node in each copy of the ship's tree, plus clones
     * that were placed at it (the refit display's working copy of a selected module).
     */
    @JvmStatic
    @Synchronized
    fun instancesOf(location: ModuleLocation): List<ShipVariantAPI> {
        val out = IdentityList()
        for (root in graphRootsOf(location.ship)) {
            nodeAt(root, location.path)?.let { out.add(it) }
        }
        val view = refitView
        val displayed = view.displayedVariant
        val displayedMember = view.displayedMember
        if (displayed != null && displayedMember != null && !out.contains(displayed)) {
            val displayedLocation = locate(displayed, displayedMember)
            if (displayedLocation.isSameNode(location)) out.add(displayed)
        }
        for ((variant, entry) in clones.entries.toList()) {
            if (out.contains(variant)) continue
            val root = entry.root ?: continue
            if (entry.path == location.path && ShipRef(entry.member, root).isSameShip(location.ship)) out.add(variant)
        }
        return out.list
    }

    /**
     * Like [instancesOf], but safe to write to: a shared stock node is first replaced by a private clone (the
     * root member's tree is cloned with [fixVariant]; other trees with [fixModuleVariants]), and the refit
     * screen's own copy of an untouched ship stops counting as stock ([claimRefitCopy]). Nodes that remain shared
     * are left out.
     */
    @JvmStatic
    @Synchronized
    fun writableInstancesOf(location: ModuleLocation): List<ShipVariantAPI> {
        makeWritable(location.ship)
        val instances = instancesOf(location)
        for (instance in instances) claimRefitCopy(instance)
        return instances.filter { !it.isStockVariant }
    }

    /**
     * Clones any shared stock instance out of [ship]'s trees so they can be written. Re-registers the trees.
     * Returns the ship with its (possibly new) root variant.
     */
    @JvmStatic
    @Synchronized
    fun makeWritable(ship: ShipRef): ShipRef {
        val member = ship.rootMember
        var rootVariant = ship.rootVariant
        var changed = false
        if (member != null && member.variant != null && hasStockNode(member.variant)) {
            val wasMemberRoot = rootVariant === member.variant
            member.fixVariant()
            if (wasMemberRoot) rootVariant = member.variant
            changed = true
        }
        val copies = graphRootsOf(ShipRef(member, rootVariant))
        for (root in copies) {
            if (claimRefitCopy(root)) changed = true
            if (root.isStockVariant || !hasStockNode(root)) continue
            fixModuleVariants(root)
            changed = true
        }
        if (changed) bumpGeneration()
        // Also when nothing was cloned: the game may have put a new instance into a slot since the last time.
        for (root in copies) {
            if (changed || hasUnplacedNode(root)) registerTree(member, root, known = false)
        }
        return ShipRef(member, rootVariant)
    }

    /**
     * The refit screen edits its own copy of a ship. The copy of a ship nobody modified yet still says it is stock,
     * although nothing else holds that instance, and saving the refit overwrites the member's variant with it: a
     * write that leaves it out is lost. Marks such a copy as a refit variant, which is what the game does itself
     * when it saves. The one shared stock instance is never touched. Returns whether [variant] was changed.
     */
    private fun claimRefitCopy(variant: ShipVariantAPI): Boolean {
        if (!variant.isStockVariant) return false
        val view = refitView
        if (variant !== view.rootVariant && variant !== view.displayedVariant) return false
        if (variant === view.rootMember?.variant || variant === view.displayedMember?.variant) return false
        if (isSharedSpec(variant)) return false
        variant.source = VariantSource.REFIT
        return true
    }

    /** Whether [variant] is the instance the game's spec store hands out to everyone. */
    private fun isSharedSpec(variant: ShipVariantAPI): Boolean {
        val settings = Global.getSettings() ?: return false
        val id = variant.hullVariantId ?: return false
        return settings.doesVariantExist(id) && settings.getVariant(id) === variant
    }

    private fun hasUnplacedNode(root: ShipVariantAPI): Boolean = nodesOf(root).any {
        !it.variant.isStockVariant && misses[it.variant] != Long.MAX_VALUE && validEntry(it.variant) == null
    }

    private fun hasStockNode(root: ShipVariantAPI): Boolean = nodesOf(root).any { it.variant.isStockVariant }

    /** Replaces every stock module instance of [root]'s tree with a private REFIT clone, keeping its tags. */
    private fun fixModuleVariants(root: ShipVariantAPI) {
        for (slot in root.stationModules.keys) {
            val child = root.getModuleVariant(slot) ?: continue
            val fixed = if (child.isStockVariant) {
                child.clone().also {
                    it.originalVariant = null
                    it.source = VariantSource.REFIT
                    root.setModuleVariant(slot, it)
                }
            } else child
            fixModuleVariants(fixed)
        }
    }

    /** Insertion-ordered list that de-duplicates by identity. */
    private class IdentityList {
        val list = ArrayList<ShipVariantAPI>(4)
        private val seen = Collections.newSetFromMap(IdentityHashMap<ShipVariantAPI, Boolean>())
        fun add(v: ShipVariantAPI) {
            if (seen.add(v)) list.add(v)
        }

        fun contains(v: ShipVariantAPI) = seen.contains(v)
    }

    // ---------------------------------------------------------------------------------------------------------
    // Game-backed defaults
    // ---------------------------------------------------------------------------------------------------------

    private fun defaultRoots(): List<Pair<FleetMemberAPI?, ShipVariantAPI>> {
        val out = ArrayList<Pair<FleetMemberAPI?, ShipVariantAPI>>()
        val state = runCatching { Global.getCurrentState() }.getOrNull()
        if (state == GameState.CAMPAIGN || state == GameState.COMBAT) {
            if (runCatching { Global.getSector() }.getOrNull() != null) {
                for (fleet in CampaignEventListener.activeFleets) {
                    val data = fleet?.fleetData ?: continue
                    for (member in data.membersListCopy) {
                        if (member.isFighterWing) continue
                        member.variant?.let { out.add(member to it) }
                    }
                }
            }
        }

        if (state == GameState.COMBAT) {
            val engine = Global.getCombatEngine()
            if (engine != null) {
                for (ship in engine.ships) {
                    if (ship.isFighter || ship.parentStation != null || ship.isStationModule) continue
                    out.add(ship.fleetMember to ship.variant)
                }
            }
        }
        return out
    }

    private object DefaultRefitView : RefitView {
        override val rootMember: FleetMemberAPI? get() = RefitButtonAdder.getRootMember()
        override val rootVariant: ShipVariantAPI? get() = RefitButtonAdder.getRootVariant()
        override val displayedMember: FleetMemberAPI? get() = RefitButtonAdder.member
        override val displayedVariant: ShipVariantAPI? get() = RefitButtonAdder.variant as ShipVariantAPI?
    }
}
