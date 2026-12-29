package dev.livermorium

import com.mojang.blaze3d.platform.InputConstants
import net.minecraft.client.KeyMapping
import net.minecraft.resources.Identifier

object Controls {
    private val category = KeyMapping.Category.register(Identifier.fromNamespaceAndPath("livermorium", "controls"))
    val settings = KeyMapping("key.livermorium.settings", InputConstants.KEY_F9, category)
    val toggle = KeyMapping("key.livermorium.toggle", InputConstants.KEY_F8, category)
}
