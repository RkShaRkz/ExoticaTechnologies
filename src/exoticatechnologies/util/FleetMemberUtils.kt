package exoticatechnologies.util

import com.fs.starfarer.api.campaign.CampaignFleetAPI
import com.fs.starfarer.api.characters.PersonAPI
import com.fs.starfarer.api.combat.MutableShipStatsAPI
import com.fs.starfarer.api.combat.ShipAPI
import com.fs.starfarer.api.combat.ShipVariantAPI
import com.fs.starfarer.api.fleet.FleetMemberAPI
import com.fs.starfarer.campaign.fleet.FleetData
import exoticatechnologies.campaign.listeners.CampaignEventListener.Companion.activeFleets
import exoticatechnologies.modifications.exotics.impl.HullmodExotic
import exoticatechnologies.refit.RefitButtonAdder
import exoticatechnologies.refit.checkRefitVariant
import exoticatechnologies.util.FleetMemberUtils.findFleetForVariant

object FleetMemberUtils {
    @JvmField
    val moduleMap: MutableMap<String, FleetMemberAPI> = HashMap()

    @JvmStatic
    fun findMemberFromShip(ship: ShipAPI): FleetMemberAPI? {
        val id = ship.variant.hullVariantId
        if (moduleMap.containsKey(id)) {
            return moduleMap[id]
        }
        if (ship.parentStation != null) {
            return findMemberFromShip(ship.parentStation)
        }
        return if (ship.fleetMember != null) {
            ship.fleetMember
        } else {
            findMemberForStats(ship.mutableStats)
        }
    }

    @JvmStatic
    fun findMemberForStats(stats: MutableShipStatsAPI): FleetMemberAPI? {
        val id = stats.variant.hullVariantId
        if (moduleMap.containsKey(id)) {
            return moduleMap[id]
        }

        // Leaf-module stats must resolve to the ROOT member, mirroring findMemberFromShip's
        // parentStation climb. Without this, module stats fall through to stats.fleetMember
        // (the module's own leaf FM), so getAllDataFromStatsAPI's variant-tree walk starts
        // from a leaf variant, never discovers sibling/root modules, and module-owned
        // exotics get skipped.
        // Synthetic statsForOpCosts objects (from propagateFromVariantTree)
        // have no entity and bypass this branch unchanged.
        if (stats.entity is ShipAPI) {
            val ship = stats.entity as ShipAPI
            if (ship.parentStation != null) {
                findMemberFromShip(ship.parentStation)?.let { return it }
            } else if (ship.fleetMember != null) {
                return ship.fleetMember
            }
        }

        if (stats.fleetMember != null) {
            return stats.fleetMember
        }

        //note: this looks awful, but it actually doesn't go into this loop all that often.
        for (fleet in activeFleets) {
            val fm = searchFleetForStats(fleet, stats)
            if (fm != null) {
                return fm
            }
        }
        return null
    }

    private fun searchFleetForStats(fleet: CampaignFleetAPI?, stats: MutableShipStatsAPI): FleetMemberAPI? {
        if (fleet == null) {
            return null
        }
        for (member in fleet.fleetData.membersListCopy) {
            if (member.isFighterWing) continue
            val memberStats = member.stats
            if (memberStats === stats) {
                return member
            } else if (stats.entity != null && memberStats.entity === stats.entity) {
                return member
            } else if (stats.fleetMember != null && stats.fleetMember === member) {
                return member
            } else if (stats.variant != null && member.variant === stats.variant) {
                return member
            } else {
                var opStats: MutableShipStatsAPI? = null
                try {
                    opStats = member.variant.statsForOpCosts
                } catch (ex: Throwable) {
                    // do nothing
                }
                if (opStats != null) {
                    if (opStats === stats) {
                        return member
                    } else if (stats.entity != null && opStats.entity === stats.entity) {
                        return member
                    } else if (stats.fleetMember != null && opStats.fleetMember === stats.fleetMember) {
                        return member
                    } else if (stats.variant != null && opStats.variant === stats.variant) {
                        return member
                    }
                }
            }
            val shipVariant = member.variant
            for (moduleVariantId in shipVariant.stationModules.keys) {
                val moduleVariant = shipVariant.getModuleVariant(moduleVariantId)
                var moduleStats: MutableShipStatsAPI?
                moduleStats = try {
                    moduleVariant.statsForOpCosts
                } catch (ex: Throwable) {
                    continue
                }
                if (moduleStats != null) {
                    if (moduleStats === stats) {
                        return member
                    } else if (stats.entity != null && stats.entity === moduleStats.entity) {
                        return member
                    } else if (stats.fleetMember != null && moduleStats.fleetMember === stats.fleetMember) {
                        return member
                    }
                }
            }
        }
        return null
    }

