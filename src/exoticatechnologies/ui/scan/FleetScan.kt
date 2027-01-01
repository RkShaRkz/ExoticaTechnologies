package exoticatechnologies.ui.scan

import com.fs.starfarer.api.Global
import com.fs.starfarer.api.campaign.BaseCustomUIPanelPlugin
import com.fs.starfarer.api.campaign.InteractionDialogAPI
import com.fs.starfarer.api.fleet.FleetMemberAPI
import com.fs.starfarer.api.graphics.SpriteAPI
import com.fs.starfarer.api.impl.campaign.FleetInteractionDialogPluginImpl
import com.fs.starfarer.api.ui.Alignment
import com.fs.starfarer.api.ui.CustomPanelAPI
import com.fs.starfarer.api.ui.PositionAPI
import com.fs.starfarer.api.ui.UIComponentAPI
import com.fs.starfarer.api.ui.UIPanelAPI
import com.fs.starfarer.api.util.Misc
import exoticatechnologies.modifications.ShipModLoader
import exoticatechnologies.modifications.ShipModifications
import exoticatechnologies.modifications.exotics.ExoticData
import exoticatechnologies.modifications.upgrades.Upgrade
import exoticatechnologies.util.StringUtils
import exoticatechnologies.util.reflect.PatchReflection
import org.lazywizard.lazylib.opengl.ColorUtils
import org.lwjgl.opengl.GL11
import java.awt.Color
import java.lang.ref.WeakReference
import java.util.WeakHashMap
import kotlin.math.max

/**
 * The Exotica scan, drawn on the game's own ship views: a mark on every ship that carries Exotica technologies, and a
 * section in that ship's tooltip. It runs in the fleet encounter dialog, while a debris field or a derelict offers its
 * ships, and in the ship recovery popup.
 */
object FleetScan {
    /** What [member] carries, or `null` when that is nothing. */
    @JvmStatic
    fun modsOf(member: FleetMemberAPI): ShipModifications? {
        if (member.isFighterWing) return null
        val variant = member.variant ?: return null
        val mods = ShipModLoader.get(member, variant)?.takeIf { it.hasUpgrades() || it.hasExotics() }
        if (mods != null || !recoveryOnScreen()) return mods
        return wrecks[member]?.takeIf { it.hasUpgrades() || it.hasExotics() }
    }

    /**
     * What the ships of a debris field or derelict carry. The game builds those ships from salvage data, and they can
     * lose what the data knows. Read only while that recovery is on screen, so a recovered ship is never judged by it.
     */
    private val wrecks = WeakHashMap<FleetMemberAPI, ShipModifications?>()
    private var recoveryDialog: WeakReference<InteractionDialogAPI>? = null
    private var recoveryPopup: WeakReference<UIPanelAPI>? = null
    private var popupDialog: WeakReference<InteractionDialogAPI>? = null

    fun knowsWreck(member: FleetMemberAPI): Boolean = wrecks.containsKey(member)

    fun addWreck(member: FleetMemberAPI, mods: ShipModifications?) {
        wrecks[member] = mods
    }

    /** [dialog] offers the ships of a debris field or a derelict from now on. */
    fun beginRecovery(dialog: InteractionDialogAPI) {
        recoveryDialog = WeakReference(dialog)
    }

    fun endRecovery() {
        recoveryDialog = null
        wrecks.clear()
    }

    /** The ship recovery popup now on screen, or `null` once it is dismissed. It counts only while its dialog is open. */
    fun setRecoveryPopup(popup: UIPanelAPI?) {
        recoveryPopup = popup?.let { WeakReference(it) }
        popupDialog = if (popup == null) null else currentDialog()?.let { WeakReference(it) }
    }

    private fun currentDialog(): InteractionDialogAPI? = Global.getSector()?.campaignUI?.currentInteractionDialog

    private fun recoveryOnScreen(): Boolean = recoveryDialog?.get().let { it != null && it === currentDialog() }

