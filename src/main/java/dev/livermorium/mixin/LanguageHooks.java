package dev.livermorium.mixin;

import com.llamalad7.mixinextras.sugar.Local;
import net.minecraft.client.resources.language.ClientLanguage;
import net.minecraft.locale.Language;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyArg;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

@Mixin(ClientLanguage.class)
abstract class LanguageHooks {
    // Standalone Fabric Loader does not mount mod resources. Preserve resource pack overrides.
    @ModifyArg(method = "loadFrom", at = @At(value = "INVOKE",
        target = "Ljava/util/Map;copyOf(Ljava/util/Map;)Ljava/util/Map;"))
    private static Map<String, String> translations(Map<String, String> game,
            @Local(argsOnly = true) List<String> languages) {
        var defaults = new HashMap<String, String>();
        for (String code : languages) {
            if (!code.equals("en_us") && !code.equals("ru_ru")) continue;
            try (var input = ClientLanguage.class.getResourceAsStream("/assets/livermorium/lang/" + code + ".json")) {
                if (input != null) Language.loadFromJson(input, defaults::put);
            } catch (IOException error) {
                throw new UncheckedIOException(error);
            }
        }
        defaults.forEach(game::putIfAbsent);
        return game;
    }
}
