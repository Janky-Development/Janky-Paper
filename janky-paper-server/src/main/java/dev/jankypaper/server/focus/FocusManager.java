/*
 * Janky Paper - created and owned by Pepe-tf (https://github.com/Pepe-tf),
 * code by CamerG1011 (https://github.com/CamerG1011) and the Janky Paper contributors.
 * GNU GPL v3 with additional terms (LICENSE, NOTICE.md): every copy and fork must keep this credit.
 */
package dev.jankypaper.server.focus;

import dev.jankypaper.server.log.JankyLog;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import org.bukkit.configuration.file.YamlConfiguration;

/**
 * Focus mode: pour server resources into the region a recorder / content creator is filming, and only
 * take them away from everyone else when the server actually needs it.
 *
 * <p>Players are "focused" when they were added with {@code /focus add} or stand inside a focus area
 * ({@code /focus here}). Focused players always get the focused tier: a larger view and simulation
 * distance, faster and more concurrent chunk loading/generation, wider entity activation ranges and
 * higher chunk-load priority. Everyone else gets the "others" tier (smaller simulation distance, slower
 * chunk loading, tighter activation ranges) only while throttling: in {@code auto} mode that is while
 * the average MSPT is above {@code engage-mspt}, until it drops back under {@code release-mspt}; in
 * {@code always} mode it is permanent; {@code off} disables everything. When nothing is throttled the
 * others keep the world's normal settings, so they can still fly around and load chunks at full speed.</p>
 *
 * <p>All state is touched on the main thread only. The hook methods ({@link #chunkRateScale},
 * {@link #activationScale}, {@link #isFocused}) are called from the player chunk loader and the
 * entity activation code every tick, so they only read two volatile snapshots.</p>
 */
public final class FocusManager {

    public enum Mode { AUTO, ALWAYS, OFF }

    private static final String FILE_NAME = "janky-paper.yml";
    private static final int UPDATE_INTERVAL_TICKS = 10;
    private static final String HEADER = """
        Janky Paper settings.

        config-version: which of Janky Paper's default changes this server's files already got. On start-up, values
          in server.properties / paper-global.yml / paper-world-defaults.yml still at an old default are moved to the new one
          (logged), then this number goes up. Do not edit it.

        focus: pour resources into the players / areas being recorded.
          mode: auto   - focused players always get the 'focused' tier; everyone else gets the 'others'
                         tier only while average MSPT is above pressure.engage-mspt (until it falls
                         below pressure.release-mspt)
                always - everyone not focused always gets the 'others' tier
                off    - focus mode does nothing
          A distance of -1 keeps the world's own value. Simulation distance is capped by view distance.
          chunk-rate-multiplier scales Paper's chunk-loading-basic/advanced per-player limits.
          activation-range-multiplier scales entities.activation-range from paper-world-defaults.yml.
          targets are managed with /focus (add, remove, here, clear) and saved here.

        bots: players on a fake connection (fake-player plugins) get no chunk packets, no entity
          tracking and no advancement tracking, and are skipped by the player-list / sound / particle
          broadcasts - only what a bot actually needs is computed for it.
          lightweight: false turns this off. view-distance / simulation-distance are the defaults a
          bot joins with (-1 = world value); the plugin may still change them per bot.
          vanilla-push: true restores vanilla bot-on-bot pushing (costs bots x bots per tick).
          affect-mob-spawning: false stops natural mob spawning around bots (a big saving with thousands of
          bots spread out); crops and other random ticks near bots keep running.
          activation-range-multiplier scales the entity activation ranges around bots: mobs further than that
          from every bot and every real player run Spigot's cheap inactive tick. Real players are unaffected.
          mob-spawn-representative-every: up to this many bots online every bot counts for per-player mob caps;
          above it only one bot in (online / this) does, so huge crowds spawn mobs like ~this many bots. 0 = all.
          parallel-movement: EXPERIMENTAL. With a plugin that uses it (FPP), the movement physics of all bots run
          together on worker threads after the plugin's tick instead of one by one on the main thread. Off by default.
          distant-update-interval: a bot further than distant-update-range blocks from every player watching it sends its
          movement every this many ticks instead of every 2 (gliding bots always every 2). 2 = vanilla.
          Bots are left out of focus mode unless added with /focus add.

        logging:
          mask-player-ips: true logs 85.226.123.45 as 85.226.***.** wherever Paper prints a player's address
          (join line, login failures and disconnects, packet errors), in the console and in logs/latest.log.
          Paper's own logging.log-player-ip-addresses: false (paper-global.yml) still hides addresses completely.

        updates: checks the Janky Paper releases on GitHub once the server is up, then every check-interval-hours
          (0 = only at start-up), and logs whether a newer release changed this Minecraft version's code.
          check: false turns the checks off (so does paper-global.yml update-checker.enabled: false).
          auto-update: true downloads the newest jar for this same Minecraft version, verifies it against the release
          (size + SHA-256), keeps the old jar in cache/janky-update/previous/ and puts the new one in place of the jar
          the server was started with - it runs after the next restart (nothing restarts by itself). On Windows the
          swap happens right after the server stops. Needs the server started as 'java -jar <Janky Paper jar>'.
          channel: stable only installs releases; beta also installs beta builds - the newest jar CI built and tested
          for this same Minecraft version, often from code that isn't released yet. Local builds are never replaced.""";