    fun findFleetForVariant(variant: ShipVariantAPI, member: FleetMemberAPI): CampaignFleetAPI? {
        val id = variant.hullVariantId
        if (moduleMap.containsKey(id)) {
            return moduleMap[id]?.fleetData?.fleet
        }

        member.fleetData?.fleet?.let {
            return it
        }

        member.fleetCommander?.fleet?.let {
            return it
        }

        member.captain?.fleet?.let {
            return it
        }

        return activeFleets //do not remove the filterNotNull
            .filterNotNull()
            .firstOrNull { fleet ->
            fleet.membersWithFightersCopy?.any { member ->
                member.variant.stationModules.keys.any {
                    member.variant.getModuleVariant(it) == variant }
            } ?: false
        }
    }

    /**
     * Gets commander from [member] by either doing [FleetMemberAPI.getFleetCommander]
     * and if that is null, it tries going through [CampaignFleetAPI]. Bails out if
     * [CampaignFleetAPI.getFleetData] is null to avoid NPE.
     *
     * @param member the member to look up the Fleet Commander for
     * @return the fleet commander if found (and has fleet data) or null
     */
    fun getFleetCommander(member: FleetMemberAPI): PersonAPI? {
        var fleetCommander = member.fleetCommander
        if (member.fleetCommander == null) {
            fleetCommander = if (member.fleetData != null) {
                member.fleetData.commander
            } else {
                // Since '.commander' or `.getCommander()` goes through fleet data, check again
//                findFleetForVariant(member.variant, member)?.commander
                // relevant code from CampaignFleetAPI:
                // public Person getCommander() {
                //     return this.fleetData.getCommander();
                // }
                val campaignFleet = findFleetForVariant(member.variant, member)

                if (campaignFleet?.fleetData != null) {
                    campaignFleet.commander
                } else {
                    null
                }
            }
        }

        return fleetCommander
    }

    /**
     * Resolves the [FleetMemberAPI] backing a child module [variant], or null when none is reachable.
     * [ShipVariantAPI.statsForOpCosts] can throw for variants the engine hasn't resolved yet, so it is
     * swallowed here; callers on the cold install/remove path never need to see it.
     */
    @JvmStatic
    fun findModuleMember(variant: ShipVariantAPI): FleetMemberAPI? {
        val stats = runCatching { variant.statsForOpCosts }.getOrNull() ?: return null
        return findMemberForStats(stats)
    }

    // True when any station-module descendant of [root] matches [targetId]: fuzzy (same prefix before
    // the last '_suffix' — refit/combat clones differ only there, e.g. 'left_0' vs 'left_Start') when
    // [isFuzzy], otherwise an EXACT hullVariantId match.
    private fun treeContains(root: ShipVariantAPI, targetId: String, isFuzzy: Boolean): Boolean {
        var found = false
        root.forEachModuleVariant { childV ->
            val matches = when (isFuzzy) {
                true -> fuzzyVariantIdEquals(childV.hullVariantId, targetId)
                false -> childV.hullVariantId == targetId
            }.exhaustive
            if (!found && matches) found = true
        }
        return found
    }

