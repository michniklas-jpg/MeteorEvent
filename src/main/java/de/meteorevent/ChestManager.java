package de.meteorevent;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.JoinConfiguration;
import net.kyori.adventure.text.minimessage.tag.resolver.Placeholder;
import org.bukkit.Bukkit;
import org.bukkit.Color;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.Particle;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.BlockDisplay;
import org.bukkit.entity.Display;
import org.bukkit.entity.Player;
import org.bukkit.entity.TextDisplay;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryCloseEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.inventory.InventoryAction;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.util.Transformation;
import org.joml.Quaternionf;
import org.joml.Vector3f;

import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;

/** Verwaltet die Meteor-Kisten: Block, Hologramm, Lichtsäule, persönliche Beute-GUIs. */
public final class ChestManager implements Listener {

    /** Eine aktive Meteor-Kiste. */
    public static final class ActiveChest {
        final Location location;
        final Material material;
        final long expiresAt;
        final Set<UUID> looted = new HashSet<>();
        final List<LootHolder> open = new ArrayList<>();
        TextDisplay hologram;
        BlockDisplay core;
        BukkitTask task;
        float angle = 0f;

        ActiveChest(Location location, Material material, long expiresAt) {
            this.location = location;
            this.material = material;
            this.expiresAt = expiresAt;
        }
    }

    /** Marker für die persönliche Beute-GUI. */
    static final class LootHolder implements InventoryHolder {
        final ActiveChest chest;
        Inventory inventory;

        LootHolder(ActiveChest chest) {
            this.chest = chest;
        }

        @Override
        public Inventory getInventory() {
            return inventory;
        }
    }

    private final MeteorEvent plugin;
    private final List<ActiveChest> active = new ArrayList<>();
    private final Random random = new Random();
    private final File file;

    ChestManager(MeteorEvent plugin) {
        this.plugin = plugin;
        this.file = new File(plugin.getDataFolder(), "chests.yml");
    }

    public boolean hasActive() {
        return !active.isEmpty();
    }

    public ActiveChest first() {
        return active.isEmpty() ? null : active.get(0);
    }

    // ------------------------------------------------------------------
    // Erstellen und Entfernen
    // ------------------------------------------------------------------

    public ActiveChest create(Location at) {
        World world = at.getWorld();
        if (world == null) return null;

        Material mat = Material.matchMaterial(plugin.getConfig().getString("chest.material", "ENDER_CHEST"));
        if (mat == null || !mat.isBlock()) mat = Material.ENDER_CHEST;
        long lifetime = Math.max(1, plugin.getConfig().getInt("chest.lifetime-minutes", 15)) * 60_000L;

        Block block = at.getBlock();
        block.setType(mat, false);
        world.addPluginChunkTicket(block.getX() >> 4, block.getZ() >> 4, plugin);

        ActiveChest c = new ActiveChest(block.getLocation(), mat, System.currentTimeMillis() + lifetime);

        Location center = block.getLocation().add(0.5, 0, 0.5);
        c.hologram = world.spawn(center.clone().add(0, 2.1, 0), TextDisplay.class, d -> {
            d.setPersistent(false);
            d.setBillboard(Display.Billboard.CENTER);
            d.setShadowed(true);
            d.setBackgroundColor(Color.fromARGB(0, 0, 0, 0));
            d.setViewRange(1.0f);
        });

        Material coreMat = Material.matchMaterial(plugin.getConfig().getString("chest.core-block", "MAGMA_BLOCK"));
        if (coreMat == null || !coreMat.isBlock()) coreMat = Material.MAGMA_BLOCK;
        final Material coreMaterial = coreMat;
        c.core = world.spawn(center.clone().add(0, 1.35, 0), BlockDisplay.class, d -> {
            d.setPersistent(false);
            d.setBlock(coreMaterial.createBlockData());
            d.setBrightness(new Display.Brightness(15, 15));
            d.setInterpolationDuration(20);
            d.setViewRange(1.0f);
            d.setGlowing(true);
            d.setGlowColorOverride(Color.ORANGE);
            d.setTransformation(coreTransform(0f));
        });

        c.task = Bukkit.getScheduler().runTaskTimer(plugin, () -> tick(c), 20L, 20L);
        active.add(c);
        tick(c);
        save();
        return c;
    }

    private Transformation coreTransform(float angle) {
        float s = 0.5f;
        Quaternionf q = new Quaternionf().rotationY(angle).rotateX(0.6f);
        Vector3f t = new Vector3f(-s / 2f, -s / 2f, -s / 2f).rotate(q);
        return new Transformation(t, q, new Vector3f(s, s, s), new Quaternionf());
    }

