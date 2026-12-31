package fishontracker.client.mixin;

import fishontracker.client.config.TrackerConfig;
import fishontracker.client.scan.PetParser;
import fishontracker.client.util.TextUtil;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.ArrayList;
import java.util.List;

@Mixin(ItemStack.class)
public class ItemStackTooltipMixin {

    @Inject(method = "getTooltipLines", at = @At("RETURN"), cancellable = true)
    private void fishontracker$shortenTooltip(Item.TooltipContext context,
                                             Player player,
                                             net.minecraft.world.item.TooltipFlag flag,
                                             CallbackInfoReturnable<List<Component>> cir) {
        if (!TrackerConfig.INSTANCE.shorterArmorTooltips
                && !TrackerConfig.INSTANCE.shorterFishTooltips
                && !TrackerConfig.INSTANCE.shorterPetTooltips) return;

        ItemStack stack = (ItemStack) (Object) this;
        boolean isArmor = TrackerConfig.INSTANCE.shorterArmorTooltips && (stack.is(net.minecraft.world.item.Items.LEATHER_CHESTPLATE) || stack.is(net.minecraft.world.item.Items.LEATHER_LEGGINGS) || stack.is(net.minecraft.world.item.Items.LEATHER_BOOTS));
        boolean isFish = TrackerConfig.INSTANCE.shorterFishTooltips && (isFishItem(stack) || isFishByLore(stack));
        boolean isPet = TrackerConfig.INSTANCE.shorterPetTooltips && stack.is(net.minecraft.world.item.Items.PLAYER_HEAD) && (PetParser.isPet(stack) || isPetByLore(stack));
        if (!isArmor && !isFish && !isPet) return;

        List<Component> lines = cir.getReturnValue();
        if (lines == null || lines.isEmpty()) return;

        List<Component> filtered = new ArrayList<>(lines);

        // --- Armor ---
        if (isArmor) {
            int idx = -1;
            for (int i = 0; i < filtered.size(); i++) {
                String norm = TextUtil.normalizeFancyText(filtered.get(i).getString()).toLowerCase();
                if (norm.contains("right click to roll bonuses")) {
                    idx = i;
                    break;
                }
            }
            if (idx >= 0) {
                int start = idx;
                if (idx > 0) {
                    String prevStripped = stripPrivate(filtered.get(idx - 1).getString());
                    if (prevStripped.isEmpty()) {
                        start = idx - 1;
                    }
                }
                int end = idx;
                if (idx + 1 < filtered.size()) {
                    end = idx + 1;
                }
                filtered.subList(start, end + 1).clear();
            }
        }

        // --- Fish ---
        if (isFish) {
            filtered.removeIf(line -> {
                String stripped = stripPrivate(line.getString());
                if (stripped.isEmpty()) return false;
                String norm = TextUtil.normalizeFancyText(line.getString()).toLowerCase();
                return norm.contains("ecosystem");
            });

            for (int i = 0; i < filtered.size() - 1; i++) {
                String raw = filtered.get(i).getString();
                String stripped = stripPrivate(raw);
                if (isRarityStarGlyphLine(raw, stripped)) {
                    int removed = 0;
                    while (i + 1 < filtered.size() && removed < 2) {
                        String nextNorm = TextUtil.normalizeFancyText(filtered.get(i + 1).getString()).toLowerCase();
                        if (nextNorm.contains(":")) break;
                        // Stop at divider-like separator lines.
                        String nextStripped = stripPrivate(filtered.get(i + 1).getString());
                        if (nextStripped.isEmpty() && removed > 0) break;
                        filtered.remove(i + 1);
                        removed++;
                    }
                    break;
                }
            }

            // Combined rarity+variant lines like "Rare + albino" (not covered by star-line removal).
            filtered.removeIf(line -> {
                String norm = TextUtil.normalizeFancyText(line.getString()).toLowerCase();
                return isFishVariantRarityLine(norm);
            });
        }

        // --- Pet ---
        if (isPet) {
            for (int i = 0; i < filtered.size() - 1; i++) {
                String raw = filtered.get(i).getString();
                String stripped = stripPrivate(raw);
                boolean isRarityStarLine = isRarityStarGlyphLine(raw, stripped);
                if (isRarityStarLine) {
                    String nextStripped = stripPrivate(filtered.get(i + 1).getString());
                    if (!nextStripped.isEmpty()) {
                        filtered.remove(i + 1);
                    }
                    break;
                }
            }

            java.util.List<Integer> toRemove = new java.util.ArrayList<>();
            for (int i = 0; i < filtered.size(); i++) {
                String stripped = stripPrivate(filtered.get(i).getString());
                if (stripped.isEmpty()) continue;
                String norm = TextUtil.normalizeFancyText(filtered.get(i).getString()).toLowerCase();
                if ((norm.contains("equipped skin:") && norm.contains("default"))
                 || (norm.contains("equipped item:") && norm.contains("empty"))
                 || (norm.contains("trail item:") && norm.contains("empty"))) {
                    toRemove.add(i);
                    if (i > 0 && stripPrivate(filtered.get(i - 1).getString()).isEmpty()) {
                        toRemove.add(i - 1);
                    }
                    if (i + 1 < filtered.size() && stripPrivate(filtered.get(i + 1).getString()).isEmpty()) {
                        toRemove.add(i + 1);
                    }
                }
            }
            java.util.List<Integer> sorted = new java.util.ArrayList<>(toRemove);
            java.util.Collections.sort(sorted, java.util.Collections.reverseOrder());
            for (int i : sorted) {
                filtered.remove(i);
            }

            // Simplify stat lines: (+X/+X) -> (+X) when current == max.
            for (int i = 0; i < filtered.size(); i++) {
                Component simplified = simplifyPetStatLine(filtered.get(i));
                if (simplified != null) {
                    filtered.set(i, simplified);
                }
            }
        }

        if (!filtered.equals(lines)) {
            cir.setReturnValue(filtered);
        }
    }