    /**
     * Resolves the ROOT TREE for a write-through mirror WITHOUT ever crossing ships. A naive fuzzy
     * scan across all active fleets that returns the first match would let identical-hull siblings
     * (a `tbj_overslaught_Start` ship's `left_Start` and another ship's `left_Standard` both
     * prefix-match `left_`) clobber each other — this only returns a root whose
     * station-module tree actually REACHES [variant]
     * (the acting member's own ship):
     *
     * 1. [variant] itself is a root (owns station modules).
     * 2. [member.variant] is a root whose tree instance-contains [variant] or exactly contains
     *    [targetId].
     * 3. Refit screen: the ship being refitted ([RefitButtonAdder.getRootMember]) — same ship, so
     *    its tree may receive fresh data.
     * 4. A root whose tree INSTANCE-contains [variant] (unique owner, breaks identical hull ties
     *    deterministically in the stable campaign graph).
     * 5. A root whose tree EXACTLY contains [targetId] (an exact id match is tried before any
     *    fuzzy one: differing hull ids under a shared prefix disambiguate duplicate-hull ships).
     * 6. Same-fleet fuzzy fallback (never a cross-fleet fuzzy first-match), preserving the old
     *    single-ship behavior.
     *
     * Returns null when no unambiguous owner resolves — the caller MUST then skip the root mirror
     * entirely rather than clobber another ship's tree.
     */
    @JvmStatic
    fun findShipScopedRootVariant(member: FleetMemberAPI, variant: ShipVariantAPI): ShipVariantAPI? {
        if (variant.stationModules.isNotEmpty()) return variant
        val targetId = variant.hullVariantId

        val memberVariant = member.variant
        if (memberVariant.stationModules.isNotEmpty()) {
            if (treeInstanceContains(memberVariant, variant) || treeContains(memberVariant, targetId, false)) {
                return memberVariant
            }
        }

        if (runningFromRefitScreen()) {
            RefitButtonAdder.getRootMember()?.variant?.let { return it }
        }

        val candidates = matchingRootMembers(member, targetId)
        candidates.firstOrNull { treeInstanceContains(it.variant, variant) }?.let { return it.variant }
        candidates.firstOrNull { treeContains(it.variant, targetId, false) }?.let { return it.variant }

        // Same-fleet fuzzy ONLY when unambiguous — two ships in the same fleet must never be
        // resolved by fuzzy first-match (that is the clobbering itself).
        member.fleetData?.fleet?.let { fleet ->
            val ownIds = fleet.membersWithFightersCopySafe.mapNotNull { it.id }.toSet()
            val sameFleet = candidates.filter { it.id in ownIds }
            if (sameFleet.size == 1) return sameFleet[0].variant
        }
        return null
    }

    /**
     * Fuzzy variant-id equality: two ids are equal when the prefixes before their last '_suffix'
     * match (refit/combat clones differ only there, e.g. 'left_0' vs 'left_Start'); ids without an
     * underscore degrade to a plain exact comparison.
     *
     * @param hullVariantId1 the first [ShipVariantAPI.getHullVariantId] to check
     * @param hullVariantId2 the second [ShipVariantAPI.getHullVariantId] to check
     * @return whether their substrings before last '_' match
     */
    @JvmStatic
    fun fuzzyVariantIdEquals(hullVariantId1: String, hullVariantId2: String): Boolean {
        // Strip the last '_suffix' from both and compare the prefixes; ids without an underscore
        // degrade to a plain exact comparison (substringBeforeLast falls back to the whole string).
        return hullVariantId1.substringBeforeLast("_", hullVariantId1) == hullVariantId2.substringBeforeLast("_", hullVariantId2)
    }

    /**
     * Finds the [ShipVariantAPI] whose REFIT variant's hullVariantId equals [targetVariantId],
     * scanning the member's own fleet first, then falling back to the active campaign fleets.
     * Used to resolve a known root variant id (e.g. from [ModuleVariantHierarchy.findRootVariantId])
     * back to a concrete variant instance.
     *
     * @param member the [FleetMemberAPI] to anchor the fleet scan on
     * @param targetVariantId the exact hullVariantId to look up
     * @return the matching REFIT variant, or null if no fleet member carries it
     */
    @JvmStatic
    fun findRootVariantByHullId(member: FleetMemberAPI, targetVariantId: String): ShipVariantAPI? {
        member.fleetData?.fleet?.let { fleet ->
            for (fm in fleet.membersWithFightersCopySafe) {
                val v = fm.checkRefitVariant() ?: continue
                if (v.hullVariantId == targetVariantId) return v
            }
        }
        for (fleet in activeFleets.filterNotNull()) {
            for (fm in fleet.membersWithFightersCopySafe) {
                val v = fm.checkRefitVariant() ?: continue
                if (v.hullVariantId == targetVariantId) return v
            }
        }
        return null
    }

