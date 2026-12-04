package dev.solarslayers.slayer;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.solarslayers.SlayersClient;
import dev.solarslayers.config.SlayersConfig;
import dev.solarslayers.mixin.BossHealthOverlayAccessor;
import dev.solarslayers.util.Txt;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.components.LerpingBossEvent;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.client.resources.sounds.SimpleSoundInstance;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.sounds.SoundEvents;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Event boss alerts across slayer worlds. Each world's event boss shows a boss bar only to players in that world,
 * recorded (2026-12-04, Solar world) as {@code Ember Colossus is waking: 17%}. A player in the world whose bar passes
 * 90% and then 95% reports it once each to a small relay (a Cloudflare Worker); every player's mod checks the relay
 * every 20 s and alerts once per world and percent, wherever they are on the server. Only talks to the relay while
 * connected to SolarSkies. A report holds the boss name, the slayer area and the percent; no player name. All network
 * calls run off the game thread.
 */
public final class EventBossRelay {
    private static final Pattern WAKING = Pattern.compile("^(.+?) is waking: (\\d{1,3})%");
    private static final int POLL_TICKS = 20 * 20;
    private static final HttpClient HTTP = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    private static int pollIn = 60;
    private static volatile boolean polling;
    /** World key → highest level (90/95) this client already reported in the current cycle. */
    private static final Map<String, Integer> reported = new HashMap<>();
    /** World key → highest level already alerted. Cleared when the relay drops the world (next cycle). */
    private static final Map<String, Integer> alerted = new HashMap<>();
    /** World key → last percent seen on our own boss bar; a drop means a new cycle. */
    private static final Map<String, Integer> lastSeen = new HashMap<>();
    /** World keys whose bar we can see ourselves right now (no alert needed for those). */
    private static final Set<String> visible = new HashSet<>();

    private EventBossRelay() {}

    public static void tick(Minecraft mc) {
        SlayersConfig cfg = SlayersConfig.get();
        if (mc.player == null || !onSolarSkies(mc) || (!cfg.eventShare && !cfg.eventAlerts)) return;

        visible.clear();
        for (LerpingBossEvent e : ((BossHealthOverlayAccessor) mc.gui.getBossOverlay()).solarslayers$events().values()) {
            Matcher m = WAKING.matcher(Txt.clean(e.getName().getString()));
            if (!m.find()) continue;
            String boss = m.group(1).trim();
            int pct = Integer.parseInt(m.group(2));
            String key = key(boss);
            if (key.isEmpty()) continue;
            visible.add(key);
            Integer prev = lastSeen.put(key, pct);
            if (prev != null && pct < prev) reported.remove(key); // the boss spawned and the bar started again
            int level = pct >= 95 ? 95 : pct >= 90 ? 90 : 0;
            if (cfg.eventShare && level > reported.getOrDefault(key, 0)) {
                reported.put(key, level);
                report(cfg, key, boss, SidebarState.INSTANCE.area, level);
            }
        }

        if (cfg.eventAlerts && --pollIn <= 0 && !polling) {
            pollIn = POLL_TICKS;
            poll(cfg);
        }
    }

    // ---------------------------------------------------------------- network