    /** What the scan runs in right now, or `null` when it does not: the game uses its ship views on other screens too. */
    internal fun scene(): Any? {
        val dialog = currentDialog() ?: return null
        if (popupDialog?.get() === dialog) recoveryPopup?.get()?.let { return it }
        return dialog.takeIf { it.plugin is FleetInteractionDialogPluginImpl || recoveryOnScreen() }
    }

    @JvmStatic
    fun isActive(): Boolean = scene() != null

    /** Marks drawn since the game started, for in-game checks. */
    @JvmStatic
    var marksDrawn = 0L
        internal set

    private val sweepStarts = WeakHashMap<Any, Long>()

    /** How far the opening sweep over the ships has come: 0 to 1, and past 1 once it is over. Runs once per scene. */
    internal fun sweep(scene: Any): Float {
        val start = sweepStarts.getOrPut(scene) { System.nanoTime() }
        return (System.nanoTime() - start) / 1e9f / SWEEP_SECONDS
    }

    private const val SWEEP_SECONDS = 0.7f

    /**
     * Puts the marks on [grid], the game's grid of ship icons. They are a child of the grid, so they scroll, clip and
     * fade with it and are gone when the game rebuilds it.
     */
    @JvmStatic
    fun attachMarks(grid: UIPanelAPI) = attach(grid, GridMarks(grid))

    /** Puts the mark on [view], the game's large picture of the one ship [member]. */
    @JvmStatic
    fun attachMark(view: UIPanelAPI, member: FleetMemberAPI) = attach(view, SingleMark(view, member))

    private fun attach(view: UIPanelAPI, marks: ShipMarks) {
        view.addComponent(Global.getSettings().createCustom(1f, 1f, marks)).inBL(0f, 0f)
    }

    private const val SECTION_ICON = 24f
    private const val SECTION_ROW = 27f
    private const val SECTION_HEADING = 28f
    private const val SECTION_MAX = 12
    private const val SECTION_INSET = 5f

    /** Room kept free after a name for its level and the gap to the next column. */
    private const val SECTION_LEVEL = 34f

    /** The ship tooltip's section on what the ship carries: a heading, then icon, name and level in two columns. */
    @JvmStatic
    fun tooltipSection(mods: ShipModifications, width: Float): CustomPanelAPI {
        class Line(val icon: TechnologyIcon, val name: String, val level: String)

        val lines = mods.getExoticSet().map {
            Line(TechnologyIcon(it, null), it.getNameTranslation().toStringNoFormats(), "")
        } + mods.getUpgradeMap().keys.sortedByDescending { mods.getUpgrade(it) }.map {
            Line(TechnologyIcon(null, it), it.name, mods.getUpgrade(it).toString())
        }
        val shown = if (lines.size > SECTION_MAX) lines.take(SECTION_MAX - 1) else lines
        val cells = shown.size + if (shown.size < lines.size) 1 else 0
        val height = SECTION_HEADING + (cells + 1) / 2 * SECTION_ROW

        val panel = Global.getSettings().createCustom(width, height, null)
        val heading = panel.createUIElement(width, SECTION_HEADING, false)
        heading.addSectionHeading(StringUtils.getString("FleetScanner", "ShipTooltipHeader"), Alignment.MID, 0f)
        panel.addUIElement(heading).inTL(0f, 0f)

        // In line with the tooltip's own text, which starts 5 in from its edge.
        val column = (width - SECTION_INSET * 2f) / 2f
        for (i in 0 until cells) {
            val x = SECTION_INSET + i % 2 * column
            val y = SECTION_HEADING + i / 2 * SECTION_ROW
            val line = shown.getOrNull(i)
            val textX = if (line != null) SECTION_ICON else 0f
            // A tooltip element insets its text by 5, which is the gap to the icon.
            val cell = panel.createUIElement(column - textX, SECTION_ROW, false)
            if (line != null) {
                val icon = panel.createCustomPanel(SECTION_ICON, SECTION_ICON, line.icon)
                panel.addComponent(icon).inTL(x, y)
                // One line whatever the name's length: a second one would run into the row below. The icon carries the
                // colour, since some type colours are too dark to read as text.
                val name = cell.shortenString(line.name, column - textX - SECTION_LEVEL)
                cell.addPara("${name.replace("%", "%%")} %s", 4f, Misc.getHighlightColor(), line.level)
            } else {
                cell.addPara(
                    StringUtils.getTranslation("FleetScanner", "ShipTooltipMore").format("count", lines.size - shown.size).toStringNoFormats(),
                    Misc.getGrayColor(), 4f
                )
            }
            panel.addUIElement(cell).inTL(x + textX, y)
        }
        return panel
    }
}

