package de.meteorevent;

import net.kyori.adventure.bossbar.BossBar;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import net.kyori.adventure.title.Title;
import org.bukkit.Bukkit;
import org.bukkit.Color;
import org.bukkit.GameMode;
import org.bukkit.HeightMap;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Particle;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.entity.BlockDisplay;
import org.bukkit.entity.Display;
import org.bukkit.entity.Player;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.util.Transformation;
import org.bukkit.util.Vector;
import org.joml.Quaternionf;
import org.joml.Vector3f;

import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/**
 * Ein kompletter Meteor-Ablauf: Ort wählen, Chunks laden, ankündigen, Anflug, Einschlag, Kiste.
 * Alles läuft ereignisgesteuert; pro Tick bewegt sich nur eine einzige Display-Entity.
 */
final class MeteorSequence {

    private final MeteorEvent plugin;
    private final World world;
    private final Random random = new Random();

    private boolean cancelled;
    private boolean done;
    private BukkitTask task;
    private BossBar bar;
    private BlockDisplay rock;

    private int groundY;
    private Location target;
    private Location start;
    private int centerChunkX;
    private int centerChunkZ;
    private final Set<Long> tickets = new HashSet<>();

    private float rockSize;
    private float spin;

    MeteorSequence(MeteorEvent plugin, World world) {
        this.plugin = plugin;
        this.world = world;
    }

    // ------------------------------------------------------------------
    // 1) Ort wählen
    // ------------------------------------------------------------------

    void start() {
        pick(0);
    }

    private void sync(Runnable r) {
        if (!plugin.isEnabled()) return;
        Bukkit.getScheduler().runTask(plugin, () -> {
            if (!cancelled) r.run();
        });
    }

    private void pick(int attempt) {
        if (cancelled) return;
        int maxAttempts = Math.max(1, plugin.getConfig().getInt("event.pick-attempts", 12));
        if (attempt >= maxAttempts) {
            plugin.getLogger().warning("Kein geeigneter Einschlagort gefunden - neuer Versuch später.");
            finish(true);
            return;
        }

        double cx = plugin.getConfig().getDouble("event.center-x", 0);
        double cz = plugin.getConfig().getDouble("event.center-z", 0);
        double min = Math.max(0, plugin.getConfig().getDouble("event.min-radius", 300));
        double max = Math.max(min + 1, plugin.getConfig().getDouble("event.max-radius", 3000));
        double border = world.getWorldBorder().getSize() / 2.0 - 64.0;
        if (border > 0) max = Math.min(max, border);
        if (max <= min) min = 0;

        double angle = random.nextDouble() * Math.PI * 2.0;
        double radius = Math.sqrt(random.nextDouble() * (max * max - min * min) + min * min);
        int x = (int) Math.round(cx + Math.cos(angle) * radius);
        int z = (int) Math.round(cz + Math.sin(angle) * radius);

        Location spawn = world.getSpawnLocation();
        double minSpawn = plugin.getConfig().getDouble("event.min-spawn-distance", 250);
        double dxs = x - spawn.getX();
        double dzs = z - spawn.getZ();
        if (Math.sqrt(dxs * dxs + dzs * dzs) < minSpawn) {
            pick(attempt + 1);
            return;
        }

        // Erst bereits erzeugte Chunks bevorzugen: neue Chunks zu generieren kostet TPS
        boolean preferGenerated = plugin.getConfig().getBoolean("performance.prefer-generated-chunks", true);
        if (preferGenerated && attempt < maxAttempts - 3 && !world.isChunkGenerated(x >> 4, z >> 4)) {
            pick(attempt + 1);
            return;
        }

        world.getChunkAtAsync(x >> 4, z >> 4, true).whenComplete((chunk, error) -> sync(() -> {
            if (error != null || chunk == null) {
                pick(attempt + 1);
                return;
            }
            int y = world.getHighestBlockYAt(x, z, HeightMap.MOTION_BLOCKING_NO_LEAVES);
            Block ground = world.getBlockAt(x, y, z);
            if (y < world.getMinHeight() + 12 || !plugin.isNatural(ground.getType())) {
                pick(attempt + 1);
                return;
            }
            groundY = y;
            target = new Location(world, x + 0.5, y + 1.0, z + 0.5);
            prepare();
        }));
    }

