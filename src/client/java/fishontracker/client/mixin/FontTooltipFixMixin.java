package fishontracker.client.mixin;

import fishontracker.client.tooltip.TooltipFixContext;
import net.minecraft.client.gui.Font;
import net.minecraft.util.FormattedCharSequence;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Closes per-line state after each tooltip text line has prepared its glyphs.
 *
 * <p>In 1.21.11 tooltip lines are prepared one at a time through {@code Font.prepareText} inside
 * {@code GuiGraphics.renderTooltip}, rather than queued as separate text render states. Flushing at
 * the end of {@code prepareText} keeps each line's divider runs self-contained, so a bottom frame
 * bar left open at the end of a line is not closed by the first character of the next line.</p>
 */
@Mixin(Font.class)
public class FontTooltipFixMixin {

    @Inject(
        method = "prepareText(Lnet/minecraft/util/FormattedCharSequence;FFIZZI)Lnet/minecraft/client/gui/Font$PreparedText;",
        at = @At("RETURN"))
    private void fishontracker$endTooltipLine(FormattedCharSequence text, float x, float y,
                                              int color, boolean dropShadow, boolean includePadding,
                                              int maxWidth,
                                              CallbackInfoReturnable<Font.PreparedText> cir) {
        TooltipFixContext.endLine();
    }
}