/** A technology's icon and the place of the ship picture it goes on. */
private class Mark(val position: PositionAPI, val sprite: SpriteAPI)

/** Draws the marks over one ship view. Takes no input: the pictures under it keep their tooltips and clicks. */
private abstract class ShipMarks(view: UIPanelAPI, private val size: Float, private val inset: Float) : BaseCustomUIPanelPlugin() {
    private val viewRef = WeakReference(view)
    private var marks: List<Mark> = emptyList()
    private var age = REFRESH

    /** Where these marks first showed: a popup opening over them must not start their sweep again. */
    private var firstScene: WeakReference<Any>? = null

    protected abstract fun findMarks(view: UIPanelAPI): List<Mark>

    override fun advance(amount: Float) {
        age += amount
    }

    override fun render(alphaMult: Float) {
        val current = FleetScan.scene() ?: return
        val view = viewRef.get() ?: return
        if (age >= REFRESH) {
            age = 0f
            marks = findMarks(view)
        }
        if (marks.isEmpty()) return

        val left = view.position.x
        val width = view.position.width
        val scene = firstScene?.get() ?: current.also { firstScene = WeakReference(it) }
        val sweep = FleetScan.sweep(scene)
        val front = left + sweep * (width + TRAIL)

        for (mark in marks) {
            val p = mark.position
            val x = Math.round(p.x + p.width - size - inset).toFloat()
            val y = Math.round(p.y + inset).toFloat()
            val shown = if (sweep >= 1f) 1f else ((front - x) / FADE).coerceIn(0f, 1f)
            if (shown > 0f) {
                drawOutlined(mark.sprite, x, y, alphaMult * shown)
                FleetScan.marksDrawn++
            }
        }

        if (sweep < 1f) drawSweep(left, view.position.y, width, view.position.height, front, alphaMult)
    }

    protected fun markFor(member: FleetMemberAPI, position: PositionAPI): Mark? =
        FleetScan.modsOf(member)?.let { signature(it) }?.let { Mark(position, it) }

    /** The one technology that stands for the ship: an exotic when it has one, else its highest upgrade. */
    private fun signature(mods: ShipModifications): SpriteAPI? {
        val settings = Global.getSettings()
        val path = mods.getExoticSet().firstOrNull()?.let { settings.getSpriteName("exotics", it.exotic.icon) }
            ?: mods.getUpgradeMap().keys.maxByOrNull { mods.getUpgrade(it) }?.iconPath
            ?: return null
        return settings.getSprite(path)
    }

    /** The icon over a black outline of its own shape, the way the game marks pictures. */
    private fun drawOutlined(sprite: SpriteAPI, x: Float, y: Float, alpha: Float) {
        sprite.setSize(size, size)
        sprite.setNormalBlend()
        sprite.alphaMult = alpha
        sprite.color = Color.BLACK
        for (dx in -1..1) for (dy in -1..1) if (dx != 0 || dy != 0) sprite.render(x + dx, y + dy)
        sprite.color = Color.WHITE
        sprite.render(x, y)
    }

