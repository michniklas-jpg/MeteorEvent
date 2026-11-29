package de.meteorevent;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.text.minimessage.tag.resolver.TagResolver;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Tag;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.PluginCommand;
import org.bukkit.command.TabExecutor;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * MeteorEvent - zufälliges Meteor-Event mit Meteor-Kiste, persönlicher Beute und Custom-Items.
 *
 * Performance-Konzept: Im Leerlauf läuft nur ein einziger verzögerter Task. Während eines Events
 * wird ein Meteor mit wenigen Display-Entities (kein Entity-AI, keine Blockupdates pro Tick) bewegt,
 * Chunks werden asynchron geladen, der Krater besteht aus unter 300 Blockänderungen.
 */
public final class MeteorEvent extends JavaPlugin implements TabExecutor {

    public static final MiniMessage MM = MiniMessage.miniMessage();

    /** Wie genau die Koordinaten des Einschlags angezeigt werden. */
    public enum CoordMode { APPROX, EXACT, NONE }

    private final Random random = new Random();

    private LootManager loot;
    private ChestManager chests;
    private MeteorSequence running;
    private BukkitTask scheduleTask;
    private long nextEventAt = 0L;
    private File stateFile;

    // ------------------------------------------------------------------
    // Start / Stop
    // ------------------------------------------------------------------

    @Override
    public void onEnable() {
        saveDefaultConfig();
        stateFile = new File(getDataFolder(), "state.yml");

        Fx.reloadScale(this);
        loot = new LootManager(this);
        loot.reload();
        chests = new ChestManager(this);
        chests.cleanupLeftovers();

        getServer().getPluginManager().registerEvents(chests, this);
        getServer().getPluginManager().registerEvents(loot, this);

        PluginCommand command = getCommand("meteor");
        if (command != null) {
            command.setExecutor(this);
            command.setTabCompleter(this);
        }

        // Zeitplan fortsetzen, falls der Server zwischendurch neu gestartet wurde
        long now = System.currentTimeMillis();
        long saved = 0L;
        if (stateFile.exists()) {
            saved = YamlConfiguration.loadConfiguration(stateFile).getLong("next-event-at", 0L);
        }
        if (saved > now + 5_000L) {
            scheduleAt(saved);
        } else {
            scheduleAt(now + randomIntervalMs());
        }

        getLogger().info("MeteorEvent aktiviert. Nächstes Event in ca. "
                + Math.max(0, (nextEventAt - now) / 60_000L) + " Minuten.");
    }

    @Override
    public void onDisable() {
        if (scheduleTask != null) scheduleTask.cancel();
        if (running != null) running.cancelNow();
        if (chests != null) chests.removeAll(false);
        if (loot != null) loot.unregisterRecipes();
    }

    public LootManager loot() {
        return loot;
    }

    public ChestManager chests() {
        return chests;
    }

    // ------------------------------------------------------------------
    // Zeitplan
    // ------------------------------------------------------------------

    private long randomIntervalMs() {
        int min = Math.max(1, getConfig().getInt("schedule.min-minutes", 30));
        int max = Math.max(min, getConfig().getInt("schedule.max-minutes", 60));
        double minutes = min + random.nextDouble() * (max - min);
        return (long) (minutes * 60_000.0);
    }

    private void scheduleAt(long epochMs) {
        if (scheduleTask != null) scheduleTask.cancel();
        if (!getConfig().getBoolean("schedule.enabled", true)) {
            nextEventAt = 0L;
            scheduleTask = null;
            return;
        }
        nextEventAt = epochMs;
        long ticks = Math.max(20L, (epochMs - System.currentTimeMillis()) / 50L);
        scheduleTask = Bukkit.getScheduler().runTaskLater(this, this::onScheduleFire, ticks);
        saveState();
    }

    private void saveState() {
        YamlConfiguration y = new YamlConfiguration();
        y.set("next-event-at", nextEventAt);
        try {
            getDataFolder().mkdirs();
            y.save(stateFile);
        } catch (IOException ex) {
            getLogger().warning("Konnte state.yml nicht speichern: " + ex.getMessage());
        }
    }

    private void onScheduleFire() {
        scheduleTask = null;
        long now = System.currentTimeMillis();
        long retry = Math.max(1, getConfig().getInt("schedule.retry-minutes", 5)) * 60_000L;

        int minPlayers = Math.max(0, getConfig().getInt("schedule.min-players", 1));
        boolean busy = running != null || chests.hasActive();
        if (busy || Bukkit.getOnlinePlayers().size() < minPlayers) {
            scheduleAt(now + retry);
            return;
        }
        if (startMeteor(null)) {
            scheduleAt(now + randomIntervalMs());
        } else {
            scheduleAt(now + retry);
        }
    }

    // ------------------------------------------------------------------
    // Meteor starten
    // ------------------------------------------------------------------