    // ------------------------------------------------------------------
    // 2) Chunks entlang der Flugbahn laden
    // ------------------------------------------------------------------

    private void prepare() {
        double offset = Math.max(30, plugin.getConfig().getDouble("event.flight-offset", 64));
        double height = Math.max(60, plugin.getConfig().getDouble("event.flight-height", 150));
        double dir = random.nextDouble() * Math.PI * 2.0;
        double maxY = world.getMaxHeight() + 120.0;
        start = target.clone().add(Math.cos(dir) * offset, Math.min(height, maxY - target.getY()), Math.sin(dir) * offset);

        centerChunkX = target.getBlockX() >> 4;
        centerChunkZ = target.getBlockZ() >> 4;

        Set<Long> wanted = new HashSet<>();
        for (int dx = -1; dx <= 1; dx++) {
            for (int dz = -1; dz <= 1; dz++) wanted.add(key(centerChunkX + dx, centerChunkZ + dz));
        }
        for (int i = 0; i <= 5; i++) {
            double t = i / 5.0;
            int bx = (int) Math.floor(start.getX() + (target.getX() - start.getX()) * t);
            int bz = (int) Math.floor(start.getZ() + (target.getZ() - start.getZ()) * t);
            wanted.add(key(bx >> 4, bz >> 4));
        }

        // Chunks nacheinander laden (einer alle 3 Ticks), damit die TPS nicht einbrechen
        List<Long> queue = new ArrayList<>(wanted);
        for (long k : queue) {
            if (world.addPluginChunkTicket((int) (k >> 32), (int) k, plugin)) tickets.add(k);
        }
        loadNext(queue, 0);
    }

    private void loadNext(List<Long> queue, int index) {
        if (cancelled) return;
        if (index >= queue.size()) {
            announce();
            return;
        }
        long k = queue.get(index);
        world.getChunkAtAsync((int) (k >> 32), (int) k, true).whenComplete((c, error) -> sync(() ->
                Bukkit.getScheduler().runTaskLater(plugin, () -> loadNext(queue, index + 1), 3L)));
    }

    private static long key(int cx, int cz) {
        return (((long) cx) << 32) | (cz & 0xFFFFFFFFL);
    }

    // ------------------------------------------------------------------
    // 3) Ankündigung und Countdown
    // ------------------------------------------------------------------

    private void announce() {
        int seconds = Math.max(5, plugin.getConfig().getInt("event.warning-seconds", 45));
        String coords = plugin.coordsText(target);

        var server = Bukkit.getServer();
        server.sendMessage(plugin.msg("announce",
                MeteorEvent.ph("world", world.getName()),
                MeteorEvent.ph("seconds", seconds),
                MeteorEvent.ph("coords", coords)));
        server.showTitle(Title.title(
                plugin.msg("announce-title"),
                plugin.msg("announce-subtitle", MeteorEvent.ph("coords", coords)),
                Title.Times.times(Duration.ofMillis(300), Duration.ofSeconds(4), Duration.ofMillis(800))));
        Fx.playAll(plugin, "announce", 1.0f, 0.8f);

        bar = BossBar.bossBar(plugin.msg("bossbar-countdown", MeteorEvent.ph("time", fmt(seconds))),
                1.0f, BossBar.Color.YELLOW, BossBar.Overlay.PROGRESS);
        server.showBossBar(bar);

        final int total = seconds;
        final int[] left = {seconds};
        task = Bukkit.getScheduler().runTaskTimer(plugin, () -> {
            left[0]--;
            if (left[0] <= 0) {
                task.cancel();
                beginFlight();
                return;
            }
            bar.name(plugin.msg("bossbar-countdown", MeteorEvent.ph("time", fmt(left[0]))));
            bar.progress(Math.max(0f, Math.min(1f, left[0] / (float) total)));
            if (left[0] <= 5) Fx.playAll(plugin, "announce", 0.6f, 1.6f);
        }, 20L, 20L);
    }