    private static boolean isFishByLore(ItemStack stack) {
        net.minecraft.world.item.component.ItemLore lore = stack.get(net.minecraft.core.component.DataComponents.LORE);
        if (lore == null) return false;
        boolean hasEcosystem = false;
        boolean hasWeight = false;
        for (net.minecraft.network.chat.Component line : lore.lines()) {
            String norm = TextUtil.normalizeFancyText(line.getString()).toLowerCase();
            if (norm.contains("ecosystem:") || norm.contains("fish group:") || norm.contains("lifestyle:")) hasEcosystem = true;
            if (norm.contains("weight:") || norm.contains("length:")) hasWeight = true;
            if (hasEcosystem && hasWeight) return true;
        }
        return false;
    }

    private static boolean isPetByLore(ItemStack stack) {
        String name = stack.getHoverName().getString().toLowerCase();
        if (name.contains("pet") && !name.contains("amulet") && !name.contains("skin") && !name.contains("trail")) return true;
        net.minecraft.world.item.component.ItemLore lore = stack.get(net.minecraft.core.component.DataComponents.LORE);
        if (lore == null) return false;
        for (net.minecraft.network.chat.Component line : lore.lines()) {
            String norm = TextUtil.normalizeFancyText(line.getString()).toLowerCase();
            if (norm.contains("pet level")) return true;
        }
        return false;
    }

    private static Component simplifyPetStatLine(Component line) {
        if (!line.getString().contains("/")) return null;

        // Fast path: flat siblings (keeps original component objects/styles intact).
        List<Component> siblings = line.getSiblings();
        if (!siblings.isEmpty()) {
            List<Component> result = new ArrayList<>(siblings.size());
            boolean changed = false;
            boolean skipNext = false;
            for (int i = 0; i < siblings.size(); i++) {
                if (skipNext) { skipNext = false; continue; }
                Component s = siblings.get(i);
                String text = s.getString().trim();
                if (text.equals("/") && i > 0 && i + 1 < siblings.size()) {
                    String prevText = numericCore(siblings.get(i - 1).getString());
                    String nextText = numericCore(siblings.get(i + 1).getString());
                    if (!prevText.isEmpty() && prevText.equals(nextText)) {
                        skipNext = true;
                        changed = true;
                        continue;
                    }
                }
                result.add(s);
            }
            if (changed) {
                net.minecraft.network.chat.MutableComponent out = net.minecraft.network.chat.Component.empty();
                out.setStyle(line.getStyle());
                for (Component s : result) {
                    out.append(s);
                }
                return out;
            }
            // If no match in flat siblings, fall through to nested-chain handling.
        }

        // Nested-chain case (26.3+): flatten leaves (text + resolved style) and rebuild.
        List<Component> leaves = new ArrayList<>();
        collectLeaves(line, net.minecraft.network.chat.Style.EMPTY, leaves);
        if (leaves.size() < 4) return null;

        int slashIdx = -1;
        for (int i = 1; i < leaves.size() - 1; i++) {
            if (!leaves.get(i).getString().trim().equals("/")) continue;
            String prev = numericCore(leaves.get(i - 1).getString());
            String next = numericCore(leaves.get(i + 1).getString());
            if (!prev.isEmpty() && prev.equals(next)) {
                slashIdx = i;
                break;
            }
        }
        if (slashIdx == -1) return null;

        net.minecraft.network.chat.MutableComponent out =
            net.minecraft.network.chat.Component.empty().setStyle(line.getStyle());
        for (int i = 0; i < leaves.size(); i++) {
            if (i == slashIdx || i == slashIdx + 1) continue;
            out.append(net.minecraft.network.chat.Component.literal(leaves.get(i).getString())
                .setStyle(leaves.get(i).getStyle()));
        }
        return out;
    }