    public boolean startMeteor(World forced) {
        if (running != null) return false;

        World world = forced;
        if (world == null) {
            world = Bukkit.getWorld(getConfig().getString("event.world", "world"));
        }
        if (world == null) {
            getLogger().warning("Die Welt '" + getConfig().getString("event.world", "world") + "' existiert nicht.");
            return false;
        }
        if (world.getEnvironment() != World.Environment.NORMAL) {
            getLogger().warning("Meteor-Events sind nur in Overworld-Welten möglich (" + world.getName() + ").");
            return false;
        }

        running = new MeteorSequence(this, world);
        running.start();
        return true;
    }

    /** Wird von der Sequenz aufgerufen, wenn sie beendet ist. */
    void sequenceFinished(MeteorSequence sequence, boolean retrySoon) {
        if (running == sequence) running = null;
        if (retrySoon) {
            long retry = Math.max(1, getConfig().getInt("schedule.retry-minutes", 5)) * 60_000L;
            scheduleAt(System.currentTimeMillis() + retry);
        }
    }

    // ------------------------------------------------------------------
    // Nachrichten und Hilfsmethoden
    // ------------------------------------------------------------------

    /** Platzhalter für Nachrichten, z. B. {@code <coords>}. */
    public static TagResolver ph(String key, Object value) {
        return Placeholder.unparsed(key, String.valueOf(value));
    }

    public Component msg(String key, TagResolver... extra) {
        String raw = getConfig().getString("messages." + key, "<red>Fehlende Nachricht: " + key);
        String prefix = getConfig().getString("messages.prefix", "");

        TagResolver[] all = new TagResolver[extra.length + 1];
        all[0] = Placeholder.parsed("prefix", prefix == null ? "" : prefix);
        System.arraycopy(extra, 0, all, 1, extra.length);
        return MM.deserialize(raw, all);
    }

    public CoordMode coordMode() {
        try {
            return CoordMode.valueOf(getConfig().getString("announce.coordinates", "APPROX").toUpperCase());
        } catch (IllegalArgumentException ex) {
            return CoordMode.APPROX;
        }
    }

    private int roundTo() {
        return Math.max(1, getConfig().getInt("announce.approx-round", 100));
    }

    private long roundValue(int v) {
        int r = roundTo();
        return Math.round((double) v / r) * (long) r;
    }

    public String coordsText(Location l) {
        switch (coordMode()) {
            case EXACT:
                return "X: " + l.getBlockX() + ", Y: " + l.getBlockY() + ", Z: " + l.getBlockZ();
            case APPROX:
                return "ca. X: " + roundValue(l.getBlockX()) + ", Z: " + roundValue(l.getBlockZ());
            default:
                return "unbekannt";
        }
    }

    public Location compassTarget(Location l) {
        if (coordMode() == CoordMode.EXACT) return l;
        return new Location(l.getWorld(), roundValue(l.getBlockX()), l.getY(), roundValue(l.getBlockZ()));
    }

    /** Natürlicher Boden, den der Krater verändern darf (keine Bauwerke). */
    public boolean isNatural(Material m) {
        return Tag.DIRT.isTagged(m) || Tag.SAND.isTagged(m) || Tag.BASE_STONE_OVERWORLD.isTagged(m)
                || Tag.TERRACOTTA.isTagged(m)
                || m == Material.GRAVEL || m == Material.CLAY || m == Material.SNOW_BLOCK
                || m == Material.SANDSTONE || m == Material.RED_SANDSTONE;
    }

    /** Pflanzen und Blätter, die über dem Krater entfernt werden. */
    public boolean isClearable(Material m) {
        return Tag.LEAVES.isTagged(m) || Tag.FLOWERS.isTagged(m) || Tag.SAPLINGS.isTagged(m)
                || m == Material.SHORT_GRASS || m == Material.TALL_GRASS || m == Material.FERN
                || m == Material.LARGE_FERN || m == Material.SNOW || m == Material.DEAD_BUSH
                || m == Material.VINE;
    }

    private String fmtDuration(long ms) {
        long s = Math.max(0L, ms / 1000L);
        return String.format("%d:%02d", s / 60L, s % 60L);
    }

    // ------------------------------------------------------------------
    // Befehle
    // ------------------------------------------------------------------

