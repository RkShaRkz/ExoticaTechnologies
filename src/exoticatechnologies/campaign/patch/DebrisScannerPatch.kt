package exoticatechnologies.campaign.patch

import com.fs.starfarer.api.campaign.InteractionDialogAPI
import com.fs.starfarer.api.fleet.FleetMemberAPI
import com.fs.starfarer.api.impl.campaign.rulecmd.salvage.special.ShipRecoverySpecial
import exoticatechnologies.modifications.ShipModLoader
import exoticatechnologies.ui.scan.FleetScan
import exoticatechnologies.util.reflect.PatchReflection
import patchlib.api.context.AfterContext
import patchlib.api.match.ClassMatch
import patchlib.api.match.MethodMatch
import patchlib.api.patch.After
import patchlib.api.patch.Patch

/**
 * Turns the scan on while the salvage dialog offers the ships of a debris field or a derelict (`ShipRecoverySpecial`).
 * That is an ordinary rules dialog, so nothing else tells the scan that its ships are up for recovery. The marks and the
 * tooltip section themselves come from [FleetViewScanPatch], [SingleShipScanPatch] and [FleetShipTooltipPatch].
 *
 * What a wreck carries hangs off the salvage data (variant tags, or the wreck's own member id), which is what the mod's
 * debris scan reads too, so each ship is paired with its data as the game builds the one from the other. The game skips
 * wrecks that cannot be boarded, so pairing the two lists by position afterwards would not hold.
 */
@Patch(target = ClassMatch(type = ShipRecoverySpecial::class))
object DebrisScannerPatch {
    @JvmStatic
    @After(target = MethodMatch(methodName = "addMember", parameterCount = 1))
    fun afterAddMember(context: AfterContext) {
        PatchReflection.attach(context)
        val special = context.getSelf() ?: return
        val wreck = context.getArg(0) as? ShipRecoverySpecial.PerShipData ?: return
        val member = (PatchReflection.field("members", special) as? List<*>)?.lastOrNull() as? FleetMemberAPI ?: return
        // A skipped wreck adds no ship: the last one is then an earlier wreck's.
        if (!FleetScan.knowsWreck(member)) FleetScan.addWreck(member, ShipModLoader.getForSpecialData(wreck))
    }

    @JvmStatic
    @After(target = MethodMatch(methodName = "init", parameterCount = 2))
    fun afterInit(context: AfterContext) {
        (context.getArg(0) as? InteractionDialogAPI)?.let { FleetScan.beginRecovery(it) }
    }

    @JvmStatic
    @After(target = MethodMatch(methodName = "optionSelected", parameterCount = 2))
    fun afterOptionSelected(context: AfterContext) {
        val choice = context.getArg(1)
        if (choice == ShipRecoverySpecial.NOT_NOW || choice == ShipRecoverySpecial.RECOVERY_FINISHED) FleetScan.endRecovery()
    }
}
