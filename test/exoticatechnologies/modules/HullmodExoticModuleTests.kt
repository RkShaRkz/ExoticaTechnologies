package exoticatechnologies.modules

import com.fs.starfarer.api.combat.ShipVariantAPI
import com.fs.starfarer.api.fleet.FleetMemberAPI
import exoticatechnologies.hullmods.ExoticaTechHM
import exoticatechnologies.modifications.ShipModLoader
import exoticatechnologies.modifications.ShipModifications
import exoticatechnologies.modifications.dataproviders.VariantTagProvider
import exoticatechnologies.modifications.exotics.ExoticData
import exoticatechnologies.modifications.exotics.ExoticsHandler
import exoticatechnologies.modifications.exotics.impl.HullmodExotic
import exoticatechnologies.modifications.modules.ShipModules
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.awt.Color

/**
 * [HullmodExotic] on an ED Shipyards Helltrain-shaped ship (a root and five segments that share one variant id),
 * with an identical twin ship in the fleet so cross-ship leaks show up.
 *
 * Covers what the deleted `HullmodExoticHandler` tests used to: install extent (one node or the whole ship),
 * removal, and the stats-pass install with its re-entry through `updateStats()`.
 */
class HullmodExoticModuleTests {
    private val roots = mutableListOf<Pair<FleetMemberAPI?, ShipVariantAPI>>()
    private val refit = HelltrainModuleTests.TestRefitView()

    private lateinit var shipA: FleetMemberAPI
    private lateinit var shipB: FleetMemberAPI

    /** Installs only on the node that owns it. */
    private lateinit var singleNode: HullmodExotic

    /** Installs on every node of the ship, like Alpha Subcore and Daemon Core. */
    private lateinit var wholeShip: HullmodExotic

    @Before
    fun setUp() {
        DefaultSettings.install()
        ShipModules.clear()
        VariantTagProvider.getInstance().clearCache()
        ShipModules.rootSource = ShipModules.RootSource { roots.toList() }
        ShipModules.refitView = refit

        singleNode = HullmodExotic(SINGLE_KEY, settings(), SINGLE_HULLMOD, "TestSingle", Color.WHITE)
        wholeShip = object : HullmodExotic(WHOLE_KEY, settings(), WHOLE_HULLMOD, "TestWhole", Color.WHITE) {
            override fun installsOnWholeShip() = true
        }
        // ExoticData resolves its exotic through the registry when the data is serialized to the variant tag.
        ExoticsHandler.EXOTICS[SINGLE_KEY] = singleNode
        ExoticsHandler.EXOTICS[WHOLE_KEY] = wholeShip

        shipA = FakeMember.create(Helltrain.fixedTree(), "ISS Alpha")
        shipB = FakeMember.create(Helltrain.fixedTree(), "ISS Bravo")
        addFleetMember(shipA)
        addFleetMember(shipB)
    }

    @After
    fun tearDown() {
        ExoticsHandler.EXOTICS.remove(SINGLE_KEY)
        ExoticsHandler.EXOTICS.remove(WHOLE_KEY)
        ShipModules.clear()
    }

    private fun settings() = JSONObject().put("name", "Test exotic")

    private fun addFleetMember(member: FleetMemberAPI) {
        roots.add(member to member.variant)
        // Every node carries bandwidth-only data, as ShipModFactory.generateForChildModules leaves it.
        for (node in ShipModules.nodesOf(member.variant)) {
            ShipModLoader.set(member, node.variant, ShipModifications().apply { bandwidth = 100f })
        }
    }

    private fun segment(member: FleetMemberAPI, slot: String): ShipVariantAPI =
        ShipModules.nodeAt(member.variant, listOf(slot))!!

    private fun allNodes(member: FleetMemberAPI) = ShipModules.nodesOf(member.variant).map { it.variant }

    private fun modsOf(variant: ShipVariantAPI) = VariantTagProvider.getInstance().getFromVariant(variant)

    /** What the install method does before calling onInstall: the exotic goes into the acting node's data. */
    private fun giveExotic(member: FleetMemberAPI, node: ShipVariantAPI, exotic: HullmodExotic): ShipModifications {
        val mods = ShipModLoader.get(member, node)!!
        mods.putExotic(ExoticData(exotic.key))
        ShipModLoader.set(member, node, mods)
        return mods
    }