    public void removeAll(boolean announce) {
        for (ActiveChest c : new ArrayList<>(active)) remove(c, announce);
    }

    private void remove(ActiveChest c, boolean announce) {
        if (!active.remove(c)) return;
        if (c.task != null) c.task.cancel();

        for (LootHolder h : new ArrayList<>(c.open)) {
            if (h.inventory == null) continue;
            for (var viewer : new ArrayList<>(h.inventory.getViewers())) viewer.closeInventory();
        }
        c.open.clear();

        if (c.hologram != null) c.hologram.remove();
        if (c.core != null) c.core.remove();

        World w = c.location.getWorld();
        if (w != null) {
            Block b = c.location.getBlock();
            if (b.getType() == c.material) b.setType(Material.AIR, false);
            Location top = c.location.clone().add(0.5, 0.8, 0.5);
            Fx.spawnNear(Fx.particle(plugin, "particle-smoke", "LARGE_SMOKE"), top, 25, 0.4, 0.4, 0.4, 0.03);
            if (announce) Fx.playAt(plugin, top, "expire", 1.5f, 1.0f);
            w.removePluginChunkTicket(c.location.getBlockX() >> 4, c.location.getBlockZ() >> 4, plugin);
        }
        if (announce) Bukkit.getServer().sendMessage(plugin.msg("chest-expired"));
        save();
    }

    private void tick(ActiveChest c) {
        long left = c.expiresAt - System.currentTimeMillis();
        if (left <= 0) {
            remove(c, true);
            return;
        }

        if (c.hologram != null && c.hologram.isValid()) {
            long s = left / 1000L;
            String time = String.format("%d:%02d", s / 60L, s % 60L);
            List<Component> lines = new ArrayList<>();
            for (String line : plugin.getConfig().getStringList("hologram.lines")) {
                lines.add(MeteorEvent.MM.deserialize(line,
                        Placeholder.unparsed("time", time),
                        Placeholder.unparsed("looted", String.valueOf(c.looted.size()))));
            }
            c.hologram.text(Component.join(JoinConfiguration.newlines(), lines));
        }

        if (c.core != null && c.core.isValid()) {
            c.angle += (float) (Math.PI / 2.0);
            c.core.setInterpolationDelay(0);
            c.core.setInterpolationDuration(20);
            c.core.setTransformation(coreTransform(c.angle));
        }

        if (plugin.getConfig().getBoolean("chest.beam", true)) {
            Particle beam = Fx.particle(plugin, "particle-beam", "END_ROD");
            int height = Math.max(5, Math.min(120, plugin.getConfig().getInt("chest.beam-height", 40)));
            Location base = c.location.clone().add(0.5, 1.0, 0.5);
            for (int i = 0; i < height; i += 2) {
                Fx.spawn(beam, base.clone().add(0, i, 0), 1, 0.05, 0.0, 0.05, 0.0);
            }
        }
    }

    // ------------------------------------------------------------------
    // Speichern (Reste nach Absturz entfernen)
    // ------------------------------------------------------------------

    private void save() {
        YamlConfiguration y = new YamlConfiguration();
        List<String> list = new ArrayList<>();
        for (ActiveChest c : active) {
            World w = c.location.getWorld();
            if (w == null) continue;
            list.add(w.getName() + ";" + c.location.getBlockX() + ";" + c.location.getBlockY() + ";"
                    + c.location.getBlockZ() + ";" + c.material.name());
        }
        y.set("chests", list);
        try {
            plugin.getDataFolder().mkdirs();
            y.save(file);
        } catch (IOException ex) {
            plugin.getLogger().warning("Konnte chests.yml nicht speichern: " + ex.getMessage());
        }
    }

    /** Entfernt Kisten, die nach einem Absturz noch in der Welt stehen. */
    public void cleanupLeftovers() {
        if (!file.exists()) return;
        YamlConfiguration y = YamlConfiguration.loadConfiguration(file);
        for (String s : y.getStringList("chests")) {
            String[] p = s.split(";");
            if (p.length < 5) continue;
            World w = Bukkit.getWorld(p[0]);
            Material m = Material.matchMaterial(p[4]);
            if (w == null || m == null) continue;
            try {
                Block b = w.getBlockAt(Integer.parseInt(p[1]), Integer.parseInt(p[2]), Integer.parseInt(p[3]));
                if (b.getType() == m) b.setType(Material.AIR, false);
            } catch (NumberFormatException ignored) {
            }
        }
        file.delete();
    }