    private static void collectLeaves(Component c, net.minecraft.network.chat.Style parentStyle, List<Component> out) {
        net.minecraft.network.chat.Style own = c.getStyle();
        net.minecraft.network.chat.Style effective = own.applyTo(parentStyle);
        String t = ownText(c);
        if (!t.isEmpty()) {
            out.add(net.minecraft.network.chat.Component.literal(t).setStyle(effective));
        }
        for (Component s : c.getSiblings()) {
            collectLeaves(s, effective, out);
        }
    }

    private static String ownText(Component c) {
        if (c.getContents() instanceof net.minecraft.network.chat.contents.PlainTextContents p) {
            return p.text();
        }
        return "";
    }

    private static String numericCore(String s) {
        String t = s.trim();
        StringBuilder sb = new StringBuilder();
        int i = 0;
        if (i < t.length() && (t.charAt(i) == '+' || t.charAt(i) == '-')) { sb.append(t.charAt(i)); i++; }
        boolean sawDot = false;
        while (i < t.length()) {
            char ch = t.charAt(i);
            if (Character.isDigit(ch)) {
                sb.append(ch);
                i++;
                continue;
            }
            if (ch == '.' && !sawDot) {
                sawDot = true;
                sb.append(ch);
                i++;
                continue;
            }
            break;
        }
        return sb.toString();
    }

    private static boolean isRarityStarGlyphLine(String raw, String stripped) {
        // Pure rarity glyph line (PUA star icons). Do not match numeric/value lines like "1.5"
        // that may appear alongside PUA icons.
        return stripped.isEmpty()
            && raw.chars().anyMatch(c -> c >= 0xE000 && c <= 0xF8FF);
    }

    private static boolean isFishVariantRarityLine(String norm) {
        boolean hasRarity = norm.contains("common") || norm.contains("rare")
            || norm.contains("epic") || norm.contains("legendary")
            || norm.contains("mythic") || norm.contains("special")
            || norm.contains("normal");
        boolean hasKnownVariant = norm.contains("albino") || norm.contains("melanistic")
            || norm.contains("trophy") || norm.contains("fabled")
            || norm.contains("alternate") || norm.contains("spooky")
            || norm.contains("zombie") || norm.contains("frozen")
            || norm.contains("candy cane") || norm.contains("candycane")
            || norm.contains("gingerbread") || norm.contains("snowman")
            || norm.contains("festive") || norm.contains("ornament");

        // "Rare + albino" / "Common + frozen" / any "[rarity] + [variant]" combo.
        if (hasRarity && norm.contains("+")) return true;
        // Known variant keyword paired with rarity on the same line.
        if (hasKnownVariant && hasRarity) return true;
        // Known variant keyword in a "+" combo even if rarity word is unrecognized.
        if (hasKnownVariant && norm.contains("+")) return true;
        return false;
    }

    private static String stripPrivate(String s) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch >= 0xE000 && ch <= 0xF8FF) continue;
            if (ch >= 0xAC00 && ch <= 0xD7AF) continue;
            if (Character.isWhitespace(ch)) continue;
            sb.append(ch);
        }
        return sb.toString();
    }


    private static boolean isFishItem(ItemStack stack) {
        if (stack == null || stack.isEmpty()) return false;
        return stack.is(Items.COD)
            || stack.is(Items.WHITE_DYE)
            || stack.is(Items.BLACK_DYE)
            || stack.is(Items.GOLD_INGOT)
            || stack.is(Items.DRIED_KELP)
            || stack.is(Items.PRISMARINE_SHARD)
            || stack.is(Items.BONE)
            || stack.is(Items.ROTTEN_FLESH)
            || stack.is(Items.RED_DYE)
            || stack.is(Items.LIGHT_BLUE_DYE);
    }
}
