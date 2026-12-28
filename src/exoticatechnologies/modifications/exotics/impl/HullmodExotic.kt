package exoticatechnologies.modifications.exotics.impl

import com.fs.starfarer.api.combat.MutableShipStatsAPI
import com.fs.starfarer.api.combat.ShipAPI
import com.fs.starfarer.api.combat.ShipVariantAPI
import com.fs.starfarer.api.fleet.FleetMemberAPI
import com.fs.starfarer.api.ui.TooltipMakerAPI
import com.fs.starfarer.api.ui.UIComponentAPI
import exoticatechnologies.hullmods.ExoticaTechHM
import exoticatechnologies.hullmods.exotics.ExoticHullmod
import exoticatechnologies.hullmods.exotics.ExoticHullmodLookup
import exoticatechnologies.modifications.ShipModFactory
import exoticatechnologies.modifications.ShipModLoader
import exoticatechnologies.modifications.modules.ModuleLocation
import exoticatechnologies.modifications.modules.ShipModules
import exoticatechnologies.modifications.modules.ShipRef
import exoticatechnologies.modifications.ShipModifications
import exoticatechnologies.modifications.exotics.Exotic
import exoticatechnologies.modifications.exotics.ExoticData
import exoticatechnologies.util.*
import org.apache.log4j.Level
import org.apache.log4j.Logger
import org.json.JSONObject
import java.awt.Color
import java.util.Collections
import java.util.IdentityHashMap
import java.util.WeakHashMap

/**
 * Base class denoting a type of [Exotic] whose main purpose is to install a [ExoticHullmod] with the ID of [hullmodId]
 * since that's where all of it's functionality lies.
 *
 * It's a bridge between a concrete [Exotic] implementation and it's corresponding [ExoticHullmod]
 */
