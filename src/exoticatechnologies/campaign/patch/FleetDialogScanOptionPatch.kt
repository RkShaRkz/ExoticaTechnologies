package exoticatechnologies.campaign.patch

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.campaign.InteractionDialogAPI
import com.fs.starfarer.api.campaign.OptionPanelAPI
import com.fs.starfarer.api.fleet.FleetMemberAPI
import com.fs.starfarer.api.impl.campaign.FleetEncounterContext
import com.fs.starfarer.api.impl.campaign.FleetInteractionDialogPluginImpl
import com.fs.starfarer.api.util.Misc
import exoticatechnologies.campaign.ScanUtils
import exoticatechnologies.campaign.listeners.AutoClosingOptionDelegate
import exoticatechnologies.campaign.listeners.CampaignEventListener
import exoticatechnologies.modifications.ShipModLoader
import exoticatechnologies.util.StringUtils
import exoticatechnologies.util.reflect.PatchReflection
import patchlib.api.context.BeforeContext
import patchlib.api.match.ClassMatch
import patchlib.api.match.MethodMatch
import patchlib.api.patch.Before
import patchlib.api.patch.Patch

/**
 * Puts the "scan fleet" option directly above "Leave" (or whichever exit option the view offers) in the fleet
 * interaction dialog, by running before the dialog adds that option itself.
 *
 * Placement comes from the insertion order, so the options added afterwards keep the index-based hotkey and
 * confirmation bookkeeping the panel gives them as it adds them. The mod used to add its option last and
 * then reorder the panel's internal list, which shifted every later option's index and needed the old
 * hotkey/confirmation state copied across — work that needed java.lang.reflect, which 0.98 refuses to load
 * for mod code.
 *
 * The panel class has no API, so it is matched by package, [OptionPanelAPI] subtype and the shape of the
 * three-argument `addOption(String, Object, String)`: the dialog adds "Leave" through that overload.
 * 0.98.5a-RC4: `com.fs.starfarer.ui.newui.public` (0.98a-RC8 had it as `_c182`). The name changes
 * between builds, the package and shape should not; if this never installs, the option simply does not appear.
 */
@Patch(target = ClassMatch(
        packageName = "com.fs.starfarer.ui.newui",
        subtype = OptionPanelAPI::class,
        methodMatches = [MethodMatch(methodName = "addOption", parameterCount = 3)]
))
object FleetDialogScanOptionPatch {
    private const val SCAN = "scan"

    /**
     * The dialog builds the opening options inside its own `init`, while `campaignUI.currentInteractionDialog` is
     * still null, so the plugin is captured one hook earlier by [FleetDialogStatePatch] and the dialog is read
     * off it. A dialog found through `campaignUI` covers the later views.
     */
    @Volatile
    private var lastPlugin: FleetInteractionDialogPluginImpl? = null

    @JvmStatic
    fun capture(plugin: FleetInteractionDialogPluginImpl) {
        lastPlugin = plugin
    }

    private fun dialogFor(panel: OptionPanelAPI): InteractionDialogAPI? {
        lastPlugin?.let { plugin ->
            val dialog = PatchReflection.field("dialog", plugin) as? InteractionDialogAPI
            if (dialog != null && dialog.optionPanel === panel) return dialog
        }
        val dialog = Global.getSector()?.campaignUI?.currentInteractionDialog ?: return null
        return if (dialog.optionPanel === panel) dialog else null
    }

    @JvmStatic
    @Before(target = MethodMatch(methodName = "addOption", parameterCount = 3))
    fun addScanOptionBeforeLeave(context: BeforeContext) {
        PatchReflection.attach(context)
        val panel = context.getSelf() as? OptionPanelAPI ?: return
        // A hostile fleet that can catch the player offers no "Leave", only the disengage options, so the scan
        // goes above whichever exit option comes first.
        if (context.getArg(1) !in EXIT_OPTIONS) return
        // Only the pre-battle views offer these.
        if (PRE_BATTLE_OPTIONS.none { panel.hasOption(it) }) return
        if (panel.hasOption(SCAN)) return

        val dialog = dialogFor(panel) ?: return
        val plugin = dialog.plugin as? FleetInteractionDialogPluginImpl ?: return
        val battle = (plugin.context as? FleetEncounterContext)?.battle ?: return
        // The opening options are built in the dialog's init, before reportShownInteractionDialog generates the
        // fleets' mods, so generate them here (seeded by fleet id, so the listener's later pass gives the same result).
        val playerFleet = Global.getSector().playerFleet
        battle.bothSides.orEmpty()
            .filter { it != playerFleet && it.fleetData.membersListCopy.any { m -> !m.isFighterWing && ShipModLoader.get(m, m.variant) == null } }
            .forEach { CampaignEventListener.applyExtraSystemsToFleet(it) }
        val notable = notableMembers(battle.nonPlayerCombined?.fleetData?.membersListCopy)
        if (notable.isEmpty()) return

        panel.addOption(StringUtils.getString("FleetScanner", "FleetScanOption"), SCAN, Misc.getBasePlayerColor(), null)
        panel.addOptionConfirmation(SCAN, AutoClosingOptionDelegate { ScanUtils.showNotableShipsPanel(dialog, notable) })
    }

    private val EXIT_OPTIONS = setOf(
        FleetInteractionDialogPluginImpl.OptionId.LEAVE,
        FleetInteractionDialogPluginImpl.OptionId.DISENGAGE,
        FleetInteractionDialogPluginImpl.OptionId.ATTEMPT_TO_DISENGAGE,
        FleetInteractionDialogPluginImpl.OptionId.CLEAN_DISENGAGE,
        FleetInteractionDialogPluginImpl.OptionId.LET_THEM_GO,
    )

    private val PRE_BATTLE_OPTIONS = listOf(
        FleetInteractionDialogPluginImpl.OptionId.ENGAGE,
        FleetInteractionDialogPluginImpl.OptionId.FORCE_ENGAGE,
        FleetInteractionDialogPluginImpl.OptionId.PURSUE,
        FleetInteractionDialogPluginImpl.OptionId.HARRY_PURSUE,
        FleetInteractionDialogPluginImpl.OptionId.OPEN_COMM,
        FleetInteractionDialogPluginImpl.OptionId.JOIN_ONGOING_BATTLE,
        FleetInteractionDialogPluginImpl.OptionId.CONTINUE_ONGOING_BATTLE,
    )

    private fun notableMembers(members: List<*>?): List<FleetMemberAPI> =
        members.orEmpty().filterIsInstance<FleetMemberAPI>().filter { !it.isFighterWing && ScanUtils.isFleetMemberNotable(it) }
}

/**
 * Stores the fleet dialog's plugin for [FleetDialogScanOptionPatch], which needs the dialog while the dialog is
 * still being created (`campaignUI.currentInteractionDialog` is null until that has finished).
 *
 * The hook sits on the method that rebuilds the pre-battle options, because it runs within the same call that
 * adds them: the plugin already holds its `dialog` by then.
 */
@Patch(target = ClassMatch(
        type = FleetInteractionDialogPluginImpl::class,
        methodMatches = [MethodMatch(methodName = "updateMainState", parameterCount = 1)]
))
object FleetDialogStatePatch {
    @JvmStatic
    @Before(target = MethodMatch(methodName = "updateMainState", parameterCount = 1))
    fun capturePlugin(context: BeforeContext) {
        PatchReflection.attach(context)
        val plugin = context.getSelf() as? FleetInteractionDialogPluginImpl ?: return
        FleetDialogScanOptionPatch.capture(plugin)
    }
}
