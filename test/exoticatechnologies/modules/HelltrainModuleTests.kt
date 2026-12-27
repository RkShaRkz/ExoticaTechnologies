package exoticatechnologies.modules

import com.fs.starfarer.api.combat.ShipVariantAPI
import com.fs.starfarer.api.fleet.FleetMemberAPI
import com.fs.starfarer.api.loading.VariantSource
import exoticatechnologies.hullmods.ExoticaHullmodSync
import exoticatechnologies.hullmods.ExoticaTechHM
import exoticatechnologies.modifications.ShipModLoader
import exoticatechnologies.modifications.ShipModifications
import exoticatechnologies.modifications.dataproviders.VariantTagProvider
import exoticatechnologies.modifications.isActuallyEmpty
import exoticatechnologies.modifications.modules.ModuleLocation
import exoticatechnologies.modifications.modules.ShipModules
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

/**
 * Multi-module behaviour on an ED Shipyards Helltrain-shaped ship: five segment slots that all hold the same
 * variant id. Two identical Helltrains are in play so cross-ship leaks show up.
 */
class HelltrainModuleTests {
    private val roots = mutableListOf<Pair<FleetMemberAPI?, ShipVariantAPI>>()
    private val refit = TestRefitView()

    private lateinit var shipA: FleetMemberAPI
    private lateinit var shipB: FleetMemberAPI

    class TestRefitView : ShipModules.RefitView {
        override var rootMember: FleetMemberAPI? = null
        override var rootVariant: ShipVariantAPI? = null
        override var displayedMember: FleetMemberAPI? = null
        override var displayedVariant: ShipVariantAPI? = null
    }

    @Before
    fun setUp() {
        DefaultSettings.install()
        ShipModules.clear()
        VariantTagProvider.getInstance().clearCache()
        ShipModules.rootSource = ShipModules.RootSource { roots.toList() }
        ShipModules.refitView = refit

        shipA = FakeMember.create(Helltrain.fixedTree(), "ISS Alpha")
        shipB = FakeMember.create(Helltrain.fixedTree(), "ISS Bravo")
        addFleetMember(shipA)
        addFleetMember(shipB)
    }

    @After
    fun tearDown() {
        ShipModules.clear()
    }

    private fun addFleetMember(member: FleetMemberAPI) {
        roots.add(member to member.variant)
        // Every node carries bandwidth-only data, as ShipModFactory.generateForChildModules leaves it.
        for (node in ShipModules.nodesOf(member.variant)) ShipModLoader.set(member, node.variant, bandwidthOnly())
    }

    private fun bandwidthOnly() = ShipModifications().apply { bandwidth = 100f }

    private fun withUpgrade() = bandwidthOnly().apply { upgrades.putUpgrade("test_upgrade", 1) }

    private fun segment(member: FleetMemberAPI, slot: String): ShipVariantAPI =
        ShipModules.nodeAt(member.variant, listOf(slot))!!

    private fun hasUpgrade(variant: ShipVariantAPI) =
        VariantTagProvider.getInstance().getFromVariant(variant)?.hasUpgrades() == true

    private fun allNodes(root: ShipVariantAPI) = ShipModules.nodesOf(root).map { it.variant }

    @Test
    fun every_segment_is_its_own_node_even_with_identical_variant_ids() {
        val paths = Helltrain.SLOTS.map { slot -> ShipModules.locate(segment(shipA, slot)).path }
        assertEquals(Helltrain.SLOTS.map { listOf(it) }, paths)

        val located = ShipModules.locate(segment(shipB, "SEGMENT3"))
        assertSame(shipB, located.ship.rootMember)
        assertEquals(listOf("SEGMENT3"), located.path)
    }

    @Test
    fun writing_one_segment_touches_no_sibling_segment_and_no_twin_ship() {
        ShipModLoader.set(shipA, segment(shipA, "SEGMENT1"), withUpgrade())

        assertTrue(hasUpgrade(segment(shipA, "SEGMENT1")))
        for (slot in Helltrain.SLOTS - "SEGMENT1") assertFalse(slot, hasUpgrade(segment(shipA, slot)))
        assertFalse(hasUpgrade(shipA.variant))
        for (node in allNodes(shipB.variant)) assertFalse(hasUpgrade(node))
    }

