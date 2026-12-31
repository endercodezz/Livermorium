package dev.livermorium

import com.mojang.blaze3d.platform.InputConstants
import net.minecraft.client.KeyMapping
import net.minecraft.client.Minecraft
import net.minecraft.resources.Identifier

object Controls {
    private val category = KeyMapping.Category.register(Identifier.fromNamespaceAndPath("livermorium", "controls"))
    val settings = KeyMapping("key.livermorium.settings", InputConstants.KEY_F9, category)
    val toggle = KeyMapping("key.livermorium.toggle", InputConstants.KEY_F8, category)
    val monitor = KeyMapping("key.livermorium.monitor", InputConstants.KEY_F7, category)
    val zoom = KeyMapping("key.livermorium.zoom", InputConstants.KEY_C, category)

    /** The same factor as OptiFine. */
    const val ZOOM = 4f
    val zooming get() = zoom.isDown && Minecraft.getInstance().gui.screen() == null
}
