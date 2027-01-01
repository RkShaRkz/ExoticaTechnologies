package exoticatechnologies.campaign.patch

import com.fs.starfarer.api.campaign.VisualPanelAPI
import com.fs.starfarer.api.fleet.FleetMemberAPI
import com.fs.starfarer.api.ui.CustomPanelAPI
import com.fs.starfarer.api.ui.LabelAPI
import com.fs.starfarer.api.ui.UIPanelAPI
import exoticatechnologies.ui.scan.FleetScan
import exoticatechnologies.util.reflect.PatchReflection
import patchlib.api.context.AfterContext
import patchlib.api.context.BeforeContext
import patchlib.api.match.ClassMatch
import patchlib.api.match.MethodMatch
import patchlib.api.patch.After
import patchlib.api.patch.Before
import patchlib.api.patch.Patch
import patchlib.api.query.FieldQuery
import patchlib.api.query.MethodQuery

/**
 * Puts the scan's marks on the game's grid of ship icons as soon as the grid has its size. The game makes a new grid
 * whenever it rebuilds the fleet view, so this follows every rebuild. The same grid serves other screens too: the marks
 * draw only where the scan runs (see [FleetScan]).
 *
 * The grid has no API type of its own, so it is matched by package, [UIPanelAPI] and the readable
 * `getButtonForMember`, which only it declares. 0.98.5a: `com.fs.starfarer.campaign.ui.supersuper` (0.98a-RC8: `S`).
 */
@Patch(target = ClassMatch(
        packageName = "com.fs.starfarer.campaign.ui",
        subtype = UIPanelAPI::class,
        methodMatches = [MethodMatch(methodName = "getButtonForMember", parameterCount = 1)]
))
object FleetViewScanPatch {
    private const val ATTACHED = "exoticatechnologies_fleetMarks"

    @JvmStatic
    @After(target = MethodMatch(methodName = "sizeChanged", parameterCount = 2))
    fun attachMarks(context: AfterContext) {
        PatchReflection.attach(context)
        val grid = context.getSelf() as? UIPanelAPI ?: return
        if (context.getData().get<Any?>(ATTACHED) != null) return
        context.getData().put(ATTACHED, true)
        FleetScan.attachMarks(grid)
    }
}

/**
 * Puts the mark on the large picture of a single ship, which is how the game shows a derelict instead of a grid. The
 * picture's class has no readable name or members, so it is taken from the visual panel right after that has added it.
 */
@Patch(target = ClassMatch(subtype = VisualPanelAPI::class))
object SingleShipScanPatch {
    @JvmStatic
    @After(target = MethodMatch(methodName = "showFleetMemberInfo", parameterCount = 2))
    fun attachMark(context: AfterContext) {
        PatchReflection.attach(context)
        val member = context.getArg(0) as? FleetMemberAPI ?: return
        val view = (context.getSelf() as? UIPanelAPI)?.childrenCopy2?.lastOrNull() as? UIPanelAPI ?: return
        FleetScan.attachMark(view, member)
    }
}

/**
 * Adds the "Exotica technologies" section to the bottom of a ship's tooltip wherever the scan runs.
 *
 * The game rebuilds the tooltip's contents each time it is shown and then calls the base `beforeShown`, which places the
 * tooltip by its height. Running before that base method is the one moment where the contents are complete and the
 * height can still change. The class and the members used (`codexFleetMember`, `getContents`, `updateSize`) have readable
 * names but no API behind them: check them first after a game update.
 */
@Patch(target = ClassMatch(typeName = "com.fs.starfarer.ui.impl.StandardTooltipV2"))
object FleetShipTooltipPatch {
    private const val SECTION = "exoticatechnologies_section"
    private val MEMBER = FieldQuery.create().fieldName("codexFleetMember").build()
    private val CONTENTS = MethodQuery.create().methodName("getContents").parameterCount(0).build()
    private val UPDATE_SIZE = MethodQuery.create().methodName("updateSize").parameterCount(0).build()

    @JvmStatic
    @Before(target = MethodMatch(methodName = "beforeShown", parameterCount = 0))
    fun addSection(context: BeforeContext) {
        if (!FleetScan.isActive()) return
        if (!context.hasField(MEMBER) || !context.hasMethod(CONTENTS) || !context.hasMethod(UPDATE_SIZE)) return
        val member = context.getField<Any?>(MEMBER).get() as? FleetMemberAPI ?: return
        val mods = FleetScan.modsOf(member) ?: return
        val contents = context.getMethod(CONTENTS).call<Any?>() as? UIPanelAPI ?: return

        // A tooltip whose contents were not rebuilt since the last time still holds its section.
        val previous = context.getData().get<Any?>(SECTION) as? CustomPanelAPI
        if (previous != null && PatchReflection.invoke("getParent", previous) === contents) return

        val width = contents.position.width
        val height = contents.position.height
        val section = FleetScan.tooltipSection(mods, width)
        contents.addComponent(section).inTL(0f, height + GAP)
        // The line on a ship that costs a story point hangs from the bottom edge: hold it where it is, above the section.
        val hanging = contents.childrenCopy2.filterIsInstance<LabelAPI>().filter { it.position.y - contents.position.y in 0f..BOTTOM_LINE }
        contents.position.setSize(width, height + GAP + section.position.height)
        for (line in hanging) line.position.inTL(LINE_INSET, height - BOTTOM_LINE - line.position.height)
        context.getMethod(UPDATE_SIZE).call<Any?>()
        context.getData().putWeak(SECTION, section)
    }

    private const val GAP = 10f

    /** Where the game puts that line: 5 from the left and 3 above the bottom. */
    private const val LINE_INSET = 5f
    private const val BOTTOM_LINE = 3f
}
