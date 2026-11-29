package de.meteorevent;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Particle;
import org.bukkit.SoundCategory;
import org.bukkit.World;
import org.bukkit.entity.Player;

/** Kleine Helfer für Partikel und Sounds. Namen kommen aus der Config, damit nichts versionsabhängig kompiliert wird. */
final class Fx {

    private Fx() {
    }

    static Particle particle(MeteorEvent plugin, String key, String fallback) {
        String name = plugin.getConfig().getString("effects." + key, fallback);
        try {
            return Particle.valueOf(name.toUpperCase());
        } catch (IllegalArgumentException ex) {
            try {
                return Particle.valueOf(fallback);
            } catch (IllegalArgumentException ex2) {
                return null;
            }
        }
    }

    /** Partikel, weit sichtbar (force), ohne Daten. */
    static void spawn(Particle p, Location l, int count, double dx, double dy, double dz, double speed) {
        if (p == null || l.getWorld() == null) return;
        try {
            l.getWorld().spawnParticle(p, l, count, dx, dy, dz, speed, null, true);
        } catch (IllegalArgumentException ignored) {
            // Partikel braucht Zusatzdaten - dann einfach überspringen
        }
    }

    /** Partikel nur für Spieler in der Nähe (günstiger). */
    static void spawnNear(Particle p, Location l, int count, double dx, double dy, double dz, double speed) {
        if (p == null || l.getWorld() == null) return;
        try {
            l.getWorld().spawnParticle(p, l, count, dx, dy, dz, speed);
        } catch (IllegalArgumentException ignored) {
        }
    }

    static String sound(MeteorEvent plugin, String key) {
        return plugin.getConfig().getString("sounds." + key, "");
    }

    static void playAt(MeteorEvent plugin, Location l, String key, float volume, float pitch) {
        String s = sound(plugin, key);
        if (s.isEmpty() || l.getWorld() == null) return;
        l.getWorld().playSound(l, s, SoundCategory.MASTER, volume, pitch);
    }

    static void playTo(MeteorEvent plugin, Player p, String key, float volume, float pitch) {
        String s = sound(plugin, key);
        if (s.isEmpty()) return;
        p.playSound(p.getLocation(), s, SoundCategory.MASTER, volume, pitch);
    }

    static void playAll(MeteorEvent plugin, String key, float volume, float pitch) {
        for (Player p : Bukkit.getOnlinePlayers()) playTo(plugin, p, key, volume, pitch);
    }

    static void playWorld(MeteorEvent plugin, World w, String key, float volume, float pitch) {
        for (Player p : w.getPlayers()) playTo(plugin, p, key, volume, pitch);
    }
}
