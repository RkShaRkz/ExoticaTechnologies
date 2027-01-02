package exoticatechnologies.campaign

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.campaign.CargoAPI
import com.fs.starfarer.api.combat.ShipVariantAPI
import com.fs.starfarer.api.fleet.FleetMemberAPI
import exoticatechnologies.modifications.ShipModLoader
import exoticatechnologies.modifications.ShipModifications
import exoticatechnologies.modifications.dataproviders.ZigguratDataProvider
import exoticatechnologies.modifications.exotics.ExoticData
import exoticatechnologies.modifications.exotics.ExoticsHandler
import exoticatechnologies.modifications.exotics.impl.HullmodExotic
import exoticatechnologies.modifications.exotics.types.ExoticType
import exoticatechnologies.modifications.upgrades.Upgrade
import exoticatechnologies.modifications.upgrades.UpgradesHandler
import exoticatechnologies.util.Utilities

/** Turns everything installed on a ship that is being scuttled back into chips. */
object ScuttleRecovery {
    /** What a ship gives back: one chip per entry. */
    class Chips(val upgrades: List<Pair<Upgrade, Int>>, val exotics: List<ExoticData>)

    /** Moves every upgrade and exotic of [member]'s ship, modules included, into [cargo] as chips. */
    fun recover(member: FleetMemberAPI, cargo: CargoAPI) {
        val chips = takeAll(member)

        for ((upgrade, level) in chips.upgrades) {
            val stack = Utilities.getUpgradeChip(cargo, upgrade.key, level)
            if (stack != null) stack.add(1f) else cargo.addSpecial(upgrade.getNewSpecialItemData(level), 1f)
        }
        for (data in chips.exotics) {
            val stack = Utilities.getExoticChip(cargo, data.key, data.type.nameKey)
            if (stack != null) stack.add(1f) else cargo.addSpecial(data.exotic.getNewSpecialItemData(data.type), 1f)
        }
    }

    /**
     * Collects what is installed on [member]'s ship. The ship itself is left as it is, since it is about to be gone, but
     * the Ziggurat's modifications are also kept apart from the ship and would show up on the next one, so those go.
     *
     * Upgrades and exotics whose definition no longer exists have no chip and are skipped.
     */
    fun takeAll(member: FleetMemberAPI): Chips {
        val upgrades = ArrayList<Pair<Upgrade, Int>>()
        val exotics = ArrayList<ExoticData>()
        // A whole-ship exotic is one chip, but every module lists it.
        val wholeShip = LinkedHashMap<String, ExoticData>()

        val root = member.variant ?: return Chips(upgrades, exotics)
        for (mods in installedOn(member, root)) {
            for ((key, level) in mods.upgrades.map) {
                val upgrade = UpgradesHandler.UPGRADES[key] ?: continue
                if (level > 0) upgrades.add(upgrade to level)
            }
            for (data in mods.exotics.exoticData.values) {
                val exotic = ExoticsHandler.EXOTICS[data.key] ?: continue
                if (exotic is HullmodExotic && exotic.installsOnWholeShip()) {
                    // The copies on the other modules can be of the normal type; the installed one has the real type.
                    val known = wholeShip[exotic.key]
                    if (known == null || known.type == ExoticType.NORMAL) wholeShip[exotic.key] = data
                } else {
                    exotics.add(data)
                }
            }
        }
        exotics.addAll(wholeShip.values)

        if (member.hullId.contains("ziggurat")) {
            Global.getSector().persistentData.remove(ZigguratDataProvider.inst.ZIGGURAT_MODS_KEY)
        }
        return Chips(upgrades, exotics)
    }

    /**
     * The modifications of the ship and each of its modules. Modules are read straight from their own variant's tag:
     * looking them up by variant id mixes up modules that share one (all five Helltrain segments do).
     */
    private fun installedOn(member: FleetMemberAPI, root: ShipVariantAPI): List<ShipModifications> {
        val result = ArrayList<ShipModifications>()
        (ShipModLoader.getFromVariant(root) ?: ShipModLoader.get(member, root))?.let { result.add(it) }
        fun addModules(variant: ShipVariantAPI) {
            for (slot in variant.stationModules.keys) {
                val module = variant.getModuleVariant(slot) ?: continue
                ShipModLoader.getFromVariant(module)?.let { result.add(it) }
                addModules(module)
            }
        }
        addModules(root)
        return result
    }
}
