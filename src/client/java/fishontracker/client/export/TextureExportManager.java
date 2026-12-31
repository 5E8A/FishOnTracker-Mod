package fishontracker.client.export;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import fishontracker.Fishontracker;
import fishontracker.client.config.TrackerConfig;
import fishontracker.client.util.ChatUtil;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.resources.Resource;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.sounds.SoundEvents;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;

public class TextureExportManager {

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final DateTimeFormatter TS = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");

    private static final Path CONFIG_DIR = FabricLoader.getInstance().getConfigDir().resolve("fishontracker");
    private static final Path RULES_FILE = CONFIG_DIR.resolve("texture-export-rules.json");
    private static final Path EXPORT_DIR = CONFIG_DIR.resolve("texture-exports");

    private static final AtomicBoolean RUNNING = new AtomicBoolean(false);


    private static final class MatchedSource {
        final String ext;
        final String sourceFileName;
        final List<String> keys;
        final byte[] bytes;
        MatchedSource(String ext, String sourceFileName, List<String> keys, byte[] bytes) {
            this.ext = ext;
            this.sourceFileName = sourceFileName;
            this.keys = keys;
            this.bytes = bytes;
        }
    }

    private static final class ArmorBase {
        final ArmorGenerateRule rule;
        final String piece;
        final byte[] baseBytes;
        ArmorBase(ArmorGenerateRule rule, String piece, byte[] baseBytes) {
            this.rule = rule;
            this.piece = piece;
            this.baseBytes = baseBytes;
        }
    }
    public static void export() {
        Minecraft client = Minecraft.getInstance();
        if (client == null || client.player == null) return;

        try {
            if (!Files.exists(RULES_FILE)) {
                writeExampleRules();
            }

            Rules rules = loadRules(RULES_FILE);
            int merged = mergeMissingDefaults(rules);
            if (merged > 0) {
                ChatUtil.chat("\u00A7e\u26A0 Merged \u00A76" + merged + " \u00A7enew default texture rule" + (merged == 1 ? "" : "s") + " \u00A77(missing from your rules file).");
            }
            if (rules.rules.isEmpty() && rules.armorRules.isEmpty() && rules.headRules.isEmpty()) {
                ChatUtil.chat("\u00A7cNo rules in texture-export-rules.json. Add at least one rule.");
                return;
            }

            if (!RUNNING.compareAndSet(false, true)) {
                ChatUtil.chat("\u00A7eTexture export is already running...");
                return;
            }

            ResourceManager rm = client.getResourceManager();
            Map<Identifier, Resource> resources = rm.listResources("textures", id -> isImage(id.getPath()));

            List<Identifier> ids = new ArrayList<>(resources.keySet());
            ids.sort(Comparator.comparing(Identifier::toString));

            // Collect matched resources on the client thread (safe ResourceManager access),
            // then do heavy PNG decode/tint/ZIP work in background to avoid game freeze.
            List<MatchedSource> matched = new ArrayList<>();
            int preSkipped = 0;
            for (Identifier id : ids) {
                RuleMatch match = matchRule(id, rules.rules);
                if (match == null) continue;

                List<String> keys = buildKeys(match.rule, id);
                if (keys.isEmpty()) {
                    if (!match.rule.onlyMapped) preSkipped++;
                    continue;
                }

                try {
                    Resource res = resources.get(id);
                    byte[] bytes = readAll(res.open());
                    matched.add(new MatchedSource(extension(id.getPath()), stripExtension(lastSegment(id.getPath())), keys, bytes));
                } catch (Exception ex) {
                    Fishontracker.LOGGER.warn("Texture export: failed to read {}", id, ex);
                    preSkipped++;
                }
            }

            List<ArmorBase> armorBases = new ArrayList<>();
            for (ArmorGenerateRule ar : rules.armorRules) {
                for (Map.Entry<String, String> pieceEntry : ar.pieces.entrySet()) {
                    String piece = slugify(pieceEntry.getKey());
                    String baseName = pieceEntry.getValue();
                    if (baseName == null || baseName.isBlank()) continue;
                    String basePath = ar.sourcePath + "/" + stripExtension(baseName) + ".png";
                    String ns = ar.namespace == null ? "minecraft" : ar.namespace;
                    Identifier baseId = Identifier.fromNamespaceAndPath(ns, basePath);
                    try {
                        var opt = rm.getResource(baseId);
                        if (opt.isEmpty()) {
                            Fishontracker.LOGGER.warn("Armor export: base texture not found: {}", baseId);
                            continue;
                        }
                        armorBases.add(new ArmorBase(ar, piece, readAll(opt.get().open())));
                    } catch (Exception ex) {
                        Fishontracker.LOGGER.warn("Armor export: failed to read base {}", baseId, ex);
                    }
                }
            }

            final int preSkippedFinal = preSkipped;
            final int scannedCount = ids.size();
            ChatUtil.chat("\u00A77Exporting textures in background... \u00A78(" + matched.size() + " matched, " + scannedCount + " scanned)");

            CompletableFuture.runAsync(() -> {
                try {
                    Map<String, byte[]> files = new LinkedHashMap<>();
                    Set<String> usedKeys = new LinkedHashSet<>();
                    JsonArray manifestTextures = new JsonArray();
                    int mapped = 0;
                    int skipped = preSkippedFinal;
                    int duplicates = 0;

                    for (MatchedSource src : matched) {
                        String keyPrefix = src.keys.get(0).contains(":") ? src.keys.get(0).substring(0, src.keys.get(0).indexOf(':')) : "misc";
                        String baseZipPath = "textures/" + slugify(keyPrefix) + "/" + slugify(src.sourceFileName) + src.ext;
                        String zipPath = baseZipPath;
                        if (files.containsKey(zipPath)) {
                            zipPath = "textures/" + slugify(keyPrefix) + "/" + slugify(src.sourceFileName) + "_" + mapped + src.ext;
                        }

                        byte[] bytes = null;
                        for (String key0 : src.keys) {
                            String key = key0;
                            if (key == null || key.isBlank()) { skipped++; continue; }

                            String remapped = lookupRemap(rules.remap, key);
                            if (remapped != null && !remapped.isBlank()) key = normalizeKey(remapped);
                            if (!usedKeys.add(key)) { duplicates++; continue; }

                            if (bytes == null) {
                                bytes = normalizeImageBytes(src.bytes, src.ext);
                                if (!files.containsKey(zipPath)) files.put(zipPath, bytes);
                            }

                            JsonObject entry = new JsonObject();
                            entry.addProperty("key", key);
                            entry.addProperty("file", zipPath);
                            manifestTextures.add(entry);
                            mapped++;
                        }
                    }

                    // Player head entries (manifest-only, no PNG generation)
                    for (PlayerHeadRule hr : rules.headRules) {
                        for (PlayerHeadEntry he : hr.entries) {
                            String key = he.key;
                            if (key == null || key.isBlank()) { skipped++; continue; }
                            String remapped = lookupRemap(rules.remap, key);
                            if (remapped != null && !remapped.isBlank()) key = normalizeKey(remapped);
                            else key = normalizeKey(key);
                            if (!usedKeys.add(key)) { duplicates++; continue; }

                            JsonObject entry = new JsonObject();
                            entry.addProperty("key", key);
                            if (he.headHash != null && !he.headHash.isBlank()) entry.addProperty("headHash", he.headHash);
                            if (he.headUrl != null && !he.headUrl.isBlank()) entry.addProperty("headUrl", he.headUrl);
                            if (he.overlay != null) entry.addProperty("overlay", he.overlay.booleanValue());
                            manifestTextures.add(entry);
                            mapped++;
                        }
                    }

                    // Generated armor textures (tinted leather pieces)
                    for (ArmorBase ab : armorBases) {
                        try {
                            int[] res = generateArmorTexturesFromBase(ab, rules.remap, files, usedKeys, manifestTextures);
                            mapped += res[0];
                            duplicates += res[1];
                            skipped += res[2];
                        } catch (Exception ex) {
                            Fishontracker.LOGGER.error("Armor texture generation failed for rule {}", ab.rule.sourcePath, ex);
                            skipped++;
                        }
                    }

                    final int mappedFinal = mapped;
                    final int duplicatesFinal = duplicates;
                    final int skippedFinal = skipped;
                    if (mappedFinal == 0) {
                        client.execute(() -> {
                            ChatUtil.chat("\u00A7cNo textures matched/generated (mapped 0). Check \u00A77texture-export-rules.json\u00A7c.");
                            ChatUtil.chat("\u00A77Rules loaded: \u00A7f" + rules.rules.size() + "\u00A77 (+armor " + rules.armorRules.size() + "\u00A77), resources scanned: \u00A7f" + scannedCount);
                        });
                        return;
                    }

                    Files.createDirectories(EXPORT_DIR);
                    String outName = slugify(rules.outputName == null || rules.outputName.isBlank() ? "fishon-textures" : rules.outputName);
                    if (outName.isEmpty()) outName = "fishon-textures";
                    String fileName = outName + "-" + LocalDateTime.now().format(TS) + ".zip";
                    Path out = EXPORT_DIR.resolve(fileName);

                    JsonObject manifest = new JsonObject();
                    manifest.addProperty("format", "fishon-texture-pack");
                    manifest.addProperty("version", 1);
                    manifest.addProperty("generator", "FishOnTracker-Mod");
                    manifest.add("textures", manifestTextures);

                    writeZip(out, manifest, files);

                    client.execute(() -> {
                        if (TrackerConfig.INSTANCE.scanSounds) {
                            client.getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.EXPERIENCE_ORB_PICKUP, 1.0F));
                        }
                        ChatUtil.chat("\u00A72\u2714 Exported \u00A7a" + mappedFinal + " \u00A72textures \u00A77(" + duplicatesFinal + " duplicates, " + skippedFinal + " skipped)");
                        ChatUtil.chatOpenTextureExportsFolder(out.getParent());
                        ChatUtil.chatWebsite();
                    });
                } catch (Exception e) {
                    Fishontracker.LOGGER.error("Texture export failed", e);
                    client.execute(() -> ChatUtil.chat("\u00A7cTexture export failed: \u00A77" + e.getMessage()));
                } finally {
                    RUNNING.set(false);
                }
            });

        } catch (Exception e) {
            RUNNING.set(false);
            Fishontracker.LOGGER.error("Texture export failed", e);
            ChatUtil.chat("\u00A7cTexture export failed: \u00A77" + e.getMessage());
        }
    }

    // ---------------- Rules ----------------

    private static final class Rules {
        String outputName = "fishon-textures";
        final List<Rule> rules = new ArrayList<>();
        final List<ArmorGenerateRule> armorRules = new ArrayList<>();
        final List<PlayerHeadRule> headRules = new ArrayList<>();
        final Map<String, String> remap = new LinkedHashMap<>(); // final key -> final key
    }

    private static final class ArmorGenerateRule {
        final String namespace; // nullable
        final String sourcePath; // textures/item
        final Map<String, String> pieces; // pieceName -> base texture file name (no ext), e.g. chestplate->leather_chestplate
        final Map<String, Map<String, Integer>> colors; // climate -> (rarity -> rgb int)

        ArmorGenerateRule(String namespace, String sourcePath, Map<String, String> pieces, Map<String, Map<String, Integer>> colors) {
            this.namespace = namespace;
            this.sourcePath = sourcePath;
            this.pieces = pieces;
            this.colors = colors;
        }
    }

    private static final class PlayerHeadRule {
        final List<PlayerHeadEntry> entries = new ArrayList<>();
    }

    private static final class PlayerHeadEntry {
        final String key;
        final String headHash;
        final String headUrl;
        final Boolean overlay; // null = omit

        PlayerHeadEntry(String key, String headHash, String headUrl, Boolean overlay) {
            this.key = key;
            this.headHash = headHash;
            this.headUrl = headUrl;
            this.overlay = overlay;
        }
    }

    private static final class Rule {
        final String sourcePath;   // normalized resource path prefix, no leading slash, no trailing slash
        final String namespace;    // nullable = any
        final String keyTemplate;
        final Map<String, List<String>> map; // source name/path (no ext) -> replacement value(s) for {name} / full key
        final boolean onlyMapped;

        Rule(String namespace, String sourcePath, String keyTemplate, Map<String, List<String>> map, boolean onlyMapped) {
            this.namespace = namespace;
            this.sourcePath = sourcePath;
            this.keyTemplate = keyTemplate;
            this.map = map;
            this.onlyMapped = onlyMapped;
        }
    }

    private static final class RuleMatch {
        final Rule rule;

        RuleMatch(Rule rule) {
            this.rule = rule;
        }
    }

    private static Rules loadRules(Path path) throws IOException {
        String json = Files.readString(path, StandardCharsets.UTF_8);
        JsonObject root = JsonParser.parseString(json).getAsJsonObject();
        Rules rules = new Rules();
        if (root.has("outputName") && root.get("outputName").isJsonPrimitive()) {
            rules.outputName = root.get("outputName").getAsString();
        }
        if (root.has("remap") && root.get("remap").isJsonObject()) {
            JsonObject remap = root.getAsJsonObject("remap");
            for (String k : remap.keySet()) {
                if (remap.get(k).isJsonPrimitive()) {
                    rules.remap.put(k, remap.get(k).getAsString());
                }
            }
        }
        if (root.has("rules") && root.get("rules").isJsonArray()) {
            JsonArray arr = root.getAsJsonArray("rules");
            for (int i = 0; i < arr.size(); i++) {
                if (!arr.get(i).isJsonObject()) continue;
                JsonObject o = arr.get(i).getAsJsonObject();
                String type = optString(o, "type");
                if ("generate_armor".equalsIgnoreCase(type)) {
                    ArmorGenerateRule ar = parseArmorRule(o);
                    if (ar != null) rules.armorRules.add(ar);
                    continue;
                }
                if ("player_heads".equalsIgnoreCase(type) || "player_head".equalsIgnoreCase(type)) {
                    PlayerHeadRule hr = parsePlayerHeadRule(o);
                    if (hr != null && !hr.entries.isEmpty()) rules.headRules.add(hr);
                    continue;
                }
                String source = optString(o, "source");
                String key = optString(o, "key");
                if (source == null || key == null || source.isBlank() || key.isBlank()) continue;
                Map<String, List<String>> map = readStringOrArrayMap(o, "map");
                boolean onlyMapped = o.has("onlyMapped") && o.get("onlyMapped").isJsonPrimitive() && o.get("onlyMapped").getAsBoolean();
                Rule r = parseSource(source.trim(), key.trim(), map, onlyMapped);
                if (r != null) rules.rules.add(r);
            }
        }
        return rules;
    }

    /** Adds missing built-in default rules without overwriting user customizations. */
    private static int mergeMissingDefaults(Rules target) {
        Rules defaults;
        try {
            defaults = parseRulesObject(buildDefaultRulesJson());
        } catch (Exception e) {
            return 0; // defaults should always parse; never break user export
        }

        int added = 0;

        // Remap: only add missing keys.
        for (Map.Entry<String, String> e : defaults.remap.entrySet()) {
            if (!target.remap.containsKey(e.getKey())) {
                target.remap.put(e.getKey(), e.getValue());
                added++;
            }
        }

        // Map/path rules: add missing rules; for existing same rule, add missing map keys only.
        for (Rule dr : defaults.rules) {
            Rule existing = null;
            for (Rule tr : target.rules) {
                if (eq(norm(dr.namespace), norm(tr.namespace))
                        && eq(norm(dr.sourcePath), norm(tr.sourcePath))
                        && eq(norm(dr.keyTemplate), norm(tr.keyTemplate))) {
                    existing = tr;
                    break;
                }
            }
            if (existing == null) {
                target.rules.add(dr);
                added++;
            } else {
                for (Map.Entry<String, List<String>> me : dr.map.entrySet()) {
                    if (!existing.map.containsKey(me.getKey())) {
                        existing.map.put(me.getKey(), me.getValue());
                        added++;
                    }
                }
            }
        }

        // Armor generation rules: add only if no armor rule exists at all.
        if (target.armorRules.isEmpty() && !defaults.armorRules.isEmpty()) {
            target.armorRules.addAll(defaults.armorRules);
            added += defaults.armorRules.size();
        }

        // Player heads: merge by key (do not overwrite existing entries).
        Set<String> existingKeys = new HashSet<>();
        for (PlayerHeadRule hr : target.headRules) {
            for (PlayerHeadEntry e : hr.entries) {
                if (e.key != null) existingKeys.add(e.key);
            }
        }
        List<PlayerHeadEntry> missing = new ArrayList<>();
        for (PlayerHeadRule hr : defaults.headRules) {
            for (PlayerHeadEntry e : hr.entries) {
                if (e.key != null && !existingKeys.contains(e.key)) {
                    missing.add(e);
                    existingKeys.add(e.key);
                }
            }
        }
        if (!missing.isEmpty()) {
            PlayerHeadRule dest = target.headRules.isEmpty() ? null : target.headRules.get(0);
            if (dest == null) {
                dest = new PlayerHeadRule();
                target.headRules.add(dest);
            }
            dest.entries.addAll(missing);
            added += missing.size();
        }

        return added;
    }

    private static String norm(String s) {
        return s == null ? null : s.toLowerCase(Locale.ROOT);
    }

    private static boolean eq(String a, String b) {
        return a == null ? b == null : a.equals(b);
    }

    private static Rules parseRulesObject(JsonObject root) {
        Rules rules = new Rules();
        if (root.has("outputName") && root.get("outputName").isJsonPrimitive()) {
            rules.outputName = root.get("outputName").getAsString();
        }
        if (root.has("remap") && root.get("remap").isJsonObject()) {
            JsonObject remap = root.getAsJsonObject("remap");
            for (String k : remap.keySet()) {
                if (remap.get(k).isJsonPrimitive()) {
                    rules.remap.put(k, remap.get(k).getAsString());
                }
            }
        }
        if (root.has("rules") && root.get("rules").isJsonArray()) {
            JsonArray arr = root.getAsJsonArray("rules");
            for (int i = 0; i < arr.size(); i++) {
                if (!arr.get(i).isJsonObject()) continue;
                JsonObject o = arr.get(i).getAsJsonObject();
                String type = optString(o, "type");
                if ("generate_armor".equalsIgnoreCase(type)) {
                    ArmorGenerateRule ar = parseArmorRule(o);
                    if (ar != null) rules.armorRules.add(ar);
                    continue;
                }
                if ("player_heads".equalsIgnoreCase(type) || "player_head".equalsIgnoreCase(type)) {
                    PlayerHeadRule hr = parsePlayerHeadRule(o);
                    if (hr != null && !hr.entries.isEmpty()) rules.headRules.add(hr);
                    continue;
                }
                String source = optString(o, "source");
                String key = optString(o, "key");
                if (source == null || key == null || source.isBlank() || key.isBlank()) continue;
                Map<String, List<String>> map = readStringOrArrayMap(o, "map");
                boolean onlyMapped = o.has("onlyMapped") && o.get("onlyMapped").isJsonPrimitive() && o.get("onlyMapped").getAsBoolean();
                Rule r = parseSource(source.trim(), key.trim(), map, onlyMapped);
                if (r != null) rules.rules.add(r);
            }
        }
        return rules;
    }

    private static ArmorGenerateRule parseArmorRule(JsonObject o) {
        String source = optString(o, "source");
        if (source == null || source.isBlank()) source = "assets/minecraft/textures/item";
        String s = source.replace('\\', '/').trim();
        while (s.startsWith("/")) s = s.substring(1);
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);

        String namespace = null;
        String path;
        if (s.startsWith("assets/")) {
            String rest = s.substring("assets/".length());
            int slash = rest.indexOf('/');
            if (slash <= 0) return null;
            namespace = rest.substring(0, slash);
            path = rest.substring(slash + 1);
        } else if (s.contains(":")) {
            int idx = s.indexOf(':');
            namespace = s.substring(0, idx);
            path = s.substring(idx + 1);
            while (path.startsWith("/")) path = path.substring(1);
        } else {
            path = s;
        }
        if (path == null || path.isBlank()) return null;

        Map<String, String> pieces = new LinkedHashMap<>();
        if (o.has("pieces") && o.get("pieces").isJsonObject()) {
            JsonObject p = o.getAsJsonObject("pieces");
            for (String k : p.keySet()) {
                if (p.get(k).isJsonPrimitive()) pieces.put(k.toLowerCase(Locale.ROOT), p.get(k).getAsString());
            }
        }
        if (pieces.isEmpty()) {
            pieces.put("chestplate", "leather_chestplate");
            pieces.put("leggings", "leather_leggings");
            pieces.put("boots", "leather_boots");
        }

        Map<String, Map<String, Integer>> colors = new LinkedHashMap<>();
        if (o.has("colors") && o.get("colors").isJsonObject()) {
            JsonObject climates = o.getAsJsonObject("colors");
            for (String climate : climates.keySet()) {
                if (!climates.get(climate).isJsonObject()) continue;
                JsonObject rarities = climates.getAsJsonObject(climate);
                Map<String, Integer> byRarity = new LinkedHashMap<>();
                for (String rarity : rarities.keySet()) {
                    Integer rgb = parseColor(rarities.get(rarity));
                    if (rgb != null) byRarity.put(rarity.toLowerCase(Locale.ROOT), rgb);
                }
                if (!byRarity.isEmpty()) colors.put(climate.toLowerCase(Locale.ROOT), byRarity);
            }
        }
        if (colors.isEmpty()) return null;
        return new ArmorGenerateRule(namespace, path, pieces, colors);
    }

    private static PlayerHeadRule parsePlayerHeadRule(JsonObject o) {
        PlayerHeadRule rule = new PlayerHeadRule();

        // Canonical: textures/entries: [ { key, headHash/headUrl, overlay } ]
        JsonArray arr = null;
        if (o.has("textures") && o.get("textures").isJsonArray()) arr = o.getAsJsonArray("textures");
        else if (o.has("entries") && o.get("entries").isJsonArray()) arr = o.getAsJsonArray("entries");
        if (arr != null) {
            for (int i = 0; i < arr.size(); i++) {
                if (!arr.get(i).isJsonObject()) continue;
                JsonObject e = arr.get(i).getAsJsonObject();
                String key = optString(e, "key");
                String hash = firstNonBlank(optString(e, "headHash"), optString(e, "textureHash"), optString(e, "hash"));
                String url = firstNonBlank(optString(e, "headUrl"), optString(e, "textureUrl"), optString(e, "url"));
                Boolean overlay = e.has("overlay") && e.get("overlay").isJsonPrimitive() ? e.get("overlay").getAsBoolean() : null;
                addHeadEntry(rule, key, hash, url, overlay);
            }
        }

        // Also support: entries/map as object.
        // - { "db:key": "hash" } or { "db:key": { "headHash": "...", "overlay": true } }
        // - { "hash": "db:key" } (hash->key shorthand)
        JsonObject mapObj = null;
        if (o.has("textures") && o.get("textures").isJsonObject()) mapObj = o.getAsJsonObject("textures");
        else if (o.has("entries") && o.get("entries").isJsonObject()) mapObj = o.getAsJsonObject("entries");
        else if (o.has("map") && o.get("map").isJsonObject()) mapObj = o.getAsJsonObject("map");
        if (mapObj != null) {
            for (String k : mapObj.keySet()) {
                com.google.gson.JsonElement v = mapObj.get(k);
                if (v.isJsonPrimitive()) {
                    String vs = v.getAsString();
                    if (looksLikeKey(k) && !looksLikeKey(vs)) {
                        addHeadEntry(rule, k, looksLikeHash(vs) ? vs : null, looksLikeUrl(vs) ? vs : null, null);
                    } else if (!looksLikeKey(k) && looksLikeKey(vs)) {
                        addHeadEntry(rule, vs, looksLikeHash(k) ? k : null, looksLikeUrl(k) ? k : null, null);
                    } else if (looksLikeKey(k)) {
                        addHeadEntry(rule, k, looksLikeHash(vs) ? vs : null, looksLikeUrl(vs) ? vs : null, null);
                    } else {
                        addHeadEntry(rule, vs, looksLikeHash(k) ? k : null, looksLikeUrl(k) ? k : null, null);
                    }
                } else if (v.isJsonObject()) {
                    JsonObject e = v.getAsJsonObject();
                    String key = looksLikeKey(k) ? k : optString(e, "key");
                    String hash = firstNonBlank(optString(e, "headHash"), optString(e, "textureHash"), optString(e, "hash"));
                    String url = firstNonBlank(optString(e, "headUrl"), optString(e, "textureUrl"), optString(e, "url"));
                    Boolean overlay = e.has("overlay") && e.get("overlay").isJsonPrimitive() ? e.get("overlay").getAsBoolean() : null;
                    // If key wasn't the map key but the map key looks like hash, use it.
                    if ((hash == null || hash.isBlank()) && !looksLikeKey(k) && looksLikeHash(k)) hash = k;
                    addHeadEntry(rule, key, hash, url, overlay);
                }
            }
        }

        return rule;
    }

    private static void addHeadEntry(PlayerHeadRule rule, String key, String hash, String url, Boolean overlay) {
        if (key == null || key.isBlank()) return;
        String h = cleanHash(hash);
        String u = cleanUrl(url);
        if ((h == null || h.isBlank()) && (u == null || u.isBlank())) return;
        rule.entries.add(new PlayerHeadEntry(key.trim(), h, u, overlay));
    }

    private static String cleanHash(String hash) {
        if (hash == null) return null;
        String s = hash.trim();
        if (s.isEmpty()) return null;
        // Allow full URL pasted into hash field
        int slash = s.lastIndexOf('/');
        if (slash >= 0 && slash < s.length() - 1 && s.contains("textures.minecraft.net")) {
            s = s.substring(slash + 1);
        }
        // basic sanity: hex-ish hash
        if (!s.matches("[a-zA-Z0-9_-]{16,128}")) return s; // still return; maybe valid
        return s;
    }

    private static String cleanUrl(String url) {
        if (url == null) return null;
        String s = url.trim();
        if (s.isEmpty()) return null;
        return s;
    }

    private static String firstNonBlank(String... vals) {
        if (vals == null) return null;
        for (String v : vals) {
            if (v != null && !v.isBlank()) return v;
        }
        return null;
    }

    private static boolean looksLikeKey(String s) {
        if (s == null) return false;
        String v = s.trim().toLowerCase(Locale.ROOT);
        return v.startsWith("db:") || v.startsWith("pet:") || v.startsWith("rod:") || v.startsWith("armor:") || v.startsWith("supercharge:") || v.contains(":");
    }

    private static boolean looksLikeHash(String s) {
        if (s == null) return false;
        String v = s.trim();
        if (v.contains("textures.minecraft.net/")) return true;
        return v.matches("[a-fA-F0-9]{32,128}");
    }

    private static boolean looksLikeUrl(String s) {
        if (s == null) return false;
        String v = s.trim().toLowerCase(Locale.ROOT);
        return v.startsWith("http://") || v.startsWith("https://");
    }

    private static Integer parseColor(com.google.gson.JsonElement el) {
        if (el == null || !el.isJsonPrimitive()) return null;
        try {
            if (el.getAsJsonPrimitive().isNumber()) {
                return el.getAsInt() & 0xFFFFFF;
            }
            String s = el.getAsString().trim();
            if (s.startsWith("#")) s = s.substring(1);
            if (s.startsWith("0x") || s.startsWith("0X")) s = s.substring(2);
            if (s.length() == 6) return Integer.parseInt(s, 16) & 0xFFFFFF;
            if (s.length() == 8) return Integer.parseInt(s.substring(s.length() - 6), 16) & 0xFFFFFF; // ARGB
        } catch (Exception ignored) {}
        return null;
    }

    private static Map<String, List<String>> readStringOrArrayMap(JsonObject o, String key) {
        Map<String, List<String>> out = new LinkedHashMap<>();
        if (!o.has(key) || !o.get(key).isJsonObject()) return out;
        JsonObject m = o.getAsJsonObject(key);
        for (String k : m.keySet()) {
            if (m.get(k).isJsonPrimitive()) {
                out.put(k, List.of(m.get(k).getAsString()));
            } else if (m.get(k).isJsonArray()) {
                JsonArray arr = m.getAsJsonArray(k);
                List<String> vals = new ArrayList<>();
                for (int i = 0; i < arr.size(); i++) {
                    if (arr.get(i).isJsonPrimitive()) vals.add(arr.get(i).getAsString());
                }
                if (!vals.isEmpty()) out.put(k, vals);
            }
        }
        return out;
    }

    private static Rule parseSource(String source, String keyTemplate, Map<String, List<String>> map, boolean onlyMapped) {
        String s = source.replace('\\', '/').trim();
        while (s.startsWith("/")) s = s.substring(1);
        while (s.endsWith("/")) s = s.substring(0, s.length() - 1);

        String namespace = null;
        String path;
        if (s.startsWith("assets/")) {
            String rest = s.substring("assets/".length());
            int slash = rest.indexOf('/');
            if (slash <= 0) return null;
            namespace = rest.substring(0, slash);
            path = rest.substring(slash + 1);
        } else if (s.contains(":")) {
            int idx = s.indexOf(':');
            namespace = s.substring(0, idx);
            path = s.substring(idx + 1);
            while (path.startsWith("/")) path = path.substring(1);
        } else {
            // treat as path prefix in any namespace
            path = s;
        }

        if (path == null || path.isBlank()) return null;
        while (path.endsWith("/")) path = path.substring(0, path.length() - 1);
        return new Rule(namespace, path, keyTemplate, map, onlyMapped);
    }

    private static RuleMatch matchRule(Identifier id, List<Rule> rules) {
        String path = id.getPath();
        RuleMatch best = null;
        for (Rule rule : rules) {
            if (rule.namespace != null && !rule.namespace.equals(id.getNamespace())) continue;
            if (path.equals(rule.sourcePath) || path.startsWith(rule.sourcePath + "/")) {
                if (best == null || rule.sourcePath.length() > best.rule.sourcePath.length()) {
                    best = new RuleMatch(rule);
                }
            }
        }
        return best;
    }

    private static List<String> buildKeys(Rule rule, Identifier id) {
        String template = rule.keyTemplate;
        String sourcePath = rule.sourcePath;
        String fullPath = id.getPath();
        String rel = fullPath;
        if (fullPath.startsWith(sourcePath)) {
            rel = fullPath.substring(sourcePath.length());
            if (rel.startsWith("/")) rel = rel.substring(1);
        }
        rel = stripExtension(rel);
        String rawName = rel;
        int slash = rawName.lastIndexOf('/');
        String parent = "";
        if (slash >= 0) {
            parent = rawName.substring(0, slash);
            rawName = rawName.substring(slash + 1);
        }

        List<String> mappedValues = lookupMap(rule.map, rel);
        if (mappedValues == null) mappedValues = lookupMap(rule.map, rawName);

        if ((mappedValues == null || mappedValues.isEmpty()) && rule.onlyMapped) {
            return List.of(); // skip non-mapped files
        }

        List<String> values = (mappedValues == null || mappedValues.isEmpty()) ? List.of(rawName) : mappedValues;
        List<String> out = new ArrayList<>();
        for (String mapped : values) {
            if (mapped == null || mapped.isBlank()) continue;
            boolean mappedFullKey = mapped.contains(":");
            String nameValue = mapped;

            // If mapping value is already a full canonical key, use it directly.
            String key;
            if (mappedFullKey && looksLikeFullKey(mapped)) {
                key = mapped;
            } else {
                key = template;
                key = key.replace("{key}", mapped);
                key = key.replace("{name}", mappedFullKey ? slugify(lastKeySegment(mapped)) : slugify(nameValue));
                key = key.replace("{parent}", slugify(lastSegment(parent)));
                key = key.replace("{path}", slugifyPath(rel));

                if (mappedFullKey && ("{name}".equals(template) || "{key}".equals(template))) {
                    key = mapped;
                }
            }

            key = normalizeKey(key);
            if (!key.isBlank()) out.add(key);
        }
        return out;
    }

    private static List<String> lookupMap(Map<String, List<String>> map, String key) {
        if (map == null || map.isEmpty() || key == null) return null;
        if (map.containsKey(key)) return map.get(key);
        String lower = key.toLowerCase(Locale.ROOT);
        for (Map.Entry<String, List<String>> e : map.entrySet()) {
            if (e.getKey() != null && e.getKey().toLowerCase(Locale.ROOT).equals(lower)) return e.getValue();
        }
        return null;
    }

    private static String lookupRemap(Map<String, String> map, String key) {
        if (map == null || map.isEmpty() || key == null) return null;
        if (map.containsKey(key)) return map.get(key);
        String lower = key.toLowerCase(Locale.ROOT);
        for (Map.Entry<String, String> e : map.entrySet()) {
            if (e.getKey() != null && e.getKey().toLowerCase(Locale.ROOT).equals(lower)) return e.getValue();
        }
        return null;
    }

    private static String lastKeySegment(String key) {
        if (key == null || key.isEmpty()) return "";
        int idx = key.lastIndexOf(':');
        return idx >= 0 ? key.substring(idx + 1) : key;
    }

    private static boolean looksLikeFullKey(String value) {
        if (value == null) return false;
        String v = value.toLowerCase(Locale.ROOT);
        return v.startsWith("db:") || v.startsWith("pet:") || v.startsWith("rod:") || v.startsWith("armor:") || v.startsWith("supercharge:");
    }

    // ---------------- Helpers ----------------

    private static boolean isImage(String path) {
        String p = path.toLowerCase(Locale.ROOT);
        return p.endsWith(".png") || p.endsWith(".jpg") || p.endsWith(".jpeg") || p.endsWith(".webp") || p.endsWith(".gif");
    }

    private static String extension(String path) {
        String p = path.toLowerCase(Locale.ROOT);
        if (p.endsWith(".jpeg")) return ".jpeg";
        if (p.endsWith(".png")) return ".png";
        if (p.endsWith(".jpg")) return ".jpg";
        if (p.endsWith(".webp")) return ".webp";
        if (p.endsWith(".gif")) return ".gif";
        return ".png";
    }

    private static String stripExtension(String path) {
        int dot = path.lastIndexOf('.');
        int slash = path.lastIndexOf('/');
        if (dot > slash) return path.substring(0, dot);
        return path;
    }

    private static String lastSegment(String path) {
        if (path == null || path.isEmpty()) return "";
        int slash = path.lastIndexOf('/');
        return slash >= 0 ? path.substring(slash + 1) : path;
    }

    private static String optString(JsonObject o, String key) {
        return o.has(key) && o.get(key).isJsonPrimitive() ? o.get(key).getAsString() : null;
    }

    private static byte[] readAll(InputStream in) throws IOException {
        try (in; ByteArrayOutputStream bos = new ByteArrayOutputStream()) {
            in.transferTo(bos);
            return bos.toByteArray();
        }
    }

    /**
     * For animated vertical spritesheets (height > width), keep only the top square frame (first frame).
     */
    private static byte[] normalizeImageBytes(byte[] bytes, String ext) {
        if (bytes == null || bytes.length == 0) return bytes;
        String e = ext == null ? "" : ext.toLowerCase(Locale.ROOT);
        if (!e.equals(".png")) return bytes;
        // Fast path: skip expensive ImageIO decode for normal (non-animated) PNGs.
        if (!isAnimatedPng(bytes)) return bytes;
        try {
            BufferedImage img = ImageIO.read(new ByteArrayInputStream(bytes));
            if (img == null) return bytes;
            int w = img.getWidth();
            int h = img.getHeight();
            if (w <= 0 || h <= w) return bytes; // already a single frame/square
            int frame = Math.min(w, h); // topmost width x width area
            BufferedImage first = img.getSubimage(0, 0, frame, frame);
            ByteArrayOutputStream bos = new ByteArrayOutputStream();
            ImageIO.write(first, "png", bos);
            return bos.toByteArray();
        } catch (Throwable t) {
            return bytes;
        }
    }

    /** Cheap PNG header check: vertical animation strip (height is multiple of width). */
    private static boolean isAnimatedPng(byte[] bytes) {
        if (bytes == null || bytes.length < 24) return false;
        // PNG signature
        if ((bytes[0] & 0xFF) != 137 || bytes[1] != 0x50 || bytes[2] != 0x4E || bytes[3] != 0x47
                || bytes[4] != 0x0D || bytes[5] != 0x0A || bytes[6] != 0x1A || bytes[7] != 0x0A) {
            return false;
        }
        int w = ((bytes[16] & 0xFF) << 24) | ((bytes[17] & 0xFF) << 16) | ((bytes[18] & 0xFF) << 8) | (bytes[19] & 0xFF);
        int h = ((bytes[20] & 0xFF) << 24) | ((bytes[21] & 0xFF) << 16) | ((bytes[22] & 0xFF) << 8) | (bytes[23] & 0xFF);
        return w > 0 && h > w && (h % w) == 0;
    }

    private static void writeZip(Path out, JsonObject manifest, Map<String, byte[]> files) throws IOException {
        try (OutputStream os = Files.newOutputStream(out); ZipOutputStream zip = new ZipOutputStream(os)) {
            ZipEntry manifestEntry = new ZipEntry("manifest.json");
            zip.putNextEntry(manifestEntry);
            zip.write(GSON.toJson(manifest).getBytes(StandardCharsets.UTF_8));
            zip.closeEntry();

            for (Map.Entry<String, byte[]> e : files.entrySet()) {
                ZipEntry entry = new ZipEntry(e.getKey());
                zip.putNextEntry(entry);
                zip.write(e.getValue());
                zip.closeEntry();
            }
        }
    }

    private static int[] generateArmorTexturesFromBase(ArmorBase ab, Map<String, String> remap,
                                               Map<String, byte[]> files, Set<String> usedKeys, JsonArray manifestTextures) throws IOException {
        int mapped = 0;
        int duplicates = 0;
        int skipped = 0;

        BufferedImage baseImg = ImageIO.read(new ByteArrayInputStream(ab.baseBytes));
        if (baseImg == null) {
            Fishontracker.LOGGER.warn("Armor export: could not read base texture for piece {}", ab.piece);
            return new int[] { 0, 0, 1 };
        }

        for (Map.Entry<String, Map<String, Integer>> climateEntry : ab.rule.colors.entrySet()) {
            String climate = slugify(climateEntry.getKey());
            for (Map.Entry<String, Integer> rarityEntry : climateEntry.getValue().entrySet()) {
                String rarity = slugify(rarityEntry.getKey());
                int rgb = rarityEntry.getValue() & 0xFFFFFF;
                String key = "armor:" + climate + ":" + ab.piece + ":" + rarity;

                String remapped = lookupRemap(remap, key);
                if (remapped != null && !remapped.isBlank()) key = normalizeKey(remapped);

                if (!usedKeys.add(key)) {
                    duplicates++;
                    continue;
                }

                BufferedImage tinted = tintLeather(baseImg, rgb);
                ByteArrayOutputStream bos = new ByteArrayOutputStream();
                ImageIO.write(tinted, "png", bos);
                byte[] bytes = bos.toByteArray();

                String zipPath = "textures/armor/" + climate + "_" + ab.piece + "_" + rarity + ".png";
                if (!files.containsKey(zipPath)) {
                    files.put(zipPath, bytes);
                }

                JsonObject entry = new JsonObject();
                entry.addProperty("key", key);
                entry.addProperty("file", zipPath);
                manifestTextures.add(entry);
                mapped++;
            }
        }

        return new int[] { mapped, duplicates, skipped };
    }

    private static BufferedImage tintLeather(BufferedImage base, int dyeRgb) {
        int dr = (dyeRgb >> 16) & 0xFF;
        int dg = (dyeRgb >> 8) & 0xFF;
        int db = dyeRgb & 0xFF;
        BufferedImage out = new BufferedImage(base.getWidth(), base.getHeight(), BufferedImage.TYPE_INT_ARGB);
        for (int y = 0; y < base.getHeight(); y++) {
            for (int x = 0; x < base.getWidth(); x++) {
                int argb = base.getRGB(x, y);
                int a = (argb >>> 24) & 0xFF;
                if (a == 0) {
                    out.setRGB(x, y, 0);
                    continue;
                }
                int r = (argb >> 16) & 0xFF;
                int g = (argb >> 8) & 0xFF;
                int b = argb & 0xFF;
                int nr = (r * dr) / 255;
                int ng = (g * dg) / 255;
                int nb = (b * db) / 255;
                int outArgb = (a << 24) | (nr << 16) | (ng << 8) | nb;
                out.setRGB(x, y, outArgb);
            }
        }
        return out;
    }

    /**
     * Slugify per spec: lowercase, remove apostrophes/backticks, non a-z0-9 -> _, collapse/trim _.
     */
    private static String slugify(String input) {
        if (input == null) return "";
        String s = input.toLowerCase(Locale.ROOT);
        s = s.replace("'", "").replace("’", "").replace("`", "");
        StringBuilder sb = new StringBuilder(s.length());
        boolean lastUnderscore = false;
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= '0' && c <= '9');
            if (ok) {
                sb.append(c);
                lastUnderscore = false;
            } else {
                if (!lastUnderscore && sb.length() > 0) {
                    sb.append('_');
                    lastUnderscore = true;
                }
            }
        }
        // trim trailing underscore
        int len = sb.length();
        if (len > 0 && sb.charAt(len - 1) == '_') sb.setLength(len - 1);
        return sb.toString();
    }

    private static String slugifyPath(String relPath) {
        if (relPath == null || relPath.isEmpty()) return "";
        String[] parts = relPath.replace('\\', '/').split("/");
        List<String> out = new ArrayList<>();
        for (String p : parts) {
            String s = slugify(p);
            if (!s.isEmpty()) out.add(s);
        }
        return String.join("_", out);
    }

    private static String normalizeKey(String key) {
        if (key == null) return "";
        String s = key.toLowerCase(Locale.ROOT).replace('\\', '/').trim();
        // Allow ':' as namespace separator and '_'/'-' as normal slug chars; everything else per segment gets slugged.
        String[] parts = s.split(":");
        List<String> out = new ArrayList<>();
        for (String part : parts) {
            String[] segs = part.split("/");
            List<String> segOut = new ArrayList<>();
            for (String seg : segs) {
                String slug = slugify(seg);
                if (!slug.isEmpty()) segOut.add(slug);
            }
            if (!segOut.isEmpty()) out.add(String.join("_", segOut));
        }
        return String.join(":", out);
    }

    private static JsonObject buildDefaultRulesJson() {
        JsonObject root = new JsonObject();
        root.addProperty("format", "fishon-texture-export-rules");
        root.addProperty("version", 1);
        root.addProperty("outputName", "fishon-textures");
        root.addProperty("_comment", "Edit rules for your server pack. source = folder in pack, key = texture key template ({name},{path},{parent},{key}). Use 'map' for exact filename->name/key mapping and optional global 'remap' for final key->key.");
        JsonArray rules = new JsonArray();

        JsonObject boxes = new JsonObject();
        boxes.addProperty("source", "assets/minecraft/textures/item/customitems/boxes");
        boxes.addProperty("key", "db:{name}");
        boxes.addProperty("onlyMapped", true);
        JsonObject boxesMap = new JsonObject();
        boxesMap.add("advanced_box", jsonArray(
            "advanced_bait_package_common",
            "advanced_bait_package_rare",
            "advanced_bait_package_epic",
            "advanced_bait_package_legendary",
            "advanced_bait_package_mythical"
        ));
        boxesMap.add("standard_box", jsonArray(
            "standard_bait_package_common",
            "standard_bait_package_rare",
            "standard_bait_package_epic"
        ));
        boxes.add("map", boxesMap);
        rules.add(boxes);

        JsonObject petItems = new JsonObject();
        petItems.addProperty("source", "assets/minecraft/textures/item/customitems/pet_items");
        petItems.addProperty("key", "db:{name}");
        petItems.addProperty("onlyMapped", true);
        JsonObject petItemsMap = new JsonObject();
        petItemsMap.addProperty("bigfoot_amulet", "bigfoots_amulet");
        petItemsMap.addProperty("bigfoot_fur", "bigfoot_fur");
        petItemsMap.addProperty("bigfoot_necklace", "bigfoots_necklace");
        petItemsMap.addProperty("bigfoot_tooth", "bigfoot_tooth");
        petItemsMap.addProperty("cryptid_amulet", "cryptid_amulet");
        petItemsMap.addProperty("fabled_amulet", "fabled_amulet");
        petItemsMap.addProperty("graceful_necklace", "titans_graceful_necklace");
        petItemsMap.addProperty("ivory_amulet", "ivory_amulet");
        petItemsMap.addProperty("midas_amulet", "midas_amulet");
        petItemsMap.addProperty("moon_amulet", "moon_amulet");
        petItemsMap.addProperty("onyx_amulet", "onyx_amulet");
        petItemsMap.addProperty("prospecting_amulet", "prospecting_amulet");
        petItemsMap.addProperty("purifying_essence", "wizards_purifying_essence");
        petItemsMap.addProperty("rougarou_blood", "rougarou_blood");
        petItemsMap.addProperty("rougarou_claw", "rougarou_claw");
        petItemsMap.addProperty("silver_scale", "silver_scale");
        petItemsMap.addProperty("titans_fang", "titans_fang");
        petItemsMap.addProperty("vile_concoction", "wizards_vile_concoction");
        petItemsMap.addProperty("wades_pet_amulet", "wades_amulet");
        petItems.add("map", petItemsMap);
        rules.add(petItems);

        JsonObject line = new JsonObject();
        line.addProperty("source", "assets/minecraft/textures/item/customitems/line");
        line.addProperty("key", "rod:line:{name}");
        line.addProperty("onlyMapped", true);
        JsonObject lineMap = new JsonObject();
        lineMap.addProperty("fluorocarbon_line", "rod:line:weak_flourocarbon_line");
        lineMap.addProperty("freshwater_line", "rod:line:branwells_freshwater_line");
        lineMap.addProperty("freshwaterii_line", "rod:line:branwells_freshwater_ii_line");
        lineMap.addProperty("freshwateriii_line", "rod:line:branwells_freshwater_iii_line");
        lineMap.addProperty("giant_line", "rod:line:wades_giant_line");
        lineMap.addProperty("saltwater_line", "rod:line:henshaws_saltwater_line");
        lineMap.addProperty("saltwaterii_line", "rod:line:henshaws_saltwater_ii_line");
        lineMap.addProperty("saltwateriii_line", "rod:line:henshaws_saltwater_iii_line");
        lineMap.addProperty("shark_line", "rod:line:henshaws_shark_line");
        lineMap.addProperty("strong_fluorocarbon_line", "rod:line:strong_flourocarbon_line");
        lineMap.addProperty("sturdy_fluorocarbon_line", "rod:line:sturdy_flourocarbon_line");
        line.add("map", lineMap);
        rules.add(line);

        JsonObject poles = new JsonObject();
        poles.addProperty("source", "assets/minecraft/textures/item/customitems/poles");
        poles.addProperty("key", "rod:pole:{name}");
        poles.addProperty("onlyMapped", true);
        JsonObject polesMap = new JsonObject();
        polesMap.addProperty("badwater_pole", "rod:pole:branwells_badwater_pole");
        polesMap.addProperty("badwaterii_pole", "rod:pole:branwells_badwater_ii_pole");
        polesMap.addProperty("badwateriii_pole", "rod:pole:branwells_badwater_iii_pole");
        polesMap.addProperty("badwaterx_pole", "rod:pole:branwells_badwater_x_pole");
        polesMap.addProperty("codkilla_pole", "rod:pole:cobbas_codkilla_pole");
        polesMap.addProperty("codkillaii_pole", "rod:pole:cobbas_codkilla_ii_pole");
        polesMap.addProperty("codkillaiii_pole", "rod:pole:cobbas_codkilla_iii_pole");
        polesMap.addProperty("codkillax_pole", "rod:pole:cobbas_codkilla_x_pole");
        polesMap.addProperty("grand_pole", "rod:pole:bluewater_bills_grand_pole");
        polesMap.addProperty("grandii_pole", "rod:pole:bluewater_bills_grand_ii_pole");
        polesMap.addProperty("grandiii_pole", "rod:pole:bluewater_bills_grand_iii_pole");
        polesMap.addProperty("grandx_pole", "rod:pole:bluewater_bills_grand_x_pole");
        polesMap.addProperty("heavycat_pole", "rod:pole:kingfisher_heavycat_pole");
        polesMap.addProperty("heavycatii_pole", "rod:pole:kingfisher_heavycat_ii_pole");
        polesMap.addProperty("heavycatiii_pole", "rod:pole:kingfisher_heavycat_iii_pole");
        polesMap.addProperty("heavycatx_pole", "rod:pole:kingfisher_heavycat_x_pole");
        polesMap.addProperty("heroic_pole", "rod:pole:kingfisher_heroic_pole");
        polesMap.addProperty("heroicii_pole", "rod:pole:kingfisher_heroic_ii_pole");
        polesMap.addProperty("heroiciii_pole", "rod:pole:kingfisher_heroic_iii_pole");
        polesMap.addProperty("heroicx_pole", "rod:pole:kingfisher_heroic_x_pole");
        polesMap.addProperty("ivory_rx_pole", "rod:pole:ivory_rx_pole");
        polesMap.addProperty("ivory_rxii_pole", "rod:pole:ivory_rxii_pole");
        polesMap.addProperty("ivory_rxiii_pole", "rod:pole:ivory_rxiii_pole");
        polesMap.addProperty("ivory_rxx_pole", "rod:pole:ivory_rxx_pole");
        polesMap.addProperty("lx_pole", "rod:pole:standard_lx_cast_pole");
        polesMap.addProperty("massive_pole", "rod:pole:henshaws_massive_pole");
        polesMap.addProperty("massiveii_pole", "rod:pole:henshaws_massive_ii_pole");
        polesMap.addProperty("massiveiii_pole", "rod:pole:henshaws_massive_iii_pole");
        polesMap.addProperty("massivex_pole", "rod:pole:henshaws_massive_x_pole");
        polesMap.addProperty("micro_pole", "rod:pole:kingfisher_micro_pole");
        polesMap.addProperty("microii_pole", "rod:pole:kingfisher_micro_ii_pole");
        polesMap.addProperty("microiii_pole", "rod:pole:kingfisher_micro_iii_pole");
        polesMap.addProperty("microx_pole", "rod:pole:kingfisher_micro_x_pole");
        polesMap.addProperty("mx_pole", "rod:pole:standard_mx_cast_pole");
        polesMap.addProperty("onyx_rx_pole", "rod:pole:onyx_rx_pole");
        polesMap.addProperty("onyx_rxii_pole", "rod:pole:onyx_rxii_pole");
        polesMap.addProperty("onyx_rxiii_pole", "rod:pole:onyx_rxiii_pole");
        polesMap.addProperty("onyx_rxx_pole", "rod:pole:onyx_rxx_pole");
        polesMap.addProperty("pole", "rod:pole:standard_cast_pole");
        polesMap.addProperty("rayrunner_pole", "rod:pole:henshaws_rayrunner_pole");
        polesMap.addProperty("rayrunnerii_pole", "rod:pole:henshaws_rayrunner_ii_pole");
        polesMap.addProperty("rayrunneriii_pole", "rod:pole:henshaws_rayrunner_iii_pole");
        polesMap.addProperty("rayrunnerx_pole", "rod:pole:henshaws_rayrunner_x_pole");
        polesMap.addProperty("rx_pole", "rod:pole:midas_rx_pole");
        polesMap.addProperty("rxii_pole", "rod:pole:midas_rxii_pole");
        polesMap.addProperty("rxiii_pole", "rod:pole:midas_rxiii_pole");
        polesMap.addProperty("rxx_pole", "rod:pole:midas_rxx_pole");
        polesMap.addProperty("salmon_pole", "rod:pole:grizzly_salmon_pole");
        polesMap.addProperty("salmonii_pole", "rod:pole:grizzly_salmon_ii_pole");
        polesMap.addProperty("salmoniii_pole", "rod:pole:grizzly_salmon_iii_pole");
        polesMap.addProperty("salmonx_pole", "rod:pole:grizzly_salmon_x_pole");
        polesMap.addProperty("signatureinshore_pole", "rod:pole:henshaws_signature_inshore_pole");
        polesMap.addProperty("signatureinshoreii_pole", "rod:pole:henshaws_signature_inshore_ii_pole");
        polesMap.addProperty("signatureinshoreiii_pole", "rod:pole:henshaws_signature_inshore_iii_pole");
        polesMap.addProperty("signatureinshorex_pole", "rod:pole:henshaws_signature_inshore_x_pole");
        polesMap.addProperty("surf_pole", "rod:pole:gulftide_surf_pole");
        polesMap.addProperty("surfii_pole", "rod:pole:gulftide_surf_ii_pole");
        polesMap.addProperty("surfiii_pole", "rod:pole:gulftide_surf_iii_pole");
        polesMap.addProperty("surfx_pole", "rod:pole:gulftide_surf_x_pole");
        poles.add("map", polesMap);
        rules.add(poles);

        JsonObject reels = new JsonObject();
        reels.addProperty("source", "assets/minecraft/textures/item/customitems/reels");
        reels.addProperty("key", "rod:reel:{name}");
        reels.addProperty("onlyMapped", true);
        JsonObject reelsMap = new JsonObject();
        reelsMap.addProperty("reel_spinning", "rod:reel:standard_cast_reel");
        reelsMap.addProperty("mx_reel", "rod:reel:standard_mx_cast_reel");
        reelsMap.addProperty("lx_reel", "rod:reel:standard_lx_cast_reel");
        reelsMap.addProperty("badwater_reel", "rod:reel:branwells_badwater_reel");
        reelsMap.addProperty("badwaterii_reel", "rod:reel:branwells_badwater_ii_reel");
        reelsMap.addProperty("badwateriii_reel", "rod:reel:branwells_badwater_iii_reel");
        reelsMap.addProperty("badwaterx_reel", "rod:reel:branwells_badwater_x_reel");
        reelsMap.addProperty("surf_reel", "rod:reel:gulftide_surf_reel");
        reelsMap.addProperty("surfii_reel", "rod:reel:gulftide_surf_ii_reel");
        reelsMap.addProperty("surfiii_reel", "rod:reel:gulftide_surf_iii_reel");
        reelsMap.addProperty("surfx_reel", "rod:reel:gulftide_surf_x_reel");
        reelsMap.addProperty("ivory_rx_reel", "rod:reel:ivory_rx_reel");
        reelsMap.addProperty("ivory_rxii_reel", "rod:reel:ivory_rxii_reel");
        reelsMap.addProperty("ivory_rxiii_reel", "rod:reel:ivory_rxiii_reel");
        reelsMap.addProperty("ivory_rxx_reel", "rod:reel:ivory_rxx_reel");
        reelsMap.addProperty("onyx_rx_reel", "rod:reel:onyx_rx_reel");
        reelsMap.addProperty("onyx_rxii_reel", "rod:reel:onyx_rxii_reel");
        reelsMap.addProperty("onyx_rxiii_reel", "rod:reel:onyx_rxiii_reel");
        reelsMap.addProperty("onyx_rxx_reel", "rod:reel:onyx_rxx_reel");
        reelsMap.addProperty("rx_reel", "rod:reel:midas_rx_reel");
        reelsMap.addProperty("rxii_reel", "rod:reel:midas_rxii_reel");
        reelsMap.addProperty("rxiii_reel", "rod:reel:midas_rxiii_reel");
        reelsMap.addProperty("rxx_reel", "rod:reel:midas_rxx_reel");
        reelsMap.addProperty("micro_reel", "rod:reel:kingfisher_micro_reel");
        reelsMap.addProperty("microii_reel", "rod:reel:kingfisher_micro_ii_reel");
        reelsMap.addProperty("microiii_reel", "rod:reel:kingfisher_micro_iii_reel");
        reelsMap.addProperty("microx_reel", "rod:reel:kingfisher_micro_x_reel");
        reelsMap.addProperty("heroic_reel", "rod:reel:kingfisher_heroic_reel");
        reelsMap.addProperty("heroicii_reel", "rod:reel:kingfisher_heroic_ii_reel");
        reelsMap.addProperty("heroiciii_reel", "rod:reel:kingfisher_heroic_iii_reel");
        reelsMap.addProperty("heroicx_reel", "rod:reel:kingfisher_heroic_x_reel");
        reelsMap.addProperty("heavycat_reel", "rod:reel:kingfisher_heavycat_reel");
        reelsMap.addProperty("heavycatii_reel", "rod:reel:kingfisher_heavycat_ii_reel");
        reelsMap.addProperty("heavycatiii_reel", "rod:reel:kingfisher_heavycat_iii_reel");
        reelsMap.addProperty("heavycatx_reel", "rod:reel:kingfisher_heavycat_x_reel");
        reelsMap.addProperty("salmon_reel", "rod:reel:grizzly_salmon_reel");
        reelsMap.addProperty("salmonii_reel", "rod:reel:grizzly_salmon_ii_reel");
        reelsMap.addProperty("salmoniii_reel", "rod:reel:grizzly_salmon_iii_reel");
        reelsMap.addProperty("salmonx_reel", "rod:reel:grizzly_salmon_x_reel");
        reelsMap.addProperty("rayrunner_reel", "rod:reel:henshaws_rayrunner_reel");
        reelsMap.addProperty("rayrunnerii_reel", "rod:reel:henshaws_rayrunner_ii_reel");
        reelsMap.addProperty("rayrunneriii_reel", "rod:reel:henshaws_rayrunner_iii_reel");
        reelsMap.addProperty("rayrunnerx_reel", "rod:reel:henshaws_rayrunner_x_reel");
        reelsMap.addProperty("grand_reel", "rod:reel:bluewater_bills_grand_reel");
        reelsMap.addProperty("grandii_reel", "rod:reel:bluewater_bills_grand_ii_reel");
        reelsMap.addProperty("grandiii_reel", "rod:reel:bluewater_bills_grand_iii_reel");
        reelsMap.addProperty("grandx_reel", "rod:reel:bluewater_bills_grand_x_reel");
        reelsMap.addProperty("signatureinshore_reel", "rod:reel:henshaws_signature_inshore_reel");
        reelsMap.addProperty("signatureinshoreii_reel", "rod:reel:henshaws_signature_inshore_ii_reel");
        reelsMap.addProperty("signatureinshoreiii_reel", "rod:reel:henshaws_signature_inshore_iii_reel");
        reelsMap.addProperty("signatureinshorex_reel", "rod:reel:henshaws_signature_inshore_x_reel");
        reelsMap.addProperty("massive_reel", "rod:reel:henshaws_massive_reel");
        reelsMap.addProperty("massiveii_reel", "rod:reel:henshaws_massive_ii_reel");
        reelsMap.addProperty("massiveiii_reel", "rod:reel:henshaws_massive_iii_reel");
        reelsMap.addProperty("massivex_reel", "rod:reel:henshaws_massive_x_reel");
        reelsMap.addProperty("codkilla_reel", "rod:reel:cobbas_codkilla_reel");
        reelsMap.addProperty("codkillaii_reel", "rod:reel:cobbas_codkilla_ii_reel");
        reelsMap.addProperty("codkillaiii_reel", "rod:reel:cobbas_codkilla_iii_reel");
        reelsMap.addProperty("codkillax_reel", "rod:reel:cobbas_codkilla_x_reel");
        reels.add("map", reelsMap);
        rules.add(reels);

        JsonObject blanks = new JsonObject();
        blanks.addProperty("source", "assets/minecraft/textures/item/customitems/tech/blanks");
        blanks.addProperty("key", "rod:blanktech:{name}");
        blanks.addProperty("onlyMapped", true);
        JsonObject blanksMap = new JsonObject();
        blanksMap.addProperty("graphite_fiberglass_composite_blank", "rod:blanktech:graphite_fiberglass_blank");
        blanksMap.addProperty("im6_graphite_blank", "rod:blanktech:im6_graphite_blank");
        blanksMap.addProperty("im7_graphite_blank", "rod:blanktech:im7_graphite_blank");
        blanksMap.addProperty("im8_graphite_blank", "rod:blanktech:im8_graphite_blank");
        blanksMap.addProperty("s-glass_blank", "rod:blanktech:s_glass_blank");
        blanksMap.addProperty("toray_t800_blank", "rod:blanktech:toray_t800_blank");
        blanksMap.addProperty("toray_t1100g_blank", "rod:blanktech:toray_t1100g_blank");
        blanks.add("map", blanksMap);
        rules.add(blanks);

        JsonObject gears = new JsonObject();
        gears.addProperty("source", "assets/minecraft/textures/item/customitems/tech/gears");
        gears.addProperty("key", "rod:geartech:{name}");
        gears.addProperty("onlyMapped", true);
        JsonObject gearsMap = new JsonObject();
        gearsMap.addProperty("cast_aluminum_gears", "rod:geartech:cast_aluminium_gears");
        gearsMap.addProperty("cast_brass_gears", "rod:geartech:cast_brass_gears");
        gearsMap.addProperty("cold_forged_aluminum_gears", "rod:geartech:cold_forged_aluminium_gears");
        gearsMap.addProperty("duralumin_gears", "rod:geartech:duralumin_gears");
        gearsMap.addProperty("machined_brass_gears", "rod:geartech:machined_brass_gears");
        gearsMap.addProperty("micro_precision_gears", "rod:geartech:micro_precision_gears");
        gearsMap.addProperty("stainless_steel_gears", "rod:geartech:stainless_steel_gears");
        gears.add("map", gearsMap);
        rules.add(gears);

        JsonObject baits = new JsonObject();
        baits.addProperty("source", "assets/minecraft/textures/item/cooked_cod");
        baits.addProperty("key", "db:{name}");
        baits.addProperty("onlyMapped", true);
        JsonObject baitsMap = new JsonObject();
        // Common
        baitsMap.addProperty("grass_shrimp", "grass_shrimp");
        baitsMap.addProperty("pink_salmon_roe", "pink_salmon_roe");
        baitsMap.addProperty("worm", "worms");
        baitsMap.addProperty("zebra_mussels", "zebra_mussels");
        baitsMap.addProperty("doughballs", "dough_balls");
        baitsMap.addProperty("cutsquidsmall", "small_cut_squid");
        baitsMap.addProperty("sandshrimp", "sand_shrimp");
        baitsMap.addProperty("ragworm", "sand_worm");
        baitsMap.addProperty("bread", "bread");
        baitsMap.addProperty("sandflea", "sand_flea");
        baitsMap.addProperty("clam", "clam");
        baitsMap.addProperty("scallop", "scallop");
        // Rare
        baitsMap.addProperty("sandeel", "sand_eels");
        baitsMap.addProperty("mussels", "mussels");
        baitsMap.addProperty("french_fry", "french_fry");
        baitsMap.addProperty("chicken_scraps", "chicken_scraps");
        baitsMap.addProperty("threadfin_herring", "herring_live_bait");
        baitsMap.addProperty("cut_shad", "cut_shad");
        baitsMap.addProperty("minnow", "minnow_live_bait");
        baitsMap.addProperty("white_shrimp", "white_shrimp");
        baitsMap.addProperty("nightcrawler", "nightcrawler");
        baitsMap.addProperty("gulf_menhaden", "menhaden_live_bait");
        baitsMap.addProperty("sweetcorn", "sweet_corn");
        baitsMap.addProperty("bonito_cutbait", "small_chunk_of_bonito_cutbait");
        baitsMap.addProperty("cutbait", "large_chunk_of_bonito_cutbait");
        baitsMap.addProperty("chunkofmeat_small", "small_chunk_of_meat");
        baitsMap.addProperty("chickennugget", "chicken_nugget");
        baitsMap.addProperty("mulletbait", "mullet_live_bait");
        baitsMap.addProperty("bardi_grub", "bardi_grub");
        baitsMap.addProperty("fiddler_crab", "fiddler_crab");
        baitsMap.addProperty("shiner", "shiner_live_bait");
        baitsMap.addProperty("powerbait_dough", "trout_dough");
        baitsMap.addProperty("cutsquidmedium", "medium_cut_squid");
        baitsMap.addProperty("cut_octopus", "cut_octopus");
        baitsMap.addProperty("cut_piranha", "cut_piranha");
        baitsMap.addProperty("banana_chunks", "banana_chunks");
        baitsMap.addProperty("roostertail_firetiger", "roostertail_fire_tiger");
        baitsMap.addProperty("roostertail_whitechartreuse", "roostertail_white_chartreuse");
        baitsMap.addProperty("roostertail_pinkfluorescent", "roostertail_bubblegum");
        baitsMap.addProperty("crankbait_tigercraw", "crankbait_tiger_craw");
        baitsMap.addProperty("crankbait_smokinshad", "crankbait_smokin");
        // Epic
        baitsMap.addProperty("cut_bream", "cut_bream");
        baitsMap.addProperty("florida_crawfish", "florida_crawfish");
        baitsMap.addProperty("cut_roach", "cut_roach");
        baitsMap.addProperty("mozzarella", "mozzarella_cube");
        baitsMap.addProperty("cut_mullet", "cut_mullet");
        baitsMap.addProperty("shad", "shad_live_bait");
        baitsMap.addProperty("rusty_crawfish", "rusty_crawfish");
        baitsMap.addProperty("louisiana_crawfish", "louisiana_crawfish");
        baitsMap.addProperty("yabby_crawfish", "yabby_crawfish");
        baitsMap.addProperty("pinfishbait", "pinfish_live_bait");
        baitsMap.addProperty("mackerel_livebait", "mackerel_live_bait");
        baitsMap.addProperty("suspendingjerkbait_firetiger", "suspending_jerkbait_fire_tiger");
        baitsMap.addProperty("sardine", "sardine_live_bait");
        baitsMap.addProperty("jerkbait_blueback_herring", "jerkbait_blueback_herring");
        baitsMap.addProperty("jerkbait_redhead", "jerkbait_redhead");
        baitsMap.addProperty("frog_darkrainforest", "frog_dark_rainforest");
        baitsMap.addProperty("frog_leopard", "frog_leopard");
        baitsMap.addProperty("bucktail_jig_dark_shad", "bucktail_jig_dark_shad");
        baitsMap.addProperty("bucktail_jig_white", "bucktail_jig_ghost");
        baitsMap.addProperty("bucktail_jig_chartreuse", "bucktail_jig_chartreuse");
        baitsMap.addProperty("spinnerbait_chartreuse", "spinnerbait_chartreuse");
        baitsMap.addProperty("crankbait_bluegill", "crankbait_bluegill");
        baitsMap.addProperty("saltwater_spoon_silver", "saltwater_spoon_silver");
        baitsMap.addProperty("saltwater_spoon_gold", "saltwater_spoon_gold");
        baitsMap.addProperty("chickenliver", "chicken_liver");
        baitsMap.addProperty("hooknightcrawlers", "nightcrawlers");
        baitsMap.addProperty("cut_carp", "cut_carp");
        baitsMap.addProperty("chinook_salmon_roe", "chinook_salmon_roe");
        baitsMap.addProperty("lambari_livebait", "lambari_live_bait");
        // Legendary
        baitsMap.addProperty("rottenchickenbait", "rotten_chicken");
        baitsMap.addProperty("spinnerbait_goldenshiner", "spinnerbait_golden_shiner");
        baitsMap.addProperty("spinnerbait_whiteshad", "spinnerbait_white_shad");
        baitsMap.addProperty("frog_rainforestyellow", "frog_rainforest_yellow");
        baitsMap.addProperty("murray_crawfish", "murray_crawfish");
        baitsMap.addProperty("cownose_ray_cutbait", "cownose_ray_cutbait");
        baitsMap.addProperty("glidebaitrainbowtrout", "glide_bait_rainbow_trout");
        baitsMap.addProperty("carp_head", "carp_head");
        baitsMap.addProperty("chunkofmeat_large", "large_chunk_of_meat");
        baitsMap.addProperty("ballyhoo", "ballyhoo_live_bait");
        baitsMap.addProperty("bonito_livebait", "bonito_live_bait");
        baitsMap.addProperty("cutsquidlarge", "large_cut_squid");
        baitsMap.addProperty("sea_run_salmon_head", "salmon_head");
        baitsMap.addProperty("divingplugolive", "diving_plug_olive");
        baitsMap.addProperty("divingplugfiretiger", "diving_plug_fire_tiger");
        baitsMap.addProperty("divingplugbanana", "diving_plug_banana");
        baitsMap.addProperty("popperblackmagic", "popper_black_magic");
        baitsMap.addProperty("popperghost", "popper_ghost");
        baitsMap.addProperty("jerkbait_mullet", "jerkbait_mullet");
        baitsMap.addProperty("marlin_lure_blue", "marlin_lure_blue");
        baitsMap.addProperty("marlin_lure_mini_mahi", "marlin_lure_mini_mahi");
        baitsMap.addProperty("marlin_lure_purple", "marlin_lure_purple");
        baitsMap.addProperty("spinnerbait_lime", "spinnerbait_lime");
        baitsMap.addProperty("poppervolcano", "popper_volcano");
        baitsMap.addProperty("deepdivingcrankbait_pink", "deep_diving_crankbait_pink_chrome");
        // Mythical
        baitsMap.addProperty("marlinlure_greenblue", "marlin_lure_blue_green");
        baitsMap.addProperty("glidebaitcrystal", "glide_bait_crystal");
        baitsMap.addProperty("glidebaitbluegill", "glide_bait_bluegill");
        baitsMap.addProperty("roostertail_albino", "spinnerbait_white_shimmer");
        baitsMap.addProperty("roostertail_melanistic", "spinnerbait_black_shimmer");
        baitsMap.addProperty("roostertail_trophy", "spinnerbait_golden_shimmer");
        // Events
        baitsMap.addProperty("stone_crab", "stone_crab");
        baitsMap.addProperty("creepycrawlers", "creepy_crawlers");
        baitsMap.addProperty("frozen_crawlers", "frozen_crawlers");
        baitsMap.addProperty("southern_ray_cutbait", "southern_ray_cutbait");
        baitsMap.addProperty("roostertail_peppermint", "roostertail_peppermint");
        baits.add("map", baitsMap);
        rules.add(baits);

        JsonObject supercharge = new JsonObject();
        supercharge.addProperty("source", "assets/minecraft/textures/item");
        supercharge.addProperty("key", "supercharge:{name}");
        supercharge.addProperty("onlyMapped", true);
        JsonObject superchargeMap = new JsonObject();
        java.util.List<String> superchargeKeys = new java.util.ArrayList<>();
        for (String climate : new String[] {"subtropical", "subarctic", "semi_arid", "savanna", "continental", "rainforest", "mediterranean", "oceanic", "arid", "monsoon"}) {
            for (String rarity : new String[] {"epic", "legendary", "mythical"}) {
                superchargeKeys.add("supercharge:" + climate + ":" + rarity);
            }
        }
        superchargeMap.add("blaze_powder", jsonArray(superchargeKeys.toArray(new String[0])));
        supercharge.add("map", superchargeMap);
        rules.add(supercharge);

        // Player heads (manifest-only: headHash/headUrl, no PNG generation)
        JsonObject heads = new JsonObject();
        heads.addProperty("type", "player_heads");
        JsonArray headEntries = new JsonArray();
        headEntries.add(headEntry("db:subtropical_shard", "4a2f9c761fc131dbebd073b0b1dd7d1baea191ce9d33c49c3aca9448b1b6b684"));
        headEntries.add(headEntry("db:subarctic_shard", "f8220282f2ee599511b4fc746111c9736d7b491e8bcfb648a8a15629281ee5"));
        headEntries.add(headEntry("db:savanna_shard", "13dd61e484263c34f1787f660cd600c28cc2fb0de65890274294acd2c3032068"));
        headEntries.add(headEntry("db:continental_shard", "1e5924798a487f99ba08e54a5b130692cc586902a87e1dee213813ef8c66"));
        headEntries.add(headEntry("db:semi_arid_shard", "c3687e25c632bce8aa61e0d64c24e694c3eea629ea944f4cf30dcfb4fbce071"));
        headEntries.add(headEntry("db:arid_shard", "edb5ce0d44c3e8138dc2e7e52c2897bb878e1dbc220d70689c7b6b18d3175e0f"));
        headEntries.add(headEntry("db:rainforest_shard", "641449097b4b79a9f6caf6344418f2034de4bb971feb7a8e4aacbfb905acdcef"));
        headEntries.add(headEntry("db:mediterranean_shard", "580557fe63f06b4c70e2c5eb2ef6c0d8d5b55fd09cc5de3bcb65f832e05d4c2e"));
        headEntries.add(headEntry("db:oceanic_shard", "e6799bfaa3a2c63ad85dd378e66d57d9a97a3f86d0d9f683c498632f4f5c"));
        headEntries.add(headEntry("db:monsoon_shard", "66963f79e5f01536d04be18c99330cdacdee91b3232baebe58baca05f4640d1a"));
        headEntries.add(headEntry("db:standard_strongbox", "cc1b2f592cfc8d372dcf5fd44eed69dddc64601d7846d72619f70511d8043a89"));
        headEntries.add(headEntry("db:standard_strongbox_ii", "d4675158c0767ee508c52d52426cef3a2c2b29b7e487c92953a3823f561d06af"));
        headEntries.add(headEntry("db:shark_week_2026_strongbox", "215fff8d8e8dadc26df471b6c619267dfd2746723cc225c7b3bbf2f11e9aa2b9"));
        headEntries.add(headEntry("db:community_present_2025", "f5612dc7b86d71afc1197301c15fd979e9f39e7b1f41d8f1ebdf8115576e2e"));
        headEntries.add(headEntry("db:fabled_shard", "cf0529d033f937d4e4d34d8994fc446580d7078aeceb2c797ce4b01b6044f032"));
        headEntries.add(headEntry("db:melanistic_shard", "280d44ca15e303a1714d8d688bc3d0c4848af48bbe16b38893e64298ddcfe10e"));
        headEntries.add(headEntry("db:albino_shard", "ed0f1599e754954cd1106a0869786c667133a9cbce710f4a64332fb3efee54f6"));
        headEntries.add(headEntry("db:trophy_shard", "945f47feb4d75cb333914bfdb999a489c9d0e320d548f310419ad738d1e24b9"));
        headEntries.add(headEntry("db:lightning_in_a_bottle", "f0f2185c51b6d7cee7e17042de2ddf8a448552af7b4af1804986fbdd09e9bc08"));
        headEntries.add(headEntry("db:infusion_capsule", "7af6dc67ce75b7222ac39e0536e0907249f85516efd1385bec90be33dd53de07"));
        headEntries.add(headEntry("db:christmas_2026_strongbox", "78f88b161763f62e4c51f5eb1d38faf3b82c48a839ac3171229557ade427434"));
        // Chummer (same texture for all rarities)
        headEntries.add(headEntry("db:common_chummer", "7a257396f89a3f23dc705951ebb339fd7c6690592df755efc48b0d81229e084e"));
        headEntries.add(headEntry("db:rare_chummer", "7a257396f89a3f23dc705951ebb339fd7c6690592df755efc48b0d81229e084e"));
        headEntries.add(headEntry("db:epic_chummer", "7a257396f89a3f23dc705951ebb339fd7c6690592df755efc48b0d81229e084e"));
        headEntries.add(headEntry("db:legendary_chummer", "7a257396f89a3f23dc705951ebb339fd7c6690592df755efc48b0d81229e084e"));
        headEntries.add(headEntry("db:mythical_chummer", "7a257396f89a3f23dc705951ebb339fd7c6690592df755efc48b0d81229e084e"));
        // Pets
        headEntries.add(headEntry("pet:bullfrog", "45852a95928897746012988fbd5dbaa1b70b7a5fb65157016f4ff3f245374c08"));
        headEntries.add(headEntry("pet:bear", "2d6ee67c352adbf6ecefd895bb877f884670d3c7bad98af47bfd22a4ebaaa9d"));
        headEntries.add(headEntry("pet:fox", "bae216305b54f7b98fb589e4c94edfa70d085bf382cf5e8ca234f419495c7f8a"));
        headEntries.add(headEntry("pet:kangaroo", "30a04dad1794e990f8972b06908f94d635a554974922561f305f4a3a1a463059"));
        headEntries.add(headEntry("pet:marsh_rabbit", "3d2719271c714980226ff1bef4cbb1d54411ce3a914d7df731bcc7f61e94e5c"));
        headEntries.add(headEntry("pet:sea_turtle", "3c02f91c04a06f5b5ab5b008619145c68d072a35d0058b4aa79d014a2c55c9c0"));
        headEntries.add(headEntry("pet:duck", "dac5b978263e0b8958dd86f770a9f33e06ce7b78d26b33d25f88221f6a8eb55e"));
        headEntries.add(headEntry("pet:eagle", "10911bfc1f7c1ac94d1934c5365ec3e6b5da52b6961915fa16deb53e024c1a"));
        headEntries.add(headEntry("pet:wolf", "470608d436f5aa213047b54a443a091dd2d71cbcf6e73338b2352ce11251dff1"));
        headEntries.add(headEntry("pet:pelican", "b8cdba0886b5b40bbeb313e04b73f253a621f69e4b53b3c9afc420ccc5a26ab3"));
        headEntries.add(headEntry("pet:capybara", "fc810c97711be432abeeead3fb8c4605bb97ab7ec0dc111ebc9ac5c2c0868b73"));
        headEntries.add(headEntry("pet:lynx", "ea5582864a451664b83e5b1b02fe11fadeb39a76a9c184b9020b68be9b55da64"));
        headEntries.add(headEntry("pet:shark", "5bf7171e6738d016fe293c23fef8020fbe396fb3f241f240a5c321919ce62861"));
        headEntries.add(headEntry("pet:hippo", "c056f5272a6a6d5c0e5d6d4c748ac58c7764b8dfa5d8c1cceca5bed7c2c5881"));
        headEntries.add(headEntry("pet:dolphin", "e54624fe0e0b20f6fe67a068ebc2f588f69fd442b555368cd4b66f4aaba63175"));
        headEntries.add(headEntry("pet:sheep", "b7880d55efb649cfb8f9673e5a700c43774845028111c31b8e9eb737e7c7f58e"));
        headEntries.add(headEntry("pet:koala", "b836bdc1913d68396753734e23996a7f1d9fb12b28041f2eb5c0eeab18dbdf8d"));
        // Pet skins / trails
        headEntries.add(headEntry("werewolf_pet", "b03c6cd74cdf2c9ec5d5539e8b7335f498b4339f8ea2ec0eb29b68271aa6db5"));
        headEntries.add(headEntry("christmas_lynx_pet", "33d44deea5a06743c3fe71adf41e9bbb60df973c06ff9250e1c1848040c9b6fc"));
        headEntries.add(headEntry("bald_eagle_pet", "da25beb2f74cc166540e3c5e3ece3dddf4a3c4e45310810f856e87adbc3521bf"));
        headEntries.add(headEntry("vacation_koala_pet", "cb3a41f16f45d748e06a9a8df4f48c6a061bfd87d9065451520379f3b395fce4"));
        headEntries.add(headEntry("royal_capybara_pet", "95a0fd77847293dba2c86ccc41b32119e9cbe22d1777c3469c9e0a1585c3076e"));
        headEntries.add(headEntry("robot_bullfrog_pet", "913d3f5f02a9ecd4f70fdf1661069e585e55268c8976a00e05ad128b340746d"));
        headEntries.add(headEntry("snow_bear_pet", "19e69c72531655a4b697f39b4ae8adc4c1780c26371e5348328003dc3219873c"));
        headEntries.add(headEntry("candy_cane_pet_trail", "2b21617d2755bc20f8f7e388f49e48582745fec16bb14c776f7118f98c55e8"));
        headEntries.add(headEntry("witchs_brew_pet_trail", "b27692e379ab129982c6a6d7f5434c400bc58ecb8e2504735c6157419009ba60"));
        heads.add("textures", headEntries);
        rules.add(heads);

        // Generated armor textures (leather tinted by climate+rarity dyed_color)
        JsonObject armor = new JsonObject();
        armor.addProperty("type", "generate_armor");
        armor.addProperty("source", "assets/minecraft/textures/item");
        JsonObject pieces = new JsonObject();
        pieces.addProperty("chestplate", "leather_chestplate");
        pieces.addProperty("leggings", "leather_leggings");
        pieces.addProperty("boots", "leather_boots");
        armor.add("pieces", pieces);
        JsonObject colors = new JsonObject();
        colors.add("subtropical", armorRarityMap("#4EAE79", "#4CC69E", "#4BD3B0", "#47ECCB", "#3EFAAD")); // mythical from sample
        colors.add("subarctic", armorRarityMap("#5C6C78", "#667988", "#7A8FA1", "#5980A1", "#77B9F2")); // mythical from sample
        colors.add("semi_arid", armorRarityMap("#967141", "#B88646", "#D6A667", "#DBA25A", "#E69835"));
        colors.add("savanna", armorRarityMap("#A19748", "#B3AE4F", "#D1BE28", "#F2DA16", "#FCEC05")); // rare from sample
        colors.add("continental", armorRarityMap("#B6BDBF", "#BAC9CF", "#CED9DE", "#DFE7EB", "#EBF0F2"));
        colors.add("rainforest", armorRarityMap("#2B8747", "#35A156", "#3FBF66", "#1ADB55", "#09E84D"));
        colors.add("mediterranean", armorRarityMap("#3B9CAD", "#41BCC4", "#5AD3DB", "#2CDAE6", "#14EBFA"));
        colors.add("oceanic", armorRarityMap("#1D4C73", "#245A87", "#2A6BA1", "#307CBA", "#3992DB"));
        colors.add("arid", armorRarityMap("#F85151", "#E04545", "#C93636", "#A82424", "#8A1313")); // common/mythical from samples, rest sensible
        colors.add("monsoon", armorRarityMap("#3116B6", "#4A31C6", "#6C56DB", "#7B6FE0", "#977FE8")); // legendary/mythical from samples
        armor.add("colors", colors);
        rules.add(armor);

        root.add("rules", rules);
        root.add("remap", new JsonObject());

        return root;
    }

    private static void writeExampleRules() throws IOException {
        Files.createDirectories(CONFIG_DIR);
        Files.writeString(RULES_FILE, GSON.toJson(buildDefaultRulesJson()), StandardCharsets.UTF_8);
    }

    private static JsonObject headEntry(String key, String hash) {
        JsonObject o = new JsonObject();
        o.addProperty("key", key);
        o.addProperty("headHash", hash);
        return o;
    }

    private static JsonObject armorRarityMap(String common, String rare, String epic, String legendary, String mythical) {
        JsonObject o = new JsonObject();
        o.addProperty("common", common);
        o.addProperty("rare", rare);
        o.addProperty("epic", epic);
        o.addProperty("legendary", legendary);
        o.addProperty("mythical", mythical);
        return o;
    }

    private static JsonArray jsonArray(String... values) {
        JsonArray arr = new JsonArray();
        for (String v : values) arr.add(v);
        return arr;
    }

}
