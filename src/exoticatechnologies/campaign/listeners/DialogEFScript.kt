package exoticatechnologies.campaign.listeners

import com.fs.starfarer.api.EveryFrameScript
import com.fs.starfarer.api.campaign.BaseStoryPointActionDelegate
import com.fs.starfarer.api.ui.ButtonAPI
import com.fs.starfarer.api.ui.TooltipMakerAPI
import exoticatechnologies.util.reflect.PatchReflection
import lombok.extern.log4j.Log4j

/**
 * Closes the confirmation popup an [AutoClosingOptionDelegate] opened, one frame after it was created.
 *
 * The dialog's option panel builds the popup itself as a "Cancel"-buttoned confirmation; the delegate only
 * gets the tooltip it was rendered into, so the script finds that popup's Cancel button and dismisses it.
 */
@Log4j
class DialogEFScript : EveryFrameScript {
    companion object {
        var hack: TooltipMakerAPI? = null
            get() {
                val temp = field
                field = null
                return temp
            }
    }

    override fun isDone(): Boolean {
        return false
    }

    override fun runWhilePaused(): Boolean {
        return true
    }

    override fun advance(amount: Float) {
        hack?.let { story ->
            PatchReflection.invoke(
                "getListener",
                story.parent.getChildrenCopy2().filterIsInstance<ButtonAPI>().first { it.text == "Cancel" })
                ?.let { cancel ->
                    PatchReflection.invoke("dismiss", cancel, 1)
                }
            hack = null
        }
    }
}

//Thanks AtlanticAccent
open class AutoClosingOptionDelegate(val block: () -> Unit) :
    BaseStoryPointActionDelegate() {

    override fun getRequiredStoryPoints(): Int = 0

    override fun withSPInfo(): Boolean = false

    override fun createDescription(info: TooltipMakerAPI) {
        block()
        DialogEFScript.hack = info
    }

    override fun getLogText(): String =
        "Why are we still here? Just to suffer? Every night, I can feel my leg... And my arm... even my fingers... The body I've lost... the comrades I've lost... won't stop hurting... It's like they're all still there. You feel it, too, don't you? I'm gonna make them give back our past!"
}