    private static String fmt(int seconds) {
        return String.format("%d:%02d", seconds / 60, seconds % 60);
    }

    // ------------------------------------------------------------------
    // 4) Anflug
    // ------------------------------------------------------------------

    private void beginFlight() {
        if (cancelled) return;
        rockSize = (float) Math.max(1.5, Math.min(8.0, plugin.getConfig().getDouble("event.rock-size", 3.5)));

        Material mat = Material.MAGMA_BLOCK;
        final float size = rockSize;
        rock = world.spawn(start, BlockDisplay.class, d -> {
            d.setPersistent(false);
            d.setBlock(mat.createBlockData());
            d.setBrightness(new Display.Brightness(15, 15));
            d.setTeleportDuration(2);
            d.setInterpolationDuration(2);
            d.setViewRange(8.0f);
            d.setGlowing(true);
            d.setGlowColorOverride(Color.ORANGE);
            d.setTransformation(rockTransform(0f, size));
        });

        bar.name(plugin.msg("bossbar-flight"));
        bar.color(BossBar.Color.RED);
        bar.progress(1.0f);
        Bukkit.getServer().sendMessage(plugin.msg("flight-start"));
        Fx.playWorld(plugin, world, "flight-start", 1.0f, 0.7f);

        final int ticks = Math.max(40, plugin.getConfig().getInt("event.flight-seconds", 8) * 20);
        final Particle trail = Fx.particle(plugin, "particle-trail", "FLAME");
        final Particle smoke = Fx.particle(plugin, "particle-smoke", "LARGE_SMOKE");
        final Particle lava = Fx.particle(plugin, "particle-lava", "LAVA");
        final Vector travel = target.toVector().subtract(start.toVector());
        final Vector dirBack = travel.clone().normalize().multiply(-1.0);
        final int[] i = {0};

        task = Bukkit.getScheduler().runTaskTimer(plugin, () -> {
            i[0]++;
            if (i[0] >= ticks) {
                task.cancel();
                impact();
                return;
            }
            double t = i[0] / (double) ticks;
            double e = Math.pow(t, 1.5);
            Location pos = start.clone().add(travel.clone().multiply(e));

            if (rock != null && rock.isValid()) {
                rock.teleport(pos);
                if (i[0] % 2 == 0) {
                    spin += 0.35f;
                    rock.setInterpolationDelay(0);
                    rock.setTransformation(rockTransform(spin, size));
                }
            }

            Location tail = pos.clone().add(dirBack.clone().multiply(2.0));
            Fx.spawn(trail, tail, 8, 0.7, 0.7, 0.7, 0.03);
            Fx.spawn(smoke, tail, 5, 1.0, 1.0, 1.0, 0.02);
            if (i[0] % 3 == 0) Fx.spawn(lava, pos, 2, 0.8, 0.8, 0.8, 0.0);
            if (i[0] % 10 == 0) {
                Fx.playAt(plugin, pos, "flight", 10.0f, 0.5f);
                bar.progress(Math.max(0f, 1.0f - (float) t));
            }
        }, 1L, 1L);
    }

    private Transformation rockTransform(float angle, float size) {
        Quaternionf q = new Quaternionf().rotationY(angle).rotateX(angle * 0.7f);
        Vector3f t = new Vector3f(-size / 2f, -size / 2f, -size / 2f).rotate(q);
        return new Transformation(t, q, new Vector3f(size, size, size), new Quaternionf());
    }

