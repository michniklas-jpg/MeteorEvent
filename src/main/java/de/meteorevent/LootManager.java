package de.meteorevent;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.TextDecoration;
import org.bukkit.NamespacedKey;
import org.bukkit.Material;
import org.bukkit.Registry;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.LivingEntity;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.Bukkit;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.RecipeChoice;
import org.bukkit.inventory.ShapelessRecipe;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;

/** Loot-Tabelle, Custom-Items und deren Fähigkeiten. */
public final class LootManager implements Listener {

    public record Drop(ItemStack item, boolean broadcast) {
    }

    private record Entry(Material material, String custom, double chance, int min, int max, boolean broadcast) {
    }

    private record Custom(String id, Material material, String name, List<String> lore,
                          Map<String, Integer> enchants, boolean glow, boolean unbreakable,
                          String ability, int abilitySeconds) {
    }

    private final MeteorEvent plugin;
    private final NamespacedKey idKey;
    private final Random random = new Random();
    private final List<Entry> entries = new ArrayList<>();
    private final Map<String, Custom> customs = new LinkedHashMap<>();

    LootManager(MeteorEvent plugin) {
        this.plugin = plugin;
        this.idKey = new NamespacedKey(plugin, "meteor_item");
    }

    private final List<NamespacedKey> recipeKeys = new ArrayList<>();

    public void unregisterRecipes() {
        for (NamespacedKey k : recipeKeys) Bukkit.removeRecipe(k);
        recipeKeys.clear();
    }

    private void registerRecipes() {
        unregisterRecipes();
        ConfigurationSection rs = plugin.getConfig().getConfigurationSection("recipes");
        if (rs == null) return;
        ItemStack fragment = createCustom("meteor_fragment", 1);
        ItemStack core = createCustom("meteor_core", 1);
        for (String id : rs.getKeys(false)) {
            ConfigurationSection s = rs.getConfigurationSection(id);
            if (s == null) continue;
            ItemStack result = createCustom(id, 1);
            Material base = Material.matchMaterial(s.getString("base", ""));
            int frags = Math.max(0, s.getInt("fragments", 4));
            int cores = Math.max(0, s.getInt("cores", 1));
            if (result == null || base == null || (frags > 0 && fragment == null)
                    || (cores > 0 && core == null) || 1 + frags + cores > 9) {
                plugin.getLogger().warning("Rezept '" + id + "' ist ungültig und wird übersprungen.");
                continue;
            }
            NamespacedKey key = new NamespacedKey(plugin, "recipe_" + id.toLowerCase());
            ShapelessRecipe recipe = new ShapelessRecipe(key, result);
            recipe.addIngredient(base);
            for (int i = 0; i < frags; i++) recipe.addIngredient(new RecipeChoice.ExactChoice(fragment));
            for (int i = 0; i < cores; i++) recipe.addIngredient(new RecipeChoice.ExactChoice(core));
            Bukkit.removeRecipe(key);
            if (Bukkit.addRecipe(recipe)) recipeKeys.add(key);
        }
    }

    public void reload() {
        entries.clear();
        customs.clear();

        ConfigurationSection items = plugin.getConfig().getConfigurationSection("items");
        if (items != null) {
            for (String id : items.getKeys(false)) {
                ConfigurationSection s = items.getConfigurationSection(id);
                if (s == null) continue;
                Material mat = Material.matchMaterial(s.getString("material", "STONE"));
                if (mat == null || mat.isAir()) {
                    plugin.getLogger().warning("Item '" + id + "': ungültiges Material.");
                    continue;
                }
                Map<String, Integer> ench = new LinkedHashMap<>();
                ConfigurationSection es = s.getConfigurationSection("enchants");
                if (es != null) {
                    for (String k : es.getKeys(false)) ench.put(k, es.getInt(k, 1));
                }
                customs.put(id.toLowerCase(), new Custom(id.toLowerCase(), mat,
                        s.getString("name", id), s.getStringList("lore"), ench,
                        s.getBoolean("glow", false), s.getBoolean("unbreakable", false),
                        s.getString("ability", "").toUpperCase(), s.getInt("ability-seconds", 5)));
            }
        }

        ConfigurationSection loot = plugin.getConfig().getConfigurationSection("loot.entries");
        if (loot != null) {
            for (String k : loot.getKeys(false)) {
                ConfigurationSection s = loot.getConfigurationSection(k);
                if (s == null) continue;
                double chance = s.getDouble("chance", 0);
                int min = Math.max(1, s.getInt("min", 1));
                int max = Math.max(min, s.getInt("max", min));
                boolean bc = s.getBoolean("broadcast", false);
                String custom = s.getString("custom");
                if (custom != null) {
                    if (!customs.containsKey(custom.toLowerCase())) {
                        plugin.getLogger().warning("Loot '" + k + "': Custom-Item '" + custom + "' existiert nicht.");
                        continue;
                    }
                    entries.add(new Entry(null, custom.toLowerCase(), chance, min, max, bc));
                } else {
                    Material mat = Material.matchMaterial(s.getString("material", ""));
                    if (mat == null || mat.isAir()) {
                        plugin.getLogger().warning("Loot '" + k + "': ungültiges Material.");
                        continue;
                    }
                    entries.add(new Entry(mat, null, chance, min, max, bc));
                }
            }
        }
        // seltene Einträge zuerst, damit sie bei der Obergrenze nie herausfallen
        entries.sort(Comparator.comparingDouble(Entry::chance));
        registerRecipes();
    }

