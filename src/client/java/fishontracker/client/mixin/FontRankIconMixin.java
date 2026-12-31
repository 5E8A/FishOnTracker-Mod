package fishontracker.client.mixin;

import fishontracker.client.font.RankIconFont;
import net.minecraft.client.gui.Font;
import net.minecraft.util.FormattedCharSequence;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

@Mixin(Font.class)
public class FontRankIconMixin {

    @ModifyVariable(
        method = "prepareText(Lnet/minecraft/util/FormattedCharSequence;FFIZZI)Lnet/minecraft/client/gui/Font$PreparedText;",
        at = @At("HEAD"),
        argsOnly = true,
        ordinal = 0)
    private FormattedCharSequence fishontracker$rewriteRankIcons(FormattedCharSequence text) {
        return RankIconFont.rewriteRankIcons(text);
    }
}