    // ------------------------------------------------------------------
    // Interaktion
    // ------------------------------------------------------------------

    private ActiveChest find(Block b) {
        if (b == null) return null;
        for (ActiveChest c : active) {
            if (c.location.getWorld() != null && c.location.getWorld().equals(b.getWorld())
                    && c.location.getBlockX() == b.getX() && c.location.getBlockY() == b.getY()
                    && c.location.getBlockZ() == b.getZ()) {
                return c;
            }
        }
        return null;
    }

    @EventHandler(priority = EventPriority.HIGH)
    public void onInteract(PlayerInteractEvent e) {
        if (e.getAction() != Action.RIGHT_CLICK_BLOCK) return;
        ActiveChest c = find(e.getClickedBlock());
        if (c == null) return;

        e.setCancelled(true);
        if (e.getHand() != EquipmentSlot.HAND) return;
        open(e.getPlayer(), c);
    }

    @EventHandler(priority = EventPriority.HIGH)
    public void onBreak(BlockBreakEvent e) {
        if (find(e.getBlock()) != null) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onEntityExplode(EntityExplodeEvent e) {
        e.blockList().removeIf(b -> find(b) != null);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBlockExplode(BlockExplodeEvent e) {
        e.blockList().removeIf(b -> find(b) != null);
    }

    private void open(Player player, ActiveChest c) {
        if (!player.hasPermission("meteor.loot")) {
            player.sendMessage(plugin.msg("no-permission"));
            return;
        }
        if (!c.looted.add(player.getUniqueId())) {
            player.sendMessage(plugin.msg("already-looted"));
            return;
        }

        List<LootManager.Drop> drops = plugin.loot().roll();

        LootHolder holder = new LootHolder(c);
        Component title = plugin.msg("loot-title");
        holder.inventory = Bukkit.createInventory(holder, 27, title);

        List<Integer> slots = new ArrayList<>();
        for (int i = 0; i < 27; i++) slots.add(i);
        Collections.shuffle(slots, random);

        int i = 0;
        for (LootManager.Drop d : drops) {
            if (i >= slots.size()) break;
            holder.inventory.setItem(slots.get(i++), d.item());
            if (d.broadcast()) {
                Bukkit.getServer().sendMessage(plugin.msg("rare-drop",
                        MeteorEvent.ph("player", player.getName()),
                        Placeholder.component("item", d.item().displayName())));
                Fx.playAll(plugin, "loot-rare", 0.5f, 1.2f);
            }
        }

        c.open.add(holder);
        Fx.playTo(plugin, player, "loot-open", 1.0f, 1.0f);
        player.openInventory(holder.inventory);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onClick(InventoryClickEvent e) {
        Inventory top = e.getView().getTopInventory();
        if (!(top.getHolder() instanceof LootHolder)) return;

        if (e.getClickedInventory() != null && e.getClickedInventory().equals(top)) {
            e.setCancelled(true);
            ItemStack stack = e.getCurrentItem();
            if (stack == null || stack.getType().isAir()) return;
            if (!(e.getWhoClicked() instanceof Player player)) return;

            Map<Integer, ItemStack> left = player.getInventory().addItem(stack.clone());
            if (left.isEmpty()) {
                top.setItem(e.getSlot(), null);
            } else {
                top.setItem(e.getSlot(), left.values().iterator().next());
            }
            return;
        }
        // Schnell-Verschieben oder Sammeln würde aus/in die Beute-GUI greifen
        if (e.isShiftClick() || e.getAction() == InventoryAction.COLLECT_TO_CURSOR) {
            e.setCancelled(true);
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onDrag(InventoryDragEvent e) {
        Inventory top = e.getView().getTopInventory();
        if (!(top.getHolder() instanceof LootHolder)) return;
        int size = top.getSize();
        for (int slot : e.getRawSlots()) {
            if (slot < size) {
                e.setCancelled(true);
                return;
            }
        }
    }

    @EventHandler
    public void onClose(InventoryCloseEvent e) {
        Inventory inv = e.getInventory();
        if (!(inv.getHolder() instanceof LootHolder holder)) return;
        if (!(e.getPlayer() instanceof Player player)) return;

        holder.chest.open.remove(holder);
        for (int i = 0; i < inv.getSize(); i++) {
            ItemStack stack = inv.getItem(i);
            if (stack == null || stack.getType().isAir()) continue;
            inv.setItem(i, null);
            for (ItemStack rest : player.getInventory().addItem(stack).values()) {
                player.getWorld().dropItemNaturally(player.getLocation(), rest);
            }
        }
    }
}