    private static FocusSettings settings = FocusSettings.DEFAULTS;
    private static Path file;
    private static final Set<UUID> focusedPlayers = new LinkedHashSet<>();
    private static final List<FocusArea> areas = new ArrayList<>();
    private static final Map<UUID, int[]> applied = new HashMap<>();

    // snapshots read by the hooks
    private static volatile Set<UUID> focusedNow = Set.of();
    private static volatile boolean throttling;
    private static volatile FocusSettings activeSettings = FocusSettings.DEFAULTS;

    private FocusManager() {
    }

    // ---------------------------------------------------------------- hooks

    /** Multiplier for the player's chunk load/generate/send rate limits and concurrency limits. */
    public static double chunkRateScale(final Entity player) {
        if (focusedNow.contains(player.getUUID())) {
            return activeSettings.focused().chunkRateMultiplier();
        }
        return throttling ? activeSettings.others().chunkRateMultiplier() : 1.0;
    }

    /** Multiplier for the entity activation ranges around the player. */
    public static double activationScale(final Entity player) {
        if (focusedNow.contains(player.getUUID())) {
            return activeSettings.focused().activationRangeMultiplier();
        }
        final double scale = throttling ? activeSettings.others().activationRangeMultiplier() : 1.0;
        // a bot keeps a smaller radius of mobs fully active (real players keep their own full range around them)
        return player instanceof net.minecraft.server.level.ServerPlayer serverPlayer && serverPlayer.jankyBot
            ? scale * dev.jankypaper.server.bot.BotPlayers.activationRangeMultiplier()
            : scale;
    }

    public static boolean isFocused(final Entity player) {
        return focusedNow.contains(player.getUUID());
    }

    // ---------------------------------------------------------------- lifecycle

    public static void init(final Path configDir) {
        file = configDir.resolve(FILE_NAME);
        load();
        JankyLog.kv("Focus mode", describeMode());
        JankyLog.kv("Lightweight bots", dev.jankypaper.server.bot.BotPlayers.describe());
    }

    public static void tick(final MinecraftServer server) {
        if (file == null || server.getTickCount() % UPDATE_INTERVAL_TICKS != 0) {
            return;
        }
        final FocusSettings s = settings;
        final List<ServerPlayer> players = server.getPlayerList().getPlayers();

        // who is focused right now
        final Set<UUID> focused = new HashSet<>();
        if (s.mode() != Mode.OFF) {
            for (final ServerPlayer player : players) {
                if (focusedPlayers.contains(player.getUUID()) || (!player.jankyBot && inArea(player))) {
                    focused.add(player.getUUID());
                }
            }
        }

        // should everyone else give up resources?
        final double mspt = server.getAverageTickTimeNanos() / 1.0E6;
        final boolean wasThrottling = throttling;
        final boolean throttle = switch (s.mode()) {
            case OFF -> false;
            case ALWAYS -> true;
            case AUTO -> wasThrottling ? mspt > s.releaseMspt() : mspt >= s.engageMspt();
        };
        if (s.mode() == Mode.AUTO && throttle != wasThrottling) {
            if (throttle) {
                JankyLog.warn(String.format(Locale.ROOT, "Focus: server under pressure (%.1f mspt) - throttling %d unfocused player(s)",
                    mspt, players.size() - focused.size() - dev.jankypaper.server.bot.BotPlayers.online()));
            } else {
                JankyLog.info(String.format(Locale.ROOT, "Focus: pressure gone (%.1f mspt) - everyone back to full settings", mspt));
            }
        }

        activeSettings = s;
        focusedNow = Set.copyOf(focused);
        throttling = throttle;

        // per-player view / simulation distances
        final Set<UUID> online = new HashSet<>();
        for (final ServerPlayer player : players) {
            online.add(player.getUUID());
            if (player.jankyBot && !focused.contains(player.getUUID())) {
                continue; // bots keep the distances they joined with
            }
            final FocusSettings.Tier tier = focused.contains(player.getUUID()) ? s.focused() : throttle ? s.others() : null;
            applyDistances(player, tier == null ? -1 : tier.viewDistance(), tier == null ? -1 : tier.simulationDistance());
        }
        applied.keySet().retainAll(online);
    }