    /** A stats pass as ExoticaTechHM runs it: the effect gets the ROOT member, the stats are the node's own. */
    private fun statsPass(exotic: HullmodExotic, rootMember: FleetMemberAPI, node: ShipVariantAPI, statsMember: FleetMemberAPI?) {
        val mods = ShipModLoader.getWholeShipMods(rootMember, node).first { it.hasExotic(exotic) }
        exotic.applyExoticToStats("test", FakeStats.create(node, statsMember), rootMember, mods, mods.getExoticData(exotic)!!)
    }

    @Test
    fun a_module_stats_pass_installs_a_single_node_exotic_on_that_module_only() {
        val segment3 = segment(shipA, "SEGMENT3")
        giveExotic(shipA, segment3, singleNode)
        // Combat builds the module ship with a temporary member holding the in-tree segment instance.
        val temp = FakeMember.create(segment3, "temp")

        statsPass(singleNode, shipA, segment3, temp)

        assertTrue(segment3.hasHullMod(SINGLE_HULLMOD))
        assertFalse("the root got the module's exotic", modsOf(shipA.variant)!!.hasExotic(singleNode))
        assertFalse("the root got the module's hullmod", shipA.variant.hasHullMod(SINGLE_HULLMOD))
        for (slot in Helltrain.SLOTS - "SEGMENT3") assertFalse(slot, segment(shipA, slot).hasHullMod(SINGLE_HULLMOD))
        for (node in allNodes(shipB)) assertFalse(node.hasHullMod(SINGLE_HULLMOD))
    }

    @Test
    fun a_stats_pass_of_a_node_that_only_shares_the_effect_installs_nothing() {
        giveExotic(shipA, segment(shipA, "SEGMENT3"), singleNode)

        // The root's own pass: the exotic lives on SEGMENT3, so the root has nothing to install.
        statsPass(singleNode, shipA, shipA.variant, shipA)

        assertFalse(modsOf(shipA.variant)!!.hasExotic(singleNode))
        for (node in allNodes(shipA)) assertFalse("$node", node.hasHullMod(SINGLE_HULLMOD))
    }

    @Test
    fun a_whole_ship_install_reaches_every_node_of_that_ship_only() {
        giveExotic(shipA, shipA.variant, wholeShip)

        wholeShip.onInstall(shipA)

        for (node in allNodes(shipA)) {
            assertTrue("$node has no exotic hullmod", node.hasHullMod(WHOLE_HULLMOD))
            assertTrue("$node has no Exotica hullmod", node.hasHullMod(ExoticaTechHM.HULLMOD_ID))
            assertTrue("$node has no exotic data", modsOf(node)!!.hasExotic(wholeShip))
        }
        for (node in allNodes(shipB)) {
            assertFalse(node.hasHullMod(WHOLE_HULLMOD))
            assertFalse(node.hasHullMod(ExoticaTechHM.HULLMOD_ID))
            assertFalse(modsOf(node)!!.hasExotic(wholeShip))
        }
    }

    @Test
    fun the_stats_update_an_install_triggers_does_not_install_again() {
        giveExotic(shipA, shipA.variant, wholeShip)
        val fake = FakeMember.of(shipA)
        var reentries = 0
        // updateStats runs the stats pass of the ship again, as the game does: it must not recurse. Something else
        // strips a segment inside that update, so the ship never looks fully installed from in there.
        fake.onUpdateStats = {
            reentries++
            check(reentries < 10) { "updateStats -> applyExoticToStats -> install recursed" }
            ExoticaTechHM.removeHullModFromVariant(segment(shipA, "SEGMENT2"))
            statsPass(wholeShip, shipA, shipA.variant, shipA)
        }

        statsPass(wholeShip, shipA, shipA.variant, shipA)

        assertEquals("one sync, one stats update", 1, fake.statsUpdates)
        for (node in allNodes(shipA)) assertTrue("$node", node.hasHullMod(WHOLE_HULLMOD))
    }

    @Test
    fun stats_passes_on_an_installed_ship_change_nothing() {
        giveExotic(shipA, shipA.variant, wholeShip)
        wholeShip.onInstall(shipA)
        val fake = FakeMember.of(shipA)
        fake.statsUpdates = 0
        val generation = ShipModules.currentGeneration

        for (node in allNodes(shipA)) statsPass(wholeShip, shipA, node, shipA)

        assertEquals("a stats pass synced the hullmod again", 0, fake.statsUpdates)
        assertEquals("a stats pass wrote data", generation, ShipModules.currentGeneration)
    }

