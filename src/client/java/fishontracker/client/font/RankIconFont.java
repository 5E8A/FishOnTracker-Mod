package fishontracker.client.font;

import fishontracker.Fishontracker;
import fishontracker.client.config.TrackerConfig;
import net.minecraft.network.chat.FontDescription;
import net.minecraft.network.chat.Style;
import net.minecraft.resources.Identifier;
import net.minecraft.util.FormattedCharSequence;
import net.minecraft.util.FormattedCharSink;

import java.util.ArrayList;
import java.util.List;

public final class RankIconFont {
    private RankIconFont() {}

    private static final FontDescription FONT = new FontDescription.Resource(
        Identifier.fromNamespaceAndPath(Fishontracker.MOD_ID, "ranks"));

    // Custom-colour admiral tag (server draws strips + word).
    private static final char STRIP = '\uF210';
    private static final char ADMIRAL_WORD = '\uF209';
    // Our short replacement glyphs (in fishontracker:ranks font).
    private static final char TINT_BOX = '\uE930';
    private static final char ADMIRAL_A = '\uE931';
    private static final char BACK = '\uE932';
    private static final int DEFAULT_ADMIRAL_COLOR = 0xAD5AF6;

    // Rank tag codepoints used by FishOnMC (same set as FOE+ clean tags).
    private static boolean isRankChar(int cp) {
        return switch (cp) {
            case 0xF021, 0xF022, 0xF023, 0xF024, 0xF026, 0xF027, // owner, admin, manager, staff, designer, builder
                 0xF028, 0xF029, 0xF030, 0xF031, 0xF032,          // admiral, captain, mariner, sailor, angler
                 0xF066, 0xF088, 0xF218 -> true;                    // media, community manager, social media
            default -> false;
        };
    }

    private static boolean isStep(char c) {
        return c >= '\uEEE0' && c <= '\uEEEF';
    }

    /** Swaps the font for known rank glyph codepoints when short rank icons are enabled. */
    public static Style apply(Style style, int codepoint) {
        if (style == null || !TrackerConfig.INSTANCE.shortRankIcons) return style;
        if (!isRankChar(codepoint)) return style;
        return style.withFont(FONT);
    }

    /**
     * Rewrites the custom-colour admiral tag sequence (strips + steps + word) into a short
     * tintable icon. Normal single-codepoint ranks are handled by {@link #apply(Style, int)}.
     */
    public static FormattedCharSequence rewriteRankIcons(FormattedCharSequence seq) {
        if (seq == null || !TrackerConfig.INSTANCE.shortRankIcons) return seq;
        return sink -> {
            AdmiralBuffer buf = new AdmiralBuffer();
            boolean[] ok = {true};
            seq.accept((index, style, cp) -> {
                if (!ok[0]) return false;
                if (buf.active) {
                    if (cp == STRIP || (cp >= 0 && cp <= Character.MAX_VALUE && isStep((char) cp))) {
                        buf.add(index, style, cp);
                        return true;
                    }
                    if (cp == ADMIRAL_WORD) {
                        buf.setWordStyle(style);
                        ok[0] = buf.emitReplacement(sink);
                        buf.clear();
                        return ok[0];
                    }
                    ok[0] = buf.flush(sink);
                    buf.clear();
                    if (!ok[0]) return false;
                    return sink.accept(index, style, cp);
                }
                if (cp == STRIP) {
                    buf.active = true;
                    buf.add(index, style, cp);
                    return true;
                }
                return sink.accept(index, style, cp);
            });
            if (ok[0] && buf.active) {
                ok[0] = buf.flush(sink);
            }
            return ok[0];
        };
    }

    private static final class AdmiralBuffer {
        boolean active;
        private final List<int[]> entries = new ArrayList<>(); // [index, codepoint]
        private final List<Style> styles = new ArrayList<>();
        private Style wordStyle;

        void add(int index, Style style, int cp) {
            entries.add(new int[] {index, cp});
            styles.add(style);
            if (cp == STRIP && wordStyle == null) {
                // keep first strip style as color source
            }
        }

        void setWordStyle(Style style) {
            this.wordStyle = style;
        }

        void clear() {
            active = false;
            entries.clear();
            styles.clear();
            wordStyle = null;
        }

        boolean flush(FormattedCharSink sink) {
            for (int i = 0; i < entries.size(); i++) {
                int[] e = entries.get(i);
                if (!sink.accept(e[0], styles.get(i), e[1])) return false;
            }
            return true;
        }

        boolean emitReplacement(FormattedCharSink sink) {
            // Color comes from the first strip's style (server tints strips with admiral color).
            Style stripStyle = styles.isEmpty() ? Style.EMPTY : styles.get(0);
            int idx = entries.isEmpty() ? 0 : entries.get(0)[0];
            Style base = Style.EMPTY.withFont(FONT);

            Style boxStyle = stripStyle.getColor() != null ? base.withColor(stripStyle.getColor()) : base.withColor(DEFAULT_ADMIRAL_COLOR);
            if (!sink.accept(idx, boxStyle, TINT_BOX)) return false;
            if (!sink.accept(idx, base, BACK)) return false;
            return sink.accept(idx, base.withColor(0xFFFFFF), ADMIRAL_A);
        }
    }
}