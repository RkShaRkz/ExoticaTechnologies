package exoticatechnologies.campaign.patch

import com.fs.starfarer.api.campaign.FleetDataAPI
import com.fs.starfarer.api.fleet.FleetMemberAPI
import exoticatechnologies.ETModSettings
import exoticatechnologies.campaign.ScuttleRecovery
import patchlib.api.context.BeforeContext
import patchlib.api.match.ClassMatch
import patchlib.api.match.MethodMatch
import patchlib.api.patch.Before
import patchlib.api.patch.Patch

/**
 * Returns a ship's upgrades and exotics to the player's cargo when it is scuttled from the fleet screen. The game has no
 * listener for scuttling. It already gives back weapons, wings and hullmod items in this same method, which the fleet
 * screen calls once the player confirms. Does nothing unless [ETModSettings.RETURN_CHIPS_ON_SCUTTLE] is on.
 *
 * Runs before the original, while the ship is still whole and in the fleet.
 */
@Patch(target = ClassMatch(subtype = FleetDataAPI::class))
object ScuttleRecoveryPatch {
    @JvmStatic
    @Before(target = MethodMatch(methodName = "scuttle", parameterCount = 1))
    fun beforeScuttle(context: BeforeContext) {
        if (!ETModSettings.RETURN_CHIPS_ON_SCUTTLE) return
        // Another mod may have called the scuttling off, or a subclass may be calling up to the original.
        if (context.isSkipOriginal || !context.isMostDerivedCall) return
        val fleet = (context.getSelf() as? FleetDataAPI)?.fleet ?: return
        if (!fleet.isPlayerFleet) return
        val member = context.getArg(0) as? FleetMemberAPI ?: return
        if (member.isFighterWing) return
        ScuttleRecovery.recover(member, fleet.cargo)
    }
}