    /** A bright line crossing the grid with a fading trail behind it. */
    private fun drawSweep(left: Float, bottom: Float, width: Float, height: Float, front: Float, alpha: Float) {
        val color = Misc.getBasePlayerColor()
        val steps = 10
        val step = TRAIL / steps
        for (i in 0 until steps) {
            val from = max(left, front - (i + 1) * step)
            val to = (front - i * step).coerceAtMost(left + width)
            if (to > from) fill(from, bottom, to - from, height, color, alpha * 0.22f * (1f - i / steps.toFloat()))
        }
        if (front <= left + width) fill(front, bottom, 1f, height, color, alpha * 0.8f)
    }

    private companion object {
        const val TRAIL = 60f
        const val FADE = 24f

        /** Seconds between looks at the grid: the game fills it, and the fleet's modifications, after it is made. */
        const val REFRESH = 0.5f
    }
}

private class GridMarks(grid: UIPanelAPI) : ShipMarks(grid, 18f, 2f) {
    /** The ships that carry something, with their icons' places. The player's own ships get no marks. */
    override fun findMarks(view: UIPanelAPI): List<Mark> {
        val own = Global.getSector()?.playerFleet?.fleetData?.membersListCopy.orEmpty().map { it.id }.toSet()
        val members = PatchReflection.invoke("getMembers", view) as? List<*> ?: return emptyList()
        return members.filterIsInstance<FleetMemberAPI>().filter { it.id !in own }.mapNotNull { member ->
            val icon = PatchReflection.invoke("getButtonForMember", view, member) as? UIComponentAPI
            icon?.let { markFor(member, it.position) }
        }
    }
}

/** The picture is 400 across, so its mark is larger and keeps the distance to the edge that the ship's name has. */
private class SingleMark(view: UIPanelAPI, private val member: FleetMemberAPI) : ShipMarks(view, 40f, 10f) {
    override fun findMarks(view: UIPanelAPI): List<Mark> = listOfNotNull(markFor(member, view.position))
}

/** A technology's icon. An exotic's carries its type's overlay in the type's colour. */
internal class TechnologyIcon(exotic: ExoticData?, upgrade: Upgrade?) : BaseCustomUIPanelPlugin() {
    private val sprite: SpriteAPI? = Global.getSettings().let { settings ->
        val path = if (exotic != null) settings.getSpriteName("exotics", exotic.exotic.icon) else upgrade?.iconPath
        path?.let { settings.getSprite(it) }
    }
    private val overlay: SpriteAPI? = exotic?.type?.sprite?.let { Global.getSettings().getSprite(it) }
    private val overlayColor: Color? = exotic?.type?.colorOverlay?.let { Color(it.red, it.green, it.blue) }
    private var position: PositionAPI? = null

    override fun positionChanged(position: PositionAPI?) {
        this.position = position
    }

    override fun render(alphaMult: Float) {
        val p = position ?: return
        sprite?.draw(p.x, p.y, p.width, Color.WHITE, alphaMult)
        if (overlayColor != null) overlay?.draw(p.x, p.y, p.width, overlayColor, alphaMult)
    }

    /** Sprites are shared by path, so everything another user may have set is set again. */
    private fun SpriteAPI.draw(x: Float, y: Float, size: Float, tint: Color, alpha: Float) {
        setSize(size, size)
        setNormalBlend()
        color = tint
        alphaMult = alpha
        render(Math.round(x).toFloat(), Math.round(y).toFloat())
    }
}

/** A plain filled rectangle in screen coordinates. */
private fun fill(x: Float, y: Float, w: Float, h: Float, color: Color, alpha: Float) {
    GL11.glDisable(GL11.GL_TEXTURE_2D)
    GL11.glEnable(GL11.GL_BLEND)
    GL11.glBlendFunc(GL11.GL_SRC_ALPHA, GL11.GL_ONE_MINUS_SRC_ALPHA)
    ColorUtils.glColor(color, alpha, false)
    GL11.glRectf(x, y, x + w, y + h)
    GL11.glEnable(GL11.GL_TEXTURE_2D)
}