    @Test
    fun whole_ship_mods_see_a_segment_that_is_not_walked_first() {
        // SEGMENT1 is walked last; the old (member id + hullVariantId) de-duplication only ever read the first segment.
        ShipModLoader.set(shipA, segment(shipA, "SEGMENT1"), withUpgrade())

        val wholeShip = ShipModLoader.getWholeShipMods(shipA, shipA.variant)
        assertEquals(6, wholeShip.size)
        assertFalse(wholeShip.isActuallyEmpty())
        assertTrue(ShipModLoader.getWholeShipMods(shipB, shipB.variant).isActuallyEmpty())
    }

    @Test
    fun a_ship_without_exotica_never_strips_the_hullmod_from_another_ship() {
        ShipModLoader.set(shipA, segment(shipA, "SEGMENT1"), withUpgrade())
        ExoticaHullmodSync.apply(ShipModules.shipOf(shipA.variant, shipA))
        // The refit screen is showing ship A (root and its working copy) while ship B is processed.
        val workingA = shipA.variant.clone()
        refit.rootMember = shipA
        refit.rootVariant = workingA
        refit.displayedMember = shipA
        refit.displayedVariant = workingA

        ExoticaHullmodSync.strip(ShipModules.shipOf(shipB.variant, shipB))
        ShipModules.locate(segment(shipB, "SEGMENT2"), shipB).let { ExoticaHullmodSync.strip(it.ship) }

        for (node in allNodes(shipA.variant) + allNodes(workingA)) {
            assertTrue("$node lost the hullmod", node.hasHullMod(ExoticaTechHM.HULLMOD_ID))
        }
    }

    @Test
    fun hullmod_goes_on_every_node_of_the_ship_that_owns_the_data_only() {
        ShipModLoader.set(shipA, segment(shipA, "SEGMENT4"), withUpgrade())
        ExoticaHullmodSync.apply(ShipModules.shipOf(segment(shipA, "SEGMENT4"), shipA))

        for (node in allNodes(shipA.variant)) assertTrue(node.hasHullMod(ExoticaTechHM.HULLMOD_ID))
        for (node in allNodes(shipB.variant)) assertFalse(node.hasHullMod(ExoticaTechHM.HULLMOD_ID))
    }

    @Test
    fun refit_module_tab_writes_reach_the_same_segment_in_every_copy_only() {
        // Refit on ship A: working copy of the tree, segment 3 selected. The tab's member holds the working
        // tree's segment instance; the display edits its own clone of it.
        val workingA = shipA.variant.clone()
        val workingSegment3 = ShipModules.nodeAt(workingA, listOf("SEGMENT3"))!!
        val moduleMember = FakeMember.create(workingSegment3, null)
        val displayClone = workingSegment3.clone()
        refit.rootMember = shipA
        refit.rootVariant = workingA
        refit.displayedMember = moduleMember
        refit.displayedVariant = displayClone

        ShipModLoader.set(moduleMember, displayClone, withUpgrade())

        assertTrue(hasUpgrade(displayClone))
        assertTrue(hasUpgrade(workingSegment3))
        assertTrue(hasUpgrade(segment(shipA, "SEGMENT3")))
        for (slot in Helltrain.SLOTS - "SEGMENT3") {
            assertFalse(slot, hasUpgrade(segment(shipA, slot)))
            assertFalse(slot, hasUpgrade(ShipModules.nodeAt(workingA, listOf(slot))!!))
        }
        for (node in allNodes(shipB.variant)) assertFalse(hasUpgrade(node))

        // The module member resolves to ship A's root, so whole-ship decisions are made for the right ship.
        val location = ShipModules.locate(displayClone, moduleMember)
        assertSame(shipA, location.ship.rootMember)
        assertEquals(listOf("SEGMENT3"), location.path)
    }

    @Test
    fun a_shared_stock_segment_is_never_written_and_writing_by_slot_clones_it_first() {
        val stock = Helltrain.sharedStockSegment()
        val shipC = FakeMember.create(Helltrain.unfixedTree(stock), "ISS Charlie")
        roots.add(shipC to shipC.variant)

        // All five slots of the unfixed ship hand back the one shared instance; it can't be placed or written.
        assertSame(stock, segment(shipC, "SEGMENT1"))
        assertSame(stock, segment(shipC, "SEGMENT5"))
        assertFalse(ShipModules.locate(stock, shipC).isModule)
        ShipModLoader.set(shipC, stock, withUpgrade())
        assertNull(VariantTagProvider.getInstance().getFromVariant(stock))

        // Writing through a slot path makes the tree private first, so each segment gets its own instance.
        val ship = ShipModules.makeWritable(ShipModules.shipOf(shipC.variant, shipC))
        val node = ShipModules.nodeAt(ship.rootVariant, listOf("SEGMENT2"))!!
        assertFalse(node.isStockVariant)
        ShipModLoader.set(shipC, node, withUpgrade())

        assertTrue(hasUpgrade(segment(shipC, "SEGMENT2")))
        assertFalse(hasUpgrade(segment(shipC, "SEGMENT1")))
        assertNull(VariantTagProvider.getInstance().getFromVariant(stock))
        assertTrue(stock.tags.isEmpty())
    }

