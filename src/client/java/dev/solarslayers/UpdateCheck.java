package dev.solarslayers;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.solarslayers.config.SlayersConfig;
import net.minecraft.ChatFormatting;
import net.minecraft.client.Minecraft;
import net.minecraft.network.chat.ClickEvent;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.HoverEvent;
import net.minecraft.network.chat.MutableComponent;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;

/**
 * Once per game launch, a few seconds after joining a world, asks GitHub for the mod's releases and, if one is newer
 * than this jar and has a jar for this Minecraft version, posts a chat line linking to that release. Beta
 * (pre-release) versions only count when this jar is itself newer than the latest full release, i.e. you are on a beta.
 */
public final class UpdateCheck {
    private static final String API = "https://api.github.com/repos/itznotneptune/solar-slayers/releases?per_page=30";
    private static final int DELAY_TICKS = 10 * 20;

    private static int wait = -1;
    private static boolean done;

    private UpdateCheck() {}

    public static void tick(Minecraft mc) {
        if (done || mc.player == null || !SlayersConfig.get().updateCheck) return;
        if (wait < 0) wait = DELAY_TICKS;
        if (--wait > 0) return;
        done = true;
        String current = SlayersClient.version();
        int plus = current.indexOf('+');
        if (plus < 0) return; // a dev build
        String ours = current.substring(0, plus);
        String mcTag = current.substring(plus + 1);
        try {
            HttpRequest req = HttpRequest.newBuilder(URI.create(API))
                    .timeout(Duration.ofSeconds(10))
                    .header("accept", "application/vnd.github+json")
                    .header("user-agent", "SolarSlayers/" + current)
                    .GET().build();
            HttpClient.newHttpClient().sendAsync(req, HttpResponse.BodyHandlers.ofString())
                    .thenAccept(res -> {
                        if (res.statusCode() != 200) return;
                        Found f = pick(res.body(), ours, mcTag);
                        if (f != null) mc.execute(() -> announce(f, ours));
                    })
                    .exceptionally(ex -> null);
        } catch (RuntimeException e) {
            SlayersClient.LOG.debug("Update check failed", e);
        }
    }

    private record Found(String version, String url, boolean beta) {}

    /** The release to announce, or null. */
    static Found pick(String body, String ours, String mcTag) {
        JsonElement root = JsonParser.parseString(body);
        if (!root.isJsonArray()) return null;
        JsonArray list = root.getAsJsonArray();
        String suffix = "+" + mcTag + ".jar";

        String newestFull = "0";
        Found bestFull = null, bestAny = null;
        for (JsonElement el : list) {
            if (!el.isJsonObject()) continue;
            JsonObject r = el.getAsJsonObject();
            if (r.has("draft") && r.get("draft").getAsBoolean()) continue;
            boolean beta = r.has("prerelease") && r.get("prerelease").getAsBoolean();
            String version = clean(r.get("tag_name").getAsString());
            if (!beta && compare(version, newestFull) > 0) newestFull = version;

            boolean hasJar = false;
            if (r.has("assets")) {
                for (JsonElement a : r.getAsJsonArray("assets")) {
                    if (a.getAsJsonObject().get("name").getAsString().endsWith(suffix)) hasJar = true;
                }
            }
            if (!hasJar) continue;
            Found f = new Found(version, r.get("html_url").getAsString(), beta);
            if (bestAny == null || compare(version, bestAny.version) > 0) bestAny = f;
            if (!beta && (bestFull == null || compare(version, bestFull.version) > 0)) bestFull = f;
        }
        boolean onBeta = compare(ours, newestFull) > 0;
        Found best = onBeta ? bestAny : bestFull;
        return best != null && compare(best.version, ours) > 0 ? best : null;
    }

    private static void announce(Found f, String ours) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null) return;
        MutableComponent line = Component.literal("Solar Slayers " + f.version + (f.beta ? " beta" : "") + " is out")
                .withStyle(ChatFormatting.GREEN)
                .append(Component.literal(" (you have " + ours + "). ").withStyle(ChatFormatting.GRAY))
                .append(Component.literal("Download").withStyle(s -> s
                        .withColor(ChatFormatting.AQUA)
                        .withUnderlined(true)
                        .withClickEvent(new ClickEvent.OpenUrl(URI.create(f.url)))
                        .withHoverEvent(new HoverEvent.ShowText(Component.literal(f.url).withStyle(ChatFormatting.GRAY)))));
        mc.gui.hud.getChat().addClientSystemMessage(SlayersClient.prefix().append(line));
    }

    /** "v0.1.14-beta" → "0.1.14". */
    static String clean(String tag) {
        String t = tag.startsWith("v") ? tag.substring(1) : tag;
        int cut = t.indexOf('-');
        if (cut >= 0) t = t.substring(0, cut);
        cut = t.indexOf('+');
        return cut >= 0 ? t.substring(0, cut) : t;
    }

    /** Compares dotted version numbers, e.g. 0.1.9 < 0.1.10. Non-numbers count as 0. */
    static int compare(String a, String b) {
        String[] x = a.split("\\."), y = b.split("\\.");
        for (int i = 0; i < Math.max(x.length, y.length); i++) {
            int p = i < x.length ? num(x[i]) : 0, q = i < y.length ? num(y[i]) : 0;
            if (p != q) return Integer.compare(p, q);
        }
        return 0;
    }

    private static int num(String s) {
        try {
            return Integer.parseInt(s.replaceAll("\\D", ""));
        } catch (NumberFormatException e) {
            return 0;
        }
    }
}