    @Override
    public boolean onCommand(CommandSender sender, Command cmd, String label, String[] args) {
        String sub = args.length == 0 ? "info" : args[0].toLowerCase();
        boolean admin = sender.hasPermission("meteor.admin");

        if (!sender.hasPermission("meteor.use") && !admin) {
            sender.sendMessage(msg("no-permission"));
            return true;
        }

        switch (sub) {
            case "track" -> track(sender);
            case "start" -> {
                if (!admin) {
                    sender.sendMessage(msg("no-permission"));
                    return true;
                }
                World forced = null;
                if (args.length >= 2) {
                    forced = Bukkit.getWorld(args[1]);
                    if (forced == null) {
                        sender.sendMessage(msg("world-not-found", ph("world", args[1])));
                        return true;
                    }
                }
                if (startMeteor(forced)) {
                    sender.sendMessage(msg("started"));
                } else {
                    sender.sendMessage(msg("start-failed"));
                }
            }
            case "stop" -> {
                if (!admin) {
                    sender.sendMessage(msg("no-permission"));
                    return true;
                }
                if (running != null) running.cancelNow();
                chests.removeAll(false);
                sender.sendMessage(msg("stopped"));
            }
            case "reload" -> {
                if (!admin) {
                    sender.sendMessage(msg("no-permission"));
                    return true;
                }
                reloadConfig();
                Fx.reloadScale(this);
                loot.reload();
                scheduleAt(nextEventAt > System.currentTimeMillis() ? nextEventAt : System.currentTimeMillis() + randomIntervalMs());
                sender.sendMessage(msg("reload-done"));
            }
            case "give" -> {
                if (!admin) {
                    sender.sendMessage(msg("no-permission"));
                    return true;
                }
                give(sender, args);
            }
            default -> info(sender, admin);
        }
        return true;
    }

    private void info(CommandSender sender, boolean admin) {
        ChestManager.ActiveChest chest = chests.first();
        if (chest != null) {
            sender.sendMessage(msg("status-active",
                    ph("coords", coordsText(chest.location)),
                    ph("time", fmtDuration(chest.expiresAt - System.currentTimeMillis())),
                    ph("world", chest.location.getWorld() == null ? "?" : chest.location.getWorld().getName())));
        } else if (running != null) {
            sender.sendMessage(msg("status-incoming"));
        } else {
            sender.sendMessage(msg("status-none"));
        }
        if (admin && nextEventAt > 0L) {
            sender.sendMessage(msg("status-next", ph("time", fmtDuration(nextEventAt - System.currentTimeMillis()))));
        }
    }

    private void track(CommandSender sender) {
        if (!(sender instanceof Player player)) {
            sender.sendMessage(msg("only-player"));
            return;
        }
        ChestManager.ActiveChest chest = chests.first();
        if (chest == null || coordMode() == CoordMode.NONE || chest.location.getWorld() == null) {
            player.sendMessage(msg("track-none"));
            return;
        }
        if (!player.getWorld().equals(chest.location.getWorld())) {
            player.sendMessage(msg("track-other-world", ph("world", chest.location.getWorld().getName())));
            return;
        }
        player.setCompassTarget(compassTarget(chest.location));
        player.sendMessage(msg("track-set", ph("coords", coordsText(chest.location))));
    }

    private void give(CommandSender sender, String[] args) {
        if (args.length < 2) {
            sender.sendMessage(msg("give-usage"));
            return;
        }
        Player target = null;
        if (args.length >= 3) {
            target = Bukkit.getPlayerExact(args[2]);
        } else if (sender instanceof Player self) {
            target = self;
        }
        if (target == null) {
            sender.sendMessage(msg("player-not-found"));
            return;
        }
        int amount = 1;
        if (args.length >= 4) {
            try {
                amount = Math.max(1, Math.min(64, Integer.parseInt(args[3])));
            } catch (NumberFormatException ex) {
                sender.sendMessage(msg("give-usage"));
                return;
            }
        }
        ItemStack item = loot.createCustom(args[1], amount);
        if (item == null) {
            sender.sendMessage(msg("unknown-item", ph("item", args[1])));
            return;
        }
        Map<Integer, ItemStack> left = target.getInventory().addItem(item);
        for (ItemStack rest : left.values()) {
            target.getWorld().dropItemNaturally(target.getLocation(), rest);
        }
        sender.sendMessage(msg("give-done", ph("item", args[1]), ph("player", target.getName())));
    }

    private List<String> filter(List<String> options, String start) {
        List<String> out = new ArrayList<>();
        for (String o : options) {
            if (o.toLowerCase().startsWith(start.toLowerCase())) out.add(o);
        }
        return out;
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command cmd, String alias, String[] args) {
        boolean admin = sender.hasPermission("meteor.admin");
        if (args.length == 1) {
            return filter(admin
                    ? List.of("info", "track", "start", "stop", "reload", "give")
                    : List.of("info", "track"), args[0]);
        }
        if (!admin) return Collections.emptyList();

        String sub = args[0].toLowerCase();
        if (sub.equals("start") && args.length == 2) {
            List<String> names = new ArrayList<>();
            for (World w : Bukkit.getWorlds()) names.add(w.getName());
            return filter(names, args[1]);
        }
        if (sub.equals("give")) {
            if (args.length == 2) return filter(new ArrayList<>(loot.customIds()), args[1]);
            if (args.length == 3) {
                List<String> names = new ArrayList<>();
                for (Player p : Bukkit.getOnlinePlayers()) names.add(p.getName());
                return filter(names, args[2]);
            }
            if (args.length == 4) return filter(List.of("1", "8", "16", "64"), args[3]);
        }
        return Collections.emptyList();
    }
}
