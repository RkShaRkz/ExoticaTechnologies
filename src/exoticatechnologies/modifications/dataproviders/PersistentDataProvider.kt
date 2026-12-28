package exoticatechnologies.modifications.dataproviders

import com.fs.starfarer.api.GameState
import com.fs.starfarer.api.Global
import com.fs.starfarer.api.combat.ShipVariantAPI
import com.fs.starfarer.api.fleet.FleetMemberAPI
import exoticatechnologies.modifications.ShipModifications

class PersistentDataProvider : AbstractDataProvider() {
    fun getFromId(id: String): ShipModifications? {
        return shipModificationMap[id]
    }

    override fun get(member: FleetMemberAPI, variant: ShipVariantAPI): ShipModifications? {
        val mods: ShipModifications? = getFromId(member.id)
        if (mods != null) {
            VariantTagProvider.getInstance().set(member, variant, mods) //set variant tag
        }
        return mods
    }

    override fun set(member: FleetMemberAPI, variant: ShipVariantAPI, mods: ShipModifications) {
        throw RuntimeException("This provider is not intended to be used.")

        shipModificationMap[member.id] = mods
    }

    override fun remove(member: FleetMemberAPI, variant: ShipVariantAPI) {
        shipModificationMap.remove(member.id)
    }

    companion object {
        @JvmStatic
        var inst: PersistentDataProvider = PersistentDataProvider()

        val ET_PERSISTENTUPGRADEMAP = "ET_MODMAP"

        @JvmStatic
        val shipModificationMap: MutableMap<String, ShipModifications>
            get() {
                // No live game (title menu, title missions, still loading, headless tests): hand back an empty map.
                if (!hasLiveGame()) return HashMap()
                if (Global.getSector().persistentData[ET_PERSISTENTUPGRADEMAP] == null) {
                    Global.getSector().persistentData[ET_PERSISTENTUPGRADEMAP] = HashMap<String, ShipModifications>()
                }
                return Global.getSector().persistentData[ET_PERSISTENTUPGRADEMAP] as MutableMap<String, ShipModifications>
            }

        /**
         * Whether [Global.getSector] is a real, current game. It is never null: on the title menu it is a throwaway
         * sector, or the previous game's after "exit to title", so a null check cannot tell. The state can:
         * - CAMPAIGN: yes.
         * - COMBAT: only for campaign battles and the campaign refit simulator, not title missions or the title sim.
         * - TITLE: only while a save is being loaded (`onGameLoad` runs before the state switches to CAMPAIGN).
         *   A new game also runs its hooks in TITLE, but its sector has no stored data yet.
         * - null (startup) or no game API at all (headless tests): no.
         */
        internal fun hasLiveGame(): Boolean {
            val state = runCatching { Global.getCurrentState() }.getOrNull() ?: return false
            return when (state) {
                GameState.CAMPAIGN -> true
                GameState.COMBAT -> runCatching {
                    val engine = Global.getCombatEngine()
                    engine.isInCampaign || engine.isInCampaignSim
                }.getOrDefault(false)
                GameState.TITLE -> Global.LOADING_SAVE
                else -> false
            }
        }
    }
}