    @Test
    fun a_suppressed_hullmod_is_not_installed_again_by_every_stats_pass() {
        giveExotic(shipA, shipA.variant, wholeShip)
        wholeShip.onInstall(shipA)
        FakeVariant.of(segment(shipA, "SEGMENT3")).suppressed.add(WHOLE_HULLMOD)
        val fake = FakeMember.of(shipA)
        fake.statsUpdates = 0
        ShipModules.bumpGeneration()
        val generation = ShipModules.currentGeneration

        for (node in allNodes(shipA)) statsPass(wholeShip, shipA, node, shipA)

        assertEquals(0, fake.statsUpdates)
        assertEquals(generation, ShipModules.currentGeneration)
    }

    @Test
    fun the_first_refit_install_on_an_untouched_ship_reaches_the_display_copy() {
        val stock = Helltrain.sharedStockSegment()
        val shipC = FakeMember.create(Helltrain.untouchedTree(stock), "ISS Charlie")
        roots.add(shipC to shipC.variant)
        val working = Helltrain.refitCopy(shipC.variant)
        refit.rootMember = shipC
        refit.rootVariant = working
        refit.displayedMember = shipC
        refit.displayedVariant = working

        // Opening the panel gives every segment its (bandwidth-only) data.
        ShipModules.makeWritable(ShipModules.shipOf(shipC.variant, shipC))
        for (slot in Helltrain.SLOTS) ShipModLoader.set(shipC, segment(shipC, slot), ShipModifications().apply { bandwidth = 100f })

        // InstallMethod.apply: data, Exotica hullmod, then the exotic's own install.
        ShipModLoader.set(shipC, working, ShipModifications().apply { bandwidth = 100f; putExotic(ExoticData(WHOLE_KEY)) })
        ExoticaTechHM.addToFleetMember(shipC, working)
        wholeShip.onInstall(shipC)

        for (node in ShipModules.nodesOf(working).map { it.variant } + allNodes(shipC)) {
            assertTrue("$node has no exotic hullmod", node.hasHullMod(WHOLE_HULLMOD))
            assertTrue("$node has no Exotica hullmod", node.hasHullMod(ExoticaTechHM.HULLMOD_ID))
            assertTrue("$node has no exotic data", modsOf(node)!!.hasExotic(wholeShip))
        }
        assertFalse(stock.hasHullMod(WHOLE_HULLMOD))
    }

    @Test
    fun a_stats_pass_puts_back_an_exotica_hullmod_a_segment_lost() {
        giveExotic(shipA, shipA.variant, wholeShip)
        wholeShip.onInstall(shipA)
        // The ship was seen fully installed a moment ago.
        statsPass(wholeShip, shipA, shipA.variant, shipA)
        // An old save: the segment kept the exotic's hullmod but not the Exotica one.
        ExoticaTechHM.removeHullModFromVariant(segment(shipA, "SEGMENT2"))

        statsPass(wholeShip, shipA, shipA.variant, shipA)

        assertTrue(segment(shipA, "SEGMENT2").hasHullMod(ExoticaTechHM.HULLMOD_ID))
    }

    @Test
    fun destroying_a_whole_ship_exotic_clears_the_other_nodes_of_that_ship_only() {
        giveExotic(shipA, shipA.variant, wholeShip)
        wholeShip.onInstall(shipA)
        giveExotic(shipB, shipB.variant, wholeShip)
        wholeShip.onInstall(shipB)

        wholeShip.onDestroy(shipA)

        for (node in allNodes(shipA)) assertFalse("$node kept the hullmod", node.hasHullMod(WHOLE_HULLMOD))
        // The destroy method clears the acting node's data itself; onDestroy clears every other node.
        for (slot in Helltrain.SLOTS) assertFalse(slot, modsOf(segment(shipA, slot))!!.hasExotic(wholeShip))
        for (node in allNodes(shipB)) {
            assertTrue("$node of the twin lost the hullmod", node.hasHullMod(WHOLE_HULLMOD))
            assertTrue("$node of the twin lost the data", modsOf(node)!!.hasExotic(wholeShip))
        }
    }

    companion object {
        const val SINGLE_KEY = "TestSingleNodeExotic"
        const val WHOLE_KEY = "TestWholeShipExotic"
        const val SINGLE_HULLMOD = "test_single_node_hullmod"
        const val WHOLE_HULLMOD = "test_whole_ship_hullmod"
    }
}