open class HullmodExotic(
        key: String,
        settingsObj: JSONObject,
        private val hullmodId: String,
        private val statDescriptionKey: String,
        override var color: Color,
) : Exotic(key, settingsObj) {
    private val logger: Logger = Logger.getLogger(HullmodExotic::class.java)
    private val exoticHullmod: ExoticHullmod
        get() {
            val exoticHullmodOptional = ExoticHullmodLookup.getFromMap(hullmodId)
            return if (exoticHullmodOptional.isPresent()) {
                exoticHullmodOptional.get()
            } else {
                throw IllegalStateException("No ExoticHullmod with ID ${hullmodId} found in ExoticHullmodLookup !!!")
            }
        }

    override fun showWarningIfApplyingFromRefitScreen() = false

    /**
     * Whether this [HullmodExotic] installs its hullmod on the whole ship (every module) or only on the
     * module it was installed on.
     *
     * This controls *install extent* and is separate from [shouldShareEffectToOtherModules], which governs
     * whether an exotic owned by one module applies its effects (e.g. [applyExoticToStats]) to other modules.
     * A [HullmodExotic] can therefore install its hullmod on a single module while still sharing its effects
     * ship-wide.
     *
     * @return true if the hullmod should be installed on all modules of the ship, false if only on the owning module
     */
    open fun installsOnWholeShip(): Boolean = false

    /**
     * Members this exotic is installing on right now. An install ends in [ExoticaTechHM.addToFleetMember], which
     * calls `updateStats()`; the game runs every hullmod's `applyEffectsBeforeShipCreation` inside that call, which
     * lands in [applyExoticToStats] again. A member already in here is not installed again.
     */
    private val installing: MutableSet<FleetMemberAPI> = Collections.newSetFromMap(IdentityHashMap())

    /**
     * Whole-ship installs only: root variant -> when every node was last seen installed. A stats refresh runs one
     * pass per node, and each would otherwise walk the whole tree to re-check the same thing. Valid while the
     * generation is unchanged (hullmod removals and data writes bump it) and for [VERDICT_TTL_NANOS].
     */
    private val installedVerdicts = WeakHashMap<ShipVariantAPI, LongArray>()

    override fun onInstall(member: FleetMemberAPI) {
        val variant = member.variant ?: return
        installGuarded(member, variant, ShipModules.locate(variant, member))
    }

    private fun installGuarded(member: FleetMemberAPI, variant: ShipVariantAPI, acting: ModuleLocation) {
        if (!installing.add(member)) return
        try {
            install(member, variant, acting)
        } finally {
            installing.remove(member)
        }
    }

    /**
     * Installs on the nodes [targetPaths] gives for [acting]. [variant] is the instance the caller holds (the
     * member's variant, or the variant of the stats pass), which also gets the Exotica hullmod.
     */
    private fun install(member: FleetMemberAPI, variant: ShipVariantAPI, acting: ModuleLocation) {
        val generationBefore = ShipModules.currentGeneration
        val ship = ShipModules.makeWritable(acting.ship)
        // makeWritable bumps the generation when it had to clone a shared stock node.
        var changed = ShipModules.currentGeneration != generationBefore

        for (path in targetPaths(ship, acting)) {
            val node = ShipModules.nodeAt(ship.rootVariant, path) ?: continue
            if (node.isStockVariant) continue
            val location = ModuleLocation(ship, path)
            // A node missing the Exotica hullmod (an old save, a fresh copy) needs the sync below to heal it.
            if (!node.hasOrSuppresses(ExoticaTechHM.HULLMOD_ID)) changed = true

            // The install method already put this exotic into the acting node's modifications; the other nodes of
            // a whole-ship install get it here, if they have room for it.
            val mods = ShipModLoader.get(member, node) ?: ShipModifications().also {
                it.bandwidth = ShipModFactory.generateBandwidth(member)
            }
            if (!mods.shouldAllowInstallation(member, this)) {
                logIfOverMinLogLevel("Not installing $key on ${node.hullVariantId} at $path: exotic limit reached", Level.WARN)
                continue
            }
            if (!mods.hasExotic(this)) {
                mods.putExotic(ExoticData(key))
                ShipModLoader.set(member, node, mods)
                changed = true
            }
            for (instance in ShipModules.instancesOf(location)) {
                if (instance.isStockVariant || instance.hasHullMod(hullmodId)) continue
                // Added even while suppressed, so it is there once the suppression ends, but that changes nothing now.
                if (!instance.suppressedMods.contains(hullmodId)) changed = true
                instance.addPermaMod(hullmodId)
            }
        }

        // Syncing the Exotica hullmod re-runs every stats pass of the ship: only when this install changed anything.
        if (changed || !variant.hasOrSuppresses(ExoticaTechHM.HULLMOD_ID)) {
            ExoticaTechHM.addToFleetMember(member, variant)
        }
    }

    /**
     * What a stats pass runs instead of a full [onInstall]. [member] is the ship's ROOT member (what
     * [ExoticaTechHM] hands to effects), so the node is taken from [stats], never from `member.variant`: a module's
     * stats pass must not install this exotic on the root.
     *
     * A single-node exotic is only installed by the pass of the node that owns it; a pass of another node (the
     * exotic shares its effect there) does nothing. Nothing happens when the hullmod is already where it belongs.
     */
    protected fun ensureInstalledFromStats(member: FleetMemberAPI, stats: MutableShipStatsAPI) {
        if (installing.contains(member)) return
        val variant = stats.variant ?: return
        val hint = stats.fleetMember ?: (stats.entity as? ShipAPI)?.fleetMember ?: member
        val acting = ShipModules.locate(variant, hint)
        if (!installsOnWholeShip() && ShipModLoader.get(member, variant)?.hasExotic(this) != true) return
        if (isInstalled(member, variant, acting)) return
        installGuarded(member, variant, acting)
    }

    private fun isInstalled(member: FleetMemberAPI, variant: ShipVariantAPI, acting: ModuleLocation): Boolean {
        if (!variant.isStockVariant && !variant.hasOrSuppresses(ExoticaTechHM.HULLMOD_ID)) return false
        val root = acting.ship.rootVariant
        val generation = ShipModules.currentGeneration
        val now = System.nanoTime()
        if (installsOnWholeShip()) {
            installedVerdicts[root]?.let { if (it[0] == generation && now - it[1] < VERDICT_TTL_NANOS) return true }
        }
        for (path in targetPaths(acting.ship, acting)) {
            val node = ShipModules.nodeAt(root, path) ?: continue
            if (node.isStockVariant) return false
            if (!node.hasOrSuppresses(ExoticaTechHM.HULLMOD_ID)) return false
            if (node.hasOrSuppresses(hullmodId)) continue
            // A node [install] skips (no room for this exotic) counts as done, or every stats pass would retry it.
            val mods = ShipModLoader.get(member, node) ?: return false
            if (mods.hasExotic(this) || mods.shouldAllowInstallation(member, this)) return false
        }
        if (installsOnWholeShip()) installedVerdicts[root] = longArrayOf(generation, now)
        return true
    }

    override fun onDestroy(member: FleetMemberAPI) {
        val variant = member.variant ?: return
        val acting = ShipModules.locate(variant, member)
        val ship = acting.ship

        for (path in targetPaths(ship, acting)) {
            val node = ShipModules.nodeAt(ship.rootVariant, path) ?: continue
            removeFromNode(member, ModuleLocation(ship, path))
            if (path == acting.path) continue
            // Other nodes of a whole-ship install lose the exotic here; the destroy method handles the acting node.
            ShipModLoader.get(member, node)?.let { mods ->
                if (mods.hasExotic(this)) {
                    mods.removeExotic(this)
                    ShipModLoader.set(member, node, mods)
                }
            }
        }
        // The destroy method stores the acting node's data and re-syncs the Exotica hullmod after this returns.
    }

    override fun onPostDestroy(member: FleetMemberAPI, variant: ShipVariantAPI, mods: ShipModifications) {
        super.onPostDestroy(member, variant, mods)
        // The destroy method rewrote the acting node's data after onDestroy; strip any hullmod that survived on
        // an instance of a node that no longer has this exotic.
        val acting = ShipModules.locate(variant, member)
        for (path in targetPaths(acting.ship, acting)) {
            val node = ShipModules.nodeAt(acting.ship.rootVariant, path) ?: continue
            if (ShipModLoader.get(member, node)?.hasExotic(this) == true) continue
            removeFromNode(member, ModuleLocation(acting.ship, path))
        }
        if (!variant.isStockVariant && mods.hasExotic(this).not()) removeHullmodFromVariant(variant)
    }

    /** The nodes this exotic's hullmod goes on: every node of the ship, or just the acting node. */
    private fun targetPaths(ship: ShipRef, acting: ModuleLocation): List<List<String>> =
        if (installsOnWholeShip()) ShipModules.nodesOf(ship.rootVariant).map { it.path } else listOf(acting.path)

    /** Removes this exotic's hullmod, and its stat effects, from every instance of the node at [location]. */
    private fun removeFromNode(member: FleetMemberAPI, location: ModuleLocation) {
        val lookup = ExoticHullmodLookup.getFromMap(hullmodId)
        val exoticHullmod: ExoticHullmod? = if (lookup.isPresent()) lookup.get() else null
        for (instance in ShipModules.instancesOf(location)) {
            if (instance.isStockVariant) continue
            removeHullmodFromVariant(instance)
            if (exoticHullmod != null) {
                runCatching { instance.statsForOpCosts }.getOrNull()?.let { stats ->
                    exoticHullmod.removeEffectsBeforeShipCreation(instance.hullSpec.hullSize, stats, hullmodId)
                }
            }
        }
        if (exoticHullmod != null && !location.isModule) {
            for (rootMember in listOfNotNull(location.ship.rootMember, member).distinct()) {
                rootMember.stats?.let { exoticHullmod.removeEffectsBeforeShipCreation(rootMember.hullSpec.hullSize, it, hullmodId) }
            }
        }
    }

    /**
     * A suppressed hullmod counts as installed: `hasHullMod` is false for it and adding it again does not change
     * that, so a check on `hasHullMod` alone would reinstall it on every stats pass.
     */
    private fun ShipVariantAPI.hasOrSuppresses(id: String): Boolean = hasHullMod(id) || suppressedMods.contains(id)

    private fun removeHullmodFromVariant(variant: ShipVariantAPI) {
        if (!variant.hasOrSuppresses(hullmodId) && !variant.permaMods.contains(hullmodId)) return
        variant.removePermaMod(hullmodId)
        variant.removeMod(hullmodId)
        variant.removeSuppressedMod(hullmodId)
        // Install verdicts cached on the old hullmods are stale.
        ShipModules.bumpGeneration()
    }

    override fun applyExoticToStats(
            id: String,
            stats: MutableShipStatsAPI,
            member: FleetMemberAPI,
            mods: ShipModifications,
            exoticData: ExoticData
    ) {
        ensureInstalledFromStats(member, stats)
    }

    override fun modifyToolTip(
            tooltip: TooltipMakerAPI,
            title: UIComponentAPI,
            member: FleetMemberAPI,
            mods: ShipModifications,
            exoticData: ExoticData,
            expand: Boolean
    ) {
        if (expand) {
            StringUtils
                    .getTranslation(key, statDescriptionKey)
                    .addToTooltip(tooltip, title)
        }
    }

    fun getHullmodId(): String {
        return hullmodId
    }

    private fun logIfOverMinLogLevel(logMsg: String, logLevel: Level) {
        shouldLog(
                logMsg = logMsg,
                logger = logger,
                logLevel = logLevel,
                minLogLevel = MIN_LOG_LEVEL
        )
    }

    companion object {
        val MIN_LOG_LEVEL: Level = Level.WARN

        /** How long a whole-ship "installed everywhere" verdict is reused within one generation. */
        private const val VERDICT_TTL_NANOS = 100_000_000L
    }
}