    /**
     * Resolves the root [FleetMemberAPI] that a whole‑ship flow
     * ([HullmodExotic.installsOnWholeShip]) must anchor on, so bookkeeping
     * stays strictly within the edited ship’s OWN module tree and never
     * bleeds onto another fleet ship.
     *
     * ## Stable markers, not variant identity
     *
     * ShipVariantAPI instances are recreated across the stock → REFIT → combat churn,
     * so `===` on variants is not a dependable identity (see [checkRefitVariant] /
     * [resolveWholeShipRootMember]). Attribution must therefore use stable markers:
     *
     * - **Refit screen**: only one ship is edited at a time. The last root [FleetMemberAPI]
     *   displayed — [RefitButtonAdder.rootMember], cached from the UI — is the unambiguous
     *   anchor for the ship being refitted, even when transient station‑module members
     *   enter the flow. FleetMember ids are stable across churn.
     * - **Outside refit** (planet‑side exoticatech shop / campaign): a named [member] anchors on
     *   itself by stable id. Unnamed/transient actors have no safe screen anchor, so fail
     *   closed (`null`); never cross‑fleet scan.
     * - **Named members**: if [FleetMemberAPI.getShipName] is non‑empty, the member always
     *   anchors on itself. FleetMember ids are consulted only when no other identifier exists.
     *
     * ## Attribution vs. refit cache
     *
     * [RefitButtonAdder.getRootMember] is a screen‑scoped cache naming whichever ship the
     * refit screen last displayed — NOT necessarily the ship the entering member belongs to.
     * Substituting it for the member re‑anchors unrelated work: with ship2’s refit open,
     * ship1’s `onInstall` was redirected onto ship2 and wrote ship1’s exotic into ship2’s
     * variant tags. The planet‑side exoticatech dialog likewise reports the REFIT tab as
     * current while the cache holds the last ship refitted, producing the same bleed with
     * no refit interaction at all.
     *
     * ## Child modules
     *
     * A child‑module member carries no ship name (`member.shipName.isNullOrEmpty()`).
     * In this case the refit screen cache is the only source of attribution. The cached
     * root must additionally provably carry that module by instance/slot-path containment
     * ([rootCarriesModule]); never `===` on variants, which reshuffle across fixVariant churn and
     * refit cloning, and never hull/module-id equality (identical modules share IDs).
     *
     * ## Fail‑closed directive (plan‑rev11)
     *
     * On the refit screen, anchor only by the STABLE refit‑root FleetMember id. If no cached
     * root exists, if no live fleetData member carries that id, or if the root does not carry
     * the entering module, return null. The caller MUST then perform ZERO whole‑ship work —
     * never fall back to a transient/child FMAPI, whose id reshuffles every query.
     *
     * Outside refit, unnamed actors likewise fail closed (`null`) because there is no safe screen
     * anchor. The refit cache must not be consulted outside the refit screen: the planet‑side
     * exoticatech dialog reports the REFIT tab as current while the cache holds the last
     * ship refitted, which previously caused installs to bleed onto the wrong ship.
     *
     * ## Example of bleed
     *
     * With ship2’s refit open, ship1’s `onInstall` was redirected onto ship2 and wrote
     * ship1’s exotic into ship2’s variant tags. This is why attribution must be by ship
     * name or validated refit‑root, never blindly by cache.
     */

