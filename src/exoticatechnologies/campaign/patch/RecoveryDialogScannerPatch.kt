package exoticatechnologies.campaign.patch

import com.fs.starfarer.api.ui.UIPanelAPI
import com.fs.starfarer.ui.newui.FleetMemberRecoveryDialog
import exoticatechnologies.ui.scan.FleetScan
import patchlib.api.context.AfterContext
import patchlib.api.match.ClassMatch
import patchlib.api.match.MethodMatch
import patchlib.api.patch.After
import patchlib.api.patch.Patch

/**
 * Turns the scan on while the ship recovery popup is open, whichever dialog opened it. Its two lists are the same grid
 * the fleet view uses, so [FleetViewScanPatch] marks their ships and [FleetShipTooltipPatch] extends their tooltips.
 *
 * The class is named in 0.98.5a-RC4 (`com.fs.starfarer.ui.newui.FleetMemberRecoveryDialog`, unchanged since
 * 0.98a-RC8) and is matched as a subtype, so a mod's subclass of it is covered too.
 */
@Patch(target = ClassMatch(subtype = FleetMemberRecoveryDialog::class))
object RecoveryDialogScannerPatch {
    @JvmStatic
    @After(target = MethodMatch(methodName = "show", parameterCount = 2))
    fun afterShow(context: AfterContext) {
        FleetScan.setRecoveryPopup(context.getSelf() as? UIPanelAPI)
    }

    @JvmStatic
    @After(target = MethodMatch(methodName = "dismiss", parameterCount = 1))
    fun afterDismiss(context: AfterContext) {
        FleetScan.setRecoveryPopup(null)
    }
}