    // ------------------------------------------------------------------
    // 5) Einschlag
    // ------------------------------------------------------------------

    private void impact() {
        if (cancelled) return;
        if (rock != null) rock.remove();
        rock = null;
        if (bar != null) Bukkit.getServer().hideBossBar(bar);
        bar = null;

        int radius = Math.max(2, Math.min(8, plugin.getConfig().getInt("impact.crater-radius", 4)));
        int depth = Math.max(1, Math.min(6, plugin.getConfig().getInt("impact.crater-depth", 3)));

        carve(radius, depth);
        effects(radius);
        damage();

        Location chestLoc = new Location(world, target.getBlockX(), groundY - depth + 1, target.getBlockZ());
        ChestManager.ActiveChest chest = null;
        try {
            chest = plugin.chests().create(chestLoc);
        } catch (RuntimeException ex) {
            plugin.getLogger().warning("Meteor-Kiste konnte nicht erstellt werden: " + ex.getMessage());
        }

        String coords = plugin.coordsText(chestLoc);
        int minutes = Math.max(1, plugin.getConfig().getInt("chest.lifetime-minutes", 15));
        var server = Bukkit.getServer();
        server.sendMessage(plugin.msg("impact",
                MeteorEvent.ph("coords", coords),
                MeteorEvent.ph("minutes", minutes)));
        server.showTitle(Title.title(plugin.msg("impact-title"), plugin.msg("impact-subtitle"),
                Title.Times.times(Duration.ofMillis(200), Duration.ofSeconds(3), Duration.ofMillis(800))));

        // Das Chunk-Ticket des Zentrums gehört nun der Kiste (falls sie existiert)
        finish(false, chest != null);
    }

    /** Krater: Schüssel in natürlichem Gelände, nur wenige Dutzend bis ca. 300 Blockänderungen. */
    private void carve(int r, int depth) {
        int cx = target.getBlockX();
        int cz = target.getBlockZ();
        double rr = r + 0.5;

        for (int dx = -r - 1; dx <= r + 1; dx++) {
            for (int dz = -r - 1; dz <= r + 1; dz++) {
                double d = Math.sqrt(dx * dx + dz * dz);
                if (d > rr + 1.5) continue;

                int x = cx + dx;
                int z = cz + dz;
                if (!world.isChunkLoaded(x >> 4, z >> 4)) continue;
                int surface = world.getHighestBlockYAt(x, z, HeightMap.MOTION_BLOCKING_NO_LEAVES);

                // Pflanzen und Blätter über dem Krater verbrennen
                for (int y = surface + 1; y <= surface + 6; y++) {
                    Block b = world.getBlockAt(x, y, z);
                    if (plugin.isClearable(b.getType())) b.setType(Material.AIR, false);
                }

                if (d <= rr) {
                    int cd = (int) Math.round(depth * Math.max(0.0, 1.0 - (d * d) / (rr * rr)));
                    int floorY = groundY - cd;
                    if (surface - floorY > 8) continue; // Steilwand nicht anfassen
                    for (int y = surface; y > floorY; y--) {
                        Block b = world.getBlockAt(x, y, z);
                        Material m = b.getType();
                        if (plugin.isNatural(m) || plugin.isClearable(m)) b.setType(Material.AIR, false);
                    }
                    Block floor = world.getBlockAt(x, floorY, z);
                    if (plugin.isNatural(floor.getType())) {
                        floor.setType(random.nextInt(100) < 25 ? Material.MAGMA_BLOCK : Material.BLACKSTONE, false);
                    }
                } else {
                    // Rand: angesengte Erde
                    Block top = world.getBlockAt(x, surface, z);
                    if (plugin.isNatural(top.getType()) && random.nextInt(100) < 45) {
                        top.setType(random.nextBoolean() ? Material.COARSE_DIRT : Material.BLACKSTONE, false);
                    }
                }
            }
        }
    }