    @Test
    fun removing_a_whole_ship_clears_every_segment_of_that_ship_only() {
        ShipModLoader.set(shipA, segment(shipA, "SEGMENT1"), withUpgrade())
        ShipModLoader.set(shipB, segment(shipB, "SEGMENT1"), withUpgrade())

        ShipModLoader.removeWholeShip(shipA)

        for (node in allNodes(shipA.variant)) assertNull(VariantTagProvider.getInstance().getFromVariant(node))
        assertTrue(hasUpgrade(segment(shipB, "SEGMENT1")))
    }

    /** Opens the refit screen on [member], as RefitButtonAdder sees it. Returns the display's working copy. */
    private fun openRefit(member: FleetMemberAPI): ShipVariantAPI {
        val working = Helltrain.refitCopy(member.variant)
        refit.rootMember = member
        refit.rootVariant = working
        refit.displayedMember = member
        refit.displayedVariant = working
        return working
    }

    /** Closing the panel: the display's copy is saved over the displayed member's variant. */
    private fun saveRefit() {
        refit.displayedVariant!!.source = VariantSource.REFIT
        FakeMember.of(refit.displayedMember!!).variant = refit.displayedVariant!!.clone()
    }

    @Test
    fun the_first_refit_write_on_an_untouched_ship_survives_the_save() {
        val stock = Helltrain.sharedStockSegment()
        val sharedRoot = Helltrain.untouchedTree(stock)
        val shipC = FakeMember.create(sharedRoot, "ISS Charlie")
        roots.add(shipC to shipC.variant)
        val working = openRefit(shipC)
        assertTrue("the display's copy of a stock ship says it is stock", working.isStockVariant)

        ShipModLoader.set(shipC, working, withUpgrade())
        ExoticaHullmodSync.sync(shipC, working)
        assertTrue("the display's copy was left out", hasUpgrade(working))
        saveRefit()

        assertTrue(hasUpgrade(shipC.variant))
        for (node in allNodes(shipC.variant)) assertTrue("$node", node.hasHullMod(ExoticaTechHM.HULLMOD_ID))
        for (shared in listOf(sharedRoot, stock)) {
            assertTrue("shared stock variant was written", shared.isStockVariant && shared.tags.isEmpty())
            assertFalse(shared.hasHullMod(ExoticaTechHM.HULLMOD_ID))
        }
    }

    @Test
    fun the_first_refit_write_on_an_untouched_single_hull_ship_survives_the_save() {
        val sharedRoot = FakeVariant.create("wolf", "wolf_Assault", VariantSource.STOCK)
        val wolf = FakeMember.create(sharedRoot, "ISS Wolf")
        roots.add(wolf to wolf.variant)
        val working = openRefit(wolf)

        ShipModLoader.set(wolf, working, withUpgrade())
        ExoticaHullmodSync.sync(wolf, working)
        saveRefit()

        assertTrue(hasUpgrade(wolf.variant))
        assertTrue(wolf.variant.hasHullMod(ExoticaTechHM.HULLMOD_ID))
        assertTrue(sharedRoot.isStockVariant && sharedRoot.tags.isEmpty())
    }

    @Test
    fun a_segment_tab_of_an_untouched_ship_can_be_written() {
        val stock = Helltrain.sharedStockSegment()
        val shipC = FakeMember.create(Helltrain.untouchedTree(stock), "ISS Charlie")
        roots.add(shipC to shipC.variant)
        openRefit(shipC)
        // What RefitButtonAdder does when it first sees the ship.
        ShipModules.makeWritable(ShipModules.shipOf(shipC.variant, shipC))
        // Selecting a segment gives its member the instance in the ROOT MEMBER's tree, not the display's.
        val inTree = segment(shipC, "SEGMENT4")
        assertFalse("the segment is still the shared stock instance", inTree.isStockVariant)
        val moduleMember = FakeMember.create(inTree, null)
        val display = inTree.clone()
        refit.displayedMember = moduleMember
        refit.displayedVariant = display

        ShipModLoader.set(moduleMember, display, withUpgrade())
        ExoticaHullmodSync.sync(moduleMember, display)
        saveRefit()
        shipC.variant.setModuleVariant("SEGMENT4", moduleMember.variant)

        assertTrue(hasUpgrade(segment(shipC, "SEGMENT4")))
        for (slot in Helltrain.SLOTS - "SEGMENT4") assertFalse(slot, hasUpgrade(segment(shipC, slot)))
        for (node in allNodes(shipC.variant)) assertTrue("$node", node.hasHullMod(ExoticaTechHM.HULLMOD_ID))
        assertTrue(stock.tags.isEmpty())
    }

