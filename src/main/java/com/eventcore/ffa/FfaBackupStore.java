package com.eventcore.ffa;

import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.Base64;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Crash-proof storage for the inventories players owned before entering the FFA event.
 * <p>
 * One small file per player in plugins/EventCore/ffa-backups/&lt;uuid&gt;.yml, written atomically (temp file + move)
 * BEFORE anything is taken from the player. A backup is never overwritten while it exists, and it is only deleted
 * once the inventory is back in the player's hands and (if they were away) they are teleported back.
 * Two stages: FULL (inventory still has to be restored) and TELEPORT-ONLY (inventory is back, only the return
 * teleport is pending). The in-memory map mirrors the folder, so lookups on hot paths never touch the disk.
 */
public final class FfaBackupStore {

    /** Immutable snapshot. contents == null means the inventory was already restored (teleport-only stage). */
    public static final class Backup {
        public final UUID id;
        public final String name;
        public final ItemStack[] contents;
        public final int level;
        public final float exp;
        public final String world;
        public final double x, y, z;
        public final float yaw, pitch;

        public Backup(UUID id, String name, ItemStack[] contents, int level, float exp, Location origin) {
            this(id, name, contents, level, exp,
                    origin == null || origin.getWorld() == null ? null : origin.getWorld().getName(),
                    origin == null ? 0 : origin.getX(), origin == null ? 0 : origin.getY(), origin == null ? 0 : origin.getZ(),
                    origin == null ? 0 : origin.getYaw(), origin == null ? 0 : origin.getPitch());
        }

        Backup(UUID id, String name, ItemStack[] contents, int level, float exp, String world, double x, double y, double z, float yaw, float pitch) {
            this.id = id; this.name = name; this.contents = contents; this.level = level; this.exp = exp;
            this.world = world; this.x = x; this.y = y; this.z = z; this.yaw = yaw; this.pitch = pitch;
        }

        /** The exact spot the player opened the event menu at, or null when its world is gone. */
        public Location origin() {
            World w = world == null ? null : Bukkit.getWorld(world);
            return w == null ? null : new Location(w, x, y, z, yaw, pitch);
        }

        public Backup withoutInventory() { return new Backup(id, name, null, level, exp, world, x, y, z, yaw, pitch); }
    }

    private final File dir;
    private final java.util.logging.Logger log;
    private final Map<UUID, Backup> map = new ConcurrentHashMap<>();

    public FfaBackupStore(JavaPlugin pl) {
        this.dir = new File(pl.getDataFolder(), "ffa-backups");
        this.log = pl.getLogger();
        //noinspection ResultOfMethodCallIgnored
        dir.mkdirs();
    }

    public boolean has(UUID id) { return map.containsKey(id); }
    public Backup get(UUID id) { return map.get(id); }
    public int size() { return map.size(); }

    /** Reads every backup file left over from before a restart or crash. Unreadable files are kept (renamed), never deleted. */
    public void load() {
        File[] files = dir.listFiles((d, n) -> n.endsWith(".yml"));
        if (files == null) return;
        for (File f : files) {
            try {
                UUID id = UUID.fromString(f.getName().substring(0, f.getName().length() - 4));
                YamlConfiguration y = new YamlConfiguration();
                y.load(f);                                       // throws on malformed YAML (loadConfiguration would silently return an empty file)
                ItemStack[] items = null;
                String raw = y.getString("items");
                if (raw == null && y.getString("origin.world") == null)
                    throw new IllegalStateException("backup holds neither items nor a return location");
                if (raw != null) items = ItemStack.deserializeItemsFromBytes(Base64.getDecoder().decode(raw));
                map.put(id, new Backup(id, y.getString("name", "?"), items, y.getInt("level"), (float) y.getDouble("exp"),
                        y.getString("origin.world"), y.getDouble("origin.x"), y.getDouble("origin.y"), y.getDouble("origin.z"),
                        (float) y.getDouble("origin.yaw"), (float) y.getDouble("origin.pitch")));
            } catch (Throwable t) {
                File bad = new File(dir, f.getName() + ".corrupt");
                //noinspection ResultOfMethodCallIgnored
                f.renameTo(bad);
                log.severe("FFA: could not read inventory backup " + f.getName() + " (" + t + "). The file was kept as " + bad.getName() + " so the items can be recovered by hand.");
            }
        }
        if (!map.isEmpty()) log.info("FFA: " + map.size() + " inventory backup(s) are waiting to be restored when their players join.");
    }

    /** Writes the backup to disk atomically and publishes it in memory. Returns false when it could not be saved. */
    public synchronized boolean save(Backup b) {
        YamlConfiguration y = new YamlConfiguration();
        y.set("name", b.name);
        y.set("level", b.level);
        y.set("exp", (double) b.exp);
        if (b.contents != null) {
            ItemStack[] safe = new ItemStack[b.contents.length];
            for (int i = 0; i < safe.length; i++) safe[i] = b.contents[i] == null ? new ItemStack(Material.AIR) : b.contents[i];
            y.set("items", Base64.getEncoder().encodeToString(ItemStack.serializeItemsAsBytes(safe)));
        }
        if (b.world != null) {
            y.set("origin.world", b.world);
            y.set("origin.x", b.x); y.set("origin.y", b.y); y.set("origin.z", b.z);
            y.set("origin.yaw", (double) b.yaw); y.set("origin.pitch", (double) b.pitch);
        }
        File f = new File(dir, b.id + ".yml"), tmp = new File(dir, b.id + ".tmp");
        try {
            y.save(tmp);
            try { Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE); }
            catch (AtomicMoveNotSupportedException ex) { Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING); }
            map.put(b.id, b);
            return true;
        } catch (Throwable t) {
            log.severe("FFA: could not write the inventory backup of " + b.name + ": " + t);
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            return false;
        }
    }

    public synchronized void delete(UUID id) {
        map.remove(id);
        //noinspection ResultOfMethodCallIgnored
        new File(dir, id + ".yml").delete();
    }

    /** Deletes only when the stored backup is still exactly {@code expected} (a late teleport callback must never delete a newer backup). */
    public synchronized void deleteIf(UUID id, Backup expected) {
        if (map.get(id) == expected) delete(id);
    }
}