    private void effects(int radius) {
        Location c = target.clone();
        Particle explosion = Fx.particle(plugin, "particle-explosion", "EXPLOSION_EMITTER");
        Particle trail = Fx.particle(plugin, "particle-trail", "FLAME");
        Particle lava = Fx.particle(plugin, "particle-lava", "LAVA");
        Particle smoke = Fx.particle(plugin, "particle-smoke", "LARGE_SMOKE");
        final Particle wave = Fx.particle(plugin, "particle-shockwave", "CLOUD");

        Fx.spawn(explosion, c, 3, 1.5, 0.5, 1.5, 0.0);
        Fx.spawn(trail, c, 250, 1.5, 1.0, 1.5, 0.35);
        Fx.spawn(lava, c, 60, 2.0, 1.0, 2.0, 0.0);
        Fx.spawn(smoke, c, 120, 2.5, 1.5, 2.5, 0.08);

        world.strikeLightningEffect(c);
        Bukkit.getScheduler().runTaskLater(plugin, () -> world.strikeLightningEffect(c), 6L);

        Fx.playAt(plugin, c, "impact", 12.0f, 0.7f);
        for (Player p : world.getPlayers()) {
            if (p.getLocation().distanceSquared(c) > 120.0 * 120.0) {
                Fx.playTo(plugin, p, "thunder", 0.4f, 0.8f);
            }
        }

        // Druckwelle: wachsender Ring, nur 14 Ticks lang
        final double ringY = c.getY() + 0.2;
        shockwave(wave, c, ringY, radius);
    }

    private void shockwave(Particle wave, Location c, double ringY, int radius) {
        final int[] step = {0};
        final BukkitTask[] holder = new BukkitTask[1];
        holder[0] = Bukkit.getScheduler().runTaskTimer(plugin, () -> {
            step[0]++;
            if (step[0] > 14) {
                holder[0].cancel();
                return;
            }
            double ring = radius + step[0] * 1.3;
            int points = 10 + step[0] * 3;
            for (int k = 0; k < points; k++) {
                double a = (Math.PI * 2.0 * k) / points;
                Location p = new Location(world, c.getX() + Math.cos(a) * ring, ringY, c.getZ() + Math.sin(a) * ring);
                Fx.spawnNear(wave, p, 1, 0.1, 0.1, 0.1, 0.02);
            }
        }, 1L, 1L);
    }

    private void damage() {
        double dmg = plugin.getConfig().getDouble("impact.damage", 4.0);
        double radius = plugin.getConfig().getDouble("impact.damage-radius", 8.0);
        if (dmg <= 0) return;
        for (Player p : world.getNearbyPlayers(target, radius)) {
            GameMode gm = p.getGameMode();
            if (gm == GameMode.SPECTATOR || gm == GameMode.CREATIVE) continue;
            p.damage(dmg);
            Vector push = p.getLocation().toVector().subtract(target.toVector());
            if (push.lengthSquared() > 0.01) {
                push.setY(0).normalize().multiply(1.1).setY(0.6);
                p.setVelocity(push);
            }
        }
    }

    // ------------------------------------------------------------------
    // Ende
    // ------------------------------------------------------------------

    void cancelNow() {
        if (done) return;
        cancelled = true;
        if (task != null) task.cancel();
        if (rock != null) rock.remove();
        rock = null;
        if (bar != null) Bukkit.getServer().hideBossBar(bar);
        bar = null;
        finish(false, false);
    }

    private void finish(boolean retrySoon) {
        finish(retrySoon, false);
    }

    private void finish(boolean retrySoon, boolean keepCenterTicket) {
        if (done) return;
        done = true;
        long center = key(centerChunkX, centerChunkZ);
        for (long k : tickets) {
            if (keepCenterTicket && k == center) continue;
            world.removePluginChunkTicket((int) (k >> 32), (int) k, plugin);
        }
        tickets.clear();
        plugin.sequenceFinished(this, retrySoon);
    }
}