    @Test
    fun a_segment_put_into_a_registered_tree_is_found_there() {
        // Not in any fleet: no scan can help, only the ship the caller names.
        val shipC = FakeMember.create(Helltrain.fixedTree(), "ISS Charlie")
        ShipModules.makeWritable(ShipModules.shipOf(shipC.variant, shipC))
        shipC.variant.setModuleVariant("SEGMENT3", segment(shipC, "SEGMENT3").clone())
        assertEquals(listOf("SEGMENT3"), ShipModules.locate(segment(shipC, "SEGMENT3"), shipC).path)

        shipC.variant.setModuleVariant("SEGMENT2", segment(shipC, "SEGMENT2").clone())
        ShipModules.makeWritable(ShipModules.shipOf(shipC.variant, shipC))
        assertEquals(listOf("SEGMENT2"), ShipModules.locate(segment(shipC, "SEGMENT2")).path)
    }

    @Test
    fun a_segment_seen_before_its_ship_moves_into_the_ship_later() {
        var now = 10_000L
        ShipModules.testsOnly_setClock { now }
        try {
            val shipC = FakeMember.create(Helltrain.fixedTree(), "ISS Charlie")
            val inTree = segment(shipC, "SEGMENT1")
            val temp = FakeMember.create(inTree, "temp")
            // The ship is not listed yet: the segment can only stand for itself.
            assertFalse(ShipModules.locate(inTree, temp).isModule)

            roots.add(shipC to shipC.variant)
            now += 2_000L
            val location = ShipModules.locate(inTree, temp)
            assertEquals(listOf("SEGMENT1"), location.path)
            assertSame(shipC, location.ship.rootMember)
        } finally {
            ShipModules.testsOnly_setClock { System.currentTimeMillis() }
        }
    }

    @Test
    fun an_unplaceable_variant_scans_at_most_once_per_window() {
        var now = 10_000L
        var scans = 0
        ShipModules.testsOnly_setClock { now }
        ShipModules.rootSource = ShipModules.RootSource { scans++; roots.toList() }
        try {
            val stranger = FakeVariant.create("stranger", "stranger_variant")
            val member = FakeMember.create(stranger, "ISS Stranger")
            repeat(50) { ShipModules.locate(stranger); ShipModules.locate(stranger, member) }
            assertEquals("the first miss scans, repeats wait", 1, scans)
            now += 1_001L
            repeat(50) { ShipModules.locate(stranger, member) }
            assertEquals(2, scans)
        } finally {
            ShipModules.testsOnly_setClock { System.currentTimeMillis() }
        }
    }

    @Test
    fun removing_modifications_a_ship_does_not_have_invalidates_nothing() {
        ShipModLoader.removeWholeShip(shipA)
        val generation = ShipModules.currentGeneration

        ShipModLoader.removeWholeShip(shipA)

        assertEquals(generation, ShipModules.currentGeneration)
    }

    @Test
    fun whole_ship_mods_are_reused_until_something_is_written() {
        val first = ShipModLoader.getWholeShipMods(shipA, shipA.variant)
        assertSame(first, ShipModLoader.getWholeShipMods(shipA, segment(shipA, "SEGMENT2")))

        ShipModLoader.set(shipA, segment(shipA, "SEGMENT2"), withUpgrade())

        assertFalse(ShipModLoader.getWholeShipMods(shipA, shipA.variant).isActuallyEmpty())
    }

    @Test
    fun combat_module_member_resolves_to_the_root_member() {
        // Combat builds each module ship from rootMember.variant.getModuleVariant(slot) with a "temp" member.
        val tempMember = FakeMember.create(segment(shipB, "SEGMENT5"), "temp")
        val location: ModuleLocation = ShipModules.locate(tempMember.variant, tempMember)
        assertSame(shipB, location.ship.rootMember)
        assertTrue(location.isModule)
        assertNotNull(ShipModLoader.get(tempMember, tempMember.variant))
    }
}