    private static void report(SlayersConfig cfg, String key, String boss, String area, int pct) {
        JsonObject body = new JsonObject();
        body.addProperty("world", key);
        body.addProperty("boss", boss);
        if (area != null) body.addProperty("area", area);
        body.addProperty("pct", pct);
        HttpRequest req;
        try {
            req = request(cfg, "/report")
                    .header("content-type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
                    .build();
        } catch (RuntimeException e) {
            return; // bad relay address in the settings
        }
        HTTP.sendAsync(req, HttpResponse.BodyHandlers.discarding())
                .exceptionally(ex -> {
                    SlayersClient.LOG.debug("Event report failed", ex);
                    return null;
                });
    }

    private static void poll(SlayersConfig cfg) {
        HttpRequest req;
        try {
            req = request(cfg, "/state").GET().build();
        } catch (RuntimeException e) {
            return;
        }
        polling = true;
        HTTP.sendAsync(req, HttpResponse.BodyHandlers.ofString())
                .whenComplete((res, ex) -> {
                    polling = false;
                    if (ex != null || res == null || res.statusCode() != 200) return;
                    String text = res.body();
                    Minecraft.getInstance().execute(() -> onState(text));
                });
    }

    private static HttpRequest.Builder request(SlayersConfig cfg, String path) {
        String base = cfg.relayUrl == null ? "" : cfg.relayUrl.trim();
        while (base.endsWith("/")) base = base.substring(0, base.length() - 1);
        return HttpRequest.newBuilder(URI.create(base + path))
                .timeout(Duration.ofSeconds(8))
                .header("user-agent", "SolarSlayers/" + SlayersClient.version());
    }

    // ---------------------------------------------------------------- alerts

    private static void onState(String text) {
        JsonObject state;
        try {
            JsonElement el = JsonParser.parseString(text);
            if (!el.isJsonObject()) return;
            state = el.getAsJsonObject();
        } catch (RuntimeException e) {
            return;
        }
        alerted.keySet().removeIf(k -> !state.has(k));
        if (!SlayersConfig.get().eventAlerts) return;
        for (Map.Entry<String, JsonElement> en : state.entrySet()) {
            if (!en.getValue().isJsonObject()) continue;
            JsonObject e = en.getValue().getAsJsonObject();
            int pct = e.has("pct") ? e.get("pct").getAsInt() : 0;
            if (pct <= alerted.getOrDefault(en.getKey(), 0)) continue;
            alerted.put(en.getKey(), pct);
            if (visible.contains(en.getKey())) continue; // we can see this bar ourselves
            String boss = e.has("boss") ? e.get("boss").getAsString() : "Event boss";
            String area = e.has("area") ? e.get("area").getAsString() : null;
            show(boss, area, pct);
        }
    }

    public static void show(String boss, String area, int pct) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null) return;
        String where = area == null || area.isBlank() ? "" : " in the " + area + " world";
        mc.gui.setTimes(5, 60, 15);
        mc.gui.setTitle(Component.literal(boss + " " + pct + "%").withStyle(ChatFormatting.GOLD, ChatFormatting.BOLD));
        mc.gui.setSubtitle(Component.literal("Event boss waking" + where).withStyle(ChatFormatting.WHITE));
        MutableComponent line = Component.literal("Event boss ").withStyle(ChatFormatting.GRAY)
                .append(Component.literal(boss).withStyle(ChatFormatting.GOLD))
                .append(Component.literal(" is waking: ").withStyle(ChatFormatting.GRAY))
                .append(Component.literal(pct + "%").withStyle(ChatFormatting.YELLOW, ChatFormatting.BOLD))
                .append(Component.literal(where).withStyle(ChatFormatting.GRAY));
        mc.gui.getChat().addMessage(SlayersClient.prefix().append(line));
        if (SlayersConfig.get().eventAlertSound) {
            mc.getSoundManager().play(SimpleSoundInstance.forUI(SoundEvents.NOTE_BLOCK_BELL.value(), 1.0f, 1.0f));
        }
    }

    // ---------------------------------------------------------------- helpers

    private static boolean onSolarSkies(Minecraft mc) {
        ServerData sd = mc.getCurrentServer();
        return sd != null && sd.ip != null && sd.ip.toLowerCase(Locale.ROOT).contains("solarskies");
    }

    /** "Ember Colossus" → "ember-colossus". */
    static String key(String boss) {
        String k = Txt.norm(boss).replaceAll("[^a-z0-9]+", "-").replaceAll("^-|-$", "");
        return k.length() > 24 ? k.substring(0, 24) : k;
    }
}