    public Set<String> customIds() {
        return Collections.unmodifiableSet(customs.keySet());
    }

    // ------------------------------------------------------------------
    // Würfeln
    // ------------------------------------------------------------------

    public List<Drop> roll() {
        int maxItems = Math.max(1, Math.min(27, plugin.getConfig().getInt("loot.max-items", 14)));
        int minItems = Math.max(0, Math.min(maxItems, plugin.getConfig().getInt("loot.min-items", 5)));

        List<Drop> out = new ArrayList<>();
        for (Entry e : entries) {
            if (out.size() >= maxItems) break;
            if (random.nextDouble() * 100.0 < e.chance()) {
                Drop d = make(e);
                if (d != null) out.add(d);
            }
        }

        double total = 0;
        for (Entry e : entries) total += Math.max(0.0, e.chance());
        int guard = 0;
        while (out.size() < minItems && total > 0 && guard++ < 60) {
            double pick = random.nextDouble() * total;
            for (Entry e : entries) {
                pick -= Math.max(0.0, e.chance());
                if (pick <= 0) {
                    Drop d = make(e);
                    if (d != null) out.add(d);
                    break;
                }
            }
        }
        Collections.shuffle(out, random);
        return out;
    }

    private Drop make(Entry e) {
        int amount = e.min() + (e.max() > e.min() ? random.nextInt(e.max() - e.min() + 1) : 0);
        ItemStack item;
        if (e.custom() != null) {
            item = createCustom(e.custom(), amount);
        } else {
            item = new ItemStack(e.material(), Math.min(amount, e.material().getMaxStackSize()));
        }
        return item == null ? null : new Drop(item, e.broadcast());
    }

    // ------------------------------------------------------------------
    // Custom-Items
    // ------------------------------------------------------------------

    public ItemStack createCustom(String id, int amount) {
        Custom c = customs.get(id.toLowerCase());
        if (c == null) return null;

        ItemStack item = new ItemStack(c.material(), Math.max(1, Math.min(amount, c.material().getMaxStackSize())));
        ItemMeta meta = item.getItemMeta();
        if (meta == null) return item;

        meta.displayName(MeteorEvent.MM.deserialize(c.name()).decoration(TextDecoration.ITALIC, false));
        List<Component> lore = new ArrayList<>();
        for (String line : c.lore()) {
            lore.add(MeteorEvent.MM.deserialize(line).decoration(TextDecoration.ITALIC, false));
        }
        if (!lore.isEmpty()) meta.lore(lore);

        for (Map.Entry<String, Integer> en : c.enchants().entrySet()) {
            Enchantment enchantment = Registry.ENCHANTMENT.get(NamespacedKey.minecraft(en.getKey().toLowerCase()));
            if (enchantment != null) meta.addEnchant(enchantment, en.getValue(), true);
            else plugin.getLogger().warning("Unbekannte Verzauberung: " + en.getKey());
        }
        if (c.unbreakable()) meta.setUnbreakable(true);
        if (c.glow()) meta.setEnchantmentGlintOverride(true);
        meta.getPersistentDataContainer().set(idKey, PersistentDataType.STRING, c.id());
        item.setItemMeta(meta);
        return item;
    }

    private String idOf(ItemStack item) {
        if (item == null || !item.hasItemMeta()) return null;
        return item.getItemMeta().getPersistentDataContainer().get(idKey, PersistentDataType.STRING);
    }

    // ------------------------------------------------------------------
    // Fähigkeiten
    // ------------------------------------------------------------------

    private static final Map<java.util.UUID, Long> shockCooldown = new HashMap<>();

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onHit(EntityDamageByEntityEvent e) {
        if (!(e.getDamager() instanceof Player player)) return;
        if (!(e.getEntity() instanceof LivingEntity target)) return;

        String id = idOf(player.getInventory().getItemInMainHand());
        if (id == null) return;
        Custom c = customs.get(id);
        if (c == null || c.ability().isEmpty()) return;

        if (c.ability().equals("IGNITE")) {
            target.setFireTicks(Math.max(target.getFireTicks(), c.abilitySeconds() * 20));
            Fx.spawnNear(Fx.particle(plugin, "particle-trail", "FLAME"),
                    target.getLocation().add(0, 1, 0), 12, 0.3, 0.5, 0.3, 0.02);
        } else if (c.ability().equals("SHOCK")) {
            long now = System.currentTimeMillis();
            Long last = shockCooldown.get(player.getUniqueId());
            if (last != null && now - last < 1500L) return;
            if (random.nextInt(100) < 15) {
                shockCooldown.put(player.getUniqueId(), now);
                target.getWorld().strikeLightningEffect(target.getLocation());
                e.setDamage(e.getDamage() + 4.0);
            }
        }
    }
}