    @JvmStatic
    fun resolveWholeShipRootMember(member: FleetMemberAPI): FleetMemberAPI? {
        if (!member.shipName.isNullOrEmpty()) {
            return member
        }

        if (runningFromRefitScreen()) {
            // Unnamed root-shaped actors are refit working copies (or otherwise unattributed roots).
            // Never remap them to the screen-cached refit root by hull/module-id similarity:
            // identical multi-module ships share hull ids and this causes cross-fleet contamination.
            // Fail closed unless the actor is a real child module that can be proven to belong to
            // the cached root by instance/slot-path containment.
            val actorVariant = member.variant
            if (actorVariant != null && actorVariant.stationModules.isNotEmpty()) {
                return null
            }

            val refitRoot = RefitButtonAdder.getRootMember() ?: return null
            val targetId = refitRoot.id
            for (fleet in activeFleets) {
                fleet.membersWithFightersCopySafe
                        // never remove .filterNotNull()
                        ?.filterNotNull()
                        ?.firstOrNull { it.id == targetId }
                        ?.let { return if (rootCarriesModule(it, member)) it else null }
            }
            return null
        }

        // Outside refit there is no safe screen anchor for unnamed child actors; fail closed.
        return null
    }

    /**
     * Whether [root]'s variant tree carries [member]'s variant by proven instance ownership.
     *
     * Identity/containment is instance-based: identical-hull fleet members and modules share hull
     * variant ids, so hull-id equality is NOT sufficient. Accept only same variant instance or a
     * proven slot-path/instance containment in the root's module graph.
     */
    private fun rootCarriesModule(root: FleetMemberAPI, member: FleetMemberAPI): Boolean {
        val rootVariant = root.variant
        val memberVariant = member.variant
        if (rootVariant == null || memberVariant == null) {
            return false
        }
        val memberVariantId = memberVariant.hullVariantId
        if (memberVariantId == null || memberVariantId.isEmpty()) {
            return false
        }
        if (rootVariant === memberVariant) {
            return true
        }
        if (treeInstanceContains(rootVariant, memberVariant)) {
            return true
        }
        // Fallback for equivalent-but-not-identical instances: accept only when the candidate root
        // contains the exact target instance at a concrete slot path.
        return ModuleSlotPathsUtils.findInstanceSlotPath(rootVariant, memberVariant).isPresent()
    }

    /**
     * All root FMs whose station-module tree fuzzy-contains [childId], across the member's own fleet
     * and then the active campaign fleets. It deliberately does NOT stop at the first match: for
     * identical hulls several roots can fuzzy-match the same child id, and the tie must be
     * broken higher up (ownership/refit), never by scan order.
     */
    private fun matchingRootMembers(member: FleetMemberAPI, childId: String): List<FleetMemberAPI> {
        val result = LinkedHashSet<FleetMemberAPI>()
        member.fleetData?.fleet?.let { fleet ->
            for (fm in fleet.membersWithFightersCopySafe) {
                val v = fm.variant
                if (v.stationModules.isNotEmpty() && treeContains(v, childId, true)) result.add(fm)
            }
        }
        for (fleet in activeFleets.filterNotNull()) {
            for (fm in fleet.membersWithFightersCopySafe) {
                val v = fm.variant
                if (v.stationModules.isNotEmpty() && treeContains(v, childId, true)) result.add(fm)
            }
        }
        return result.toList()
    }

    /** True when any station-module descendant of [root] is exactly [child] (instance equality). */
    private fun treeInstanceContains(root: ShipVariantAPI, child: ShipVariantAPI): Boolean {
        var found = false
        root.forEachModuleVariant { node ->
            if (!found && node === child) found = true
        }
        return found
    }