    private static boolean inArea(final ServerPlayer player) {
        if (areas.isEmpty()) {
            return false;
        }
        final String world = player.level().getWorld().getName();
        final int chunkX = player.chunkPosition().x();
        final int chunkZ = player.chunkPosition().z();
        for (final FocusArea area : areas) {
            if (area.contains(world, chunkX, chunkZ)) {
                return true;
            }
        }
        return false;
    }

    private static void applyDistances(final ServerPlayer player, final int view, final int simulation) {
        final int[] previous = applied.get(player.getUUID());
        if (previous == null ? (view == -1 && simulation == -1) : (previous[0] == view && previous[1] == simulation)) {
            return; // never touch players we have not changed, so plugin-set distances survive
        }
        io.papermc.paper.FeatureHooks.setViewDistance(player, view);
        io.papermc.paper.FeatureHooks.setSimulationDistance(player, simulation);
        if (view == -1 && simulation == -1) {
            applied.remove(player.getUUID());
        } else {
            applied.put(player.getUUID(), new int[] {view, simulation});
        }
    }

    // ---------------------------------------------------------------- targets (main thread / commands)

    public static boolean addPlayer(final UUID player) {
        final boolean changed = focusedPlayers.add(player);
        if (changed) {
            save();
        }
        return changed;
    }

    public static boolean removePlayer(final UUID player) {
        final boolean changed = focusedPlayers.remove(player);
        if (changed) {
            save();
        }
        return changed;
    }

    public static void addArea(final FocusArea area) {
        areas.add(area);
        save();
    }

    public static void clear() {
        focusedPlayers.clear();
        areas.clear();
        save();
    }

    public static void setMode(final Mode mode) {
        settings = settings.withMode(mode);
        throttling = false; // re-evaluated on the next update
        save();
    }

    public static FocusSettings settings() {
        return settings;
    }

    public static Set<UUID> focusedPlayers() {
        return Set.copyOf(focusedPlayers);
    }

    public static List<FocusArea> areas() {
        return List.copyOf(areas);
    }

    public static boolean isThrottling() {
        return throttling;
    }

    public static String describeMode() {
        return settings.mode().name().toLowerCase(Locale.ROOT) + " (" + focusedPlayers.size() + " player(s), " + areas.size() + " area(s))";
    }

    // ---------------------------------------------------------------- persistence

    public static void load() {
        final YamlConfiguration yaml = YamlConfiguration.loadConfiguration(file.toFile());
        settings = FocusSettings.read(yaml);
        dev.jankypaper.server.bot.BotPlayers.read(section(yaml, "bots"));
        dev.jankypaper.server.log.IpMask.read(section(yaml, "logging"));
        dev.jankypaper.server.version.JankyUpdater.read(section(yaml, "updates"));
        focusedPlayers.clear();
        for (final String raw : yaml.getStringList("focus.targets.players")) {
            try {
                focusedPlayers.add(UUID.fromString(raw.trim()));
            } catch (final IllegalArgumentException ex) {
                JankyLog.warn("Focus: ignoring invalid player UUID '" + raw + "' in " + FILE_NAME);
            }
        }
        areas.clear();
        for (final String raw : yaml.getStringList("focus.targets.areas")) {
            final FocusArea area = FocusArea.parse(raw);
            if (area == null) {
                JankyLog.warn("Focus: ignoring invalid area '" + raw + "' in " + FILE_NAME + " (expected world;chunkX;chunkZ;radius)");
            } else {
                areas.add(area);
            }
        }
        save(); // writes defaults and normalised values back
    }

    private static org.bukkit.configuration.ConfigurationSection section(final YamlConfiguration yaml, final String path) {
        final org.bukkit.configuration.ConfigurationSection existing = yaml.getConfigurationSection(path);
        return existing != null ? existing : yaml.createSection(path);
    }

    private static void save() {
        if (file == null) {
            return;
        }
        final YamlConfiguration yaml = new YamlConfiguration();
        yaml.options().setHeader(List.of(HEADER.split("\n")));
        yaml.set(dev.jankypaper.server.migration.ConfigMigration.VERSION_KEY, dev.jankypaper.server.migration.ConfigMigration.CURRENT);
        settings.write(yaml);
        dev.jankypaper.server.bot.BotPlayers.write(section(yaml, "bots"));
        dev.jankypaper.server.log.IpMask.write(section(yaml, "logging"));
        dev.jankypaper.server.version.JankyUpdater.write(section(yaml, "updates"));
        yaml.set("focus.targets.players", focusedPlayers.stream().map(UUID::toString).toList());
        yaml.set("focus.targets.areas", areas.stream().map(FocusArea::serialize).toList());
        try {
            Files.createDirectories(file.getParent());
            yaml.save(file.toFile());
        } catch (final IOException ex) {
            JankyLog.error("Focus: could not save " + file + ": " + ex.getMessage());
        }
    }
}