    // Finds a FleetMemberAPI whose variant's hullVariantId matches the target, scanning
    // the member's own fleet first, then falling back to active campaign fleets. When multiple
    // copies of the same hull are present (identical hullVariantIds tie on id alone), prefers the
    // root whose station-module tree actually owns the triggering member before falling back to
    // scan order - otherwise a second twin's whole-ship install can resolve to the first twin's
    // root and write the hullmod onto the wrong ship's objects.
    @JvmStatic
    fun findMemberByVariantId(member: FleetMemberAPI, targetVariantId: String): FleetMemberAPI? {
        var firstMatch: FleetMemberAPI? = null

        // Try member's own fleet first (works in refit, campaign, and simulation)
        if (member.fleetData != null && member.fleetData.fleet != null) {
            val fleet = member.fleetData.fleet
            for (fm in fleet.membersWithFightersCopySafe) {
                if (fm.variant != null && targetVariantId == fm.variant.hullVariantId) {
                    if (firstMatch == null) firstMatch = fm
                    if (variantTreeOwns(fm.variant, member)) {
                        return fm
                    }
                }
            }
        }
        // Fallback: check active campaign fleets
        for (fleet in activeFleets) {
            for (fm in fleet.membersWithFightersCopySafe) {
                if (fm.variant != null && targetVariantId == fm.variant.hullVariantId) {
                    if (firstMatch == null) firstMatch = fm
                    if (variantTreeOwns(fm.variant, member)) {
                        return fm
                    }
                }
            }
        }
        return firstMatch
    }

    // True when [root]'s station-module tree (or root itself) holds the triggering member's variant:
    // exact object identity first, then hullVariantId equality. Identical hulls differ only by
    // variant instance (each fleet member owns its clones after refit), so this disambiguates
    // multiple copies of the same ship during whole-ship resolution.
    private fun variantTreeOwns(root: ShipVariantAPI, member: FleetMemberAPI): Boolean {
        val memberVariant = member.variant ?: return false
        if (root === memberVariant) {
            return true
        }
        val memberVariantId = memberVariant.hullVariantId
        val owns = booleanArrayOf(false)
        root.forEachModuleVariant { child ->
            if (!owns[0] && (child === memberVariant || (memberVariantId != null && memberVariantId == child.hullVariantId))) {
                owns[0] = true
            }
        }
        return owns[0]
    }

}

/**
 * Walks the root variant's station module tree (via the shared [ShipVariantAPI.forEachModuleVariant]
 * walker), adding [hullmodId] to each child variant AND to each child's backing [FleetMemberAPI]
 * variant, resolved through [FleetMemberUtils.findModuleMember]. The refit screen reads each FM's
 * variant independently — tagging the root variant tree alone is invisible to child FM instances, so
 * the highlight must be mirrored onto both object graphs.
 *
 * @param hullmodId the hullmod id to add to every module of the ship
 */
fun FleetMemberAPI.propagateFromVariantTree(hullmodId: String) {
    this.variant.forEachModuleVariant { childV ->
        childV.addPermaMod(hullmodId)
        FleetMemberUtils.findModuleMember(childV)?.let { childFM ->
            childFM.variant.addPermaMod(hullmodId)
        }
    }
}

fun FleetMemberAPI.getFleetModuleSafe(): CampaignFleetAPI? {
    return findFleetForVariant(this.variant, this)
}

val CampaignFleetAPI?.membersWithFightersCopySafe: List<FleetMemberAPI>
    get() = if (this == null || this?.fleetData == null || this?.fleetData?.fleet == null || this?.fleetData?.fleet?.fleetData == null) {
        // sometimes we get weird problems here while loading a game so apply caution
        // SAFETY NET - MUST check for fleet data first before proceeding further
        // because fleet.membersWithFightersCopy implicitly queries fleetData
        listOf()
    } else {
        //FIXME the next time it blows up in here, get rid of all this nonsense and just replace it with
        // something like `return try { ... } catch (NullPointerException npe) { listOf() }`
        this?.let {
            // lets try something different now....
            val realFleetData = it.fleetData as FleetData
            // if realFleetData.sortedMembersWithoutNullFighters is null - return empty list
            if (realFleetData.sortedMembers != null) {
                it.membersWithFightersCopy?.let {
                    it
                }
            } else {
                // invoking FleetDataAPI or CampaignFleetAPI.membersWithFightersCopy will implicitly invoke
                // FleetData.sortedMembersWithoutNullWithFighters, and check if it's empty.
                // If it happens to be null - return an empty list.
                listOf()
            }
            // if 'this' or 'this.membersWithFightersCopy' was null, just return an empty list
            // because FleetData.sortedMembersWithoutNullWithFighters might still be null ...
        } ?: listOf()
    }
