package com.eventcore.ffa;

import com.eventcore.EventCorePlugin;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataType;

import java.io.File;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * Admin-made kits for the FFA event, stored in plugins/EventCore/ffa-kits.yml.
 * A kit is a snapshot of an inventory (storage, armor, offhand, same slot order as PlayerInventory#getContents).
 * Every item handed to a player is a fresh clone carrying a hidden marker (PDC), so kit items can always be recognised
 * and swept, and the stored kit can never be altered by what players do with their copies.
 */
public final class FfaKitManager {
    private static final Pattern NAME = Pattern.compile("[a-z0-9_-]{1,24}");

    private final EventCorePlugin pl;
    private final File file;
    private final NamespacedKey tag;
    private final Map<String, ItemStack[]> kits = new ConcurrentHashMap<>();

    public FfaKitManager(EventCorePlugin pl) {
        this.pl = pl;
        this.file = new File(pl.getDataFolder(), "ffa-kits.yml");
        this.tag = new NamespacedKey(pl, "ffa_kit_item");
    }

    public static String normalize(String name) { return name == null ? "" : name.trim().toLowerCase(Locale.ROOT); }
    public static boolean validName(String name) { return NAME.matcher(normalize(name)).matches(); }

    public synchronized void load() {
        kits.clear();
        if (!file.exists()) return;
        YamlConfiguration y = YamlConfiguration.loadConfiguration(file);
        var sec = y.getConfigurationSection("kits");
        if (sec == null) return;
        for (String k : sec.getKeys(false)) {
            try {
                String raw = sec.getString(k + ".items");
                if (raw != null) kits.put(k, ItemStack.deserializeItemsFromBytes(Base64.getDecoder().decode(raw)));
            } catch (Throwable t) {
                pl.getLogger().warning("FFA: kit '" + k + "' could not be read: " + t);
            }
        }
    }

    private synchronized boolean write() {
        YamlConfiguration y = new YamlConfiguration();
        for (Map.Entry<String, ItemStack[]> e : kits.entrySet())
            y.set("kits." + e.getKey() + ".items", Base64.getEncoder().encodeToString(ItemStack.serializeItemsAsBytes(e.getValue())));
        File tmp = new File(file.getParentFile(), file.getName() + ".tmp");
        try {
            y.save(tmp);                                              // temp file + move: a crash mid-write can never leave a truncated kit file
            try { Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE); }
            catch (AtomicMoveNotSupportedException ex) { Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING); }
            return true;
        } catch (Throwable t) {
            //noinspection ResultOfMethodCallIgnored
            tmp.delete();
            pl.getLogger().severe("FFA: could not save ffa-kits.yml: " + t);
            return false;
        }
    }

    public boolean exists(String name) { return kits.containsKey(normalize(name)); }
    public List<String> names() { List<String> l = new ArrayList<>(kits.keySet()); Collections.sort(l); return l; }

    /** Saves a snapshot of the given inventory contents as a kit (replacing a kit of the same name). Returns false when empty or unsaved. */
    public boolean create(String name, ItemStack[] contents) {
        ItemStack[] snap = new ItemStack[contents.length];
        boolean any = false;
        for (int i = 0; i < contents.length; i++) {
            ItemStack it = contents[i];
            if (it == null || it.getType().isAir()) { snap[i] = new ItemStack(Material.AIR); continue; }
            ItemStack c = it.clone();
            c.editMeta(m -> m.getPersistentDataContainer().remove(tag));
            snap[i] = c;
            any = true;
        }
        if (!any) return false;
        kits.put(normalize(name), snap);
        return write();
    }

    public boolean delete(String name) {
        boolean had = kits.remove(normalize(name)) != null;
        if (had) write();
        return had;
    }

    /** Fresh, marked clones of a kit, ready for PlayerInventory#setContents. Null when the kit does not exist. */
    public ItemStack[] tagged(String name) {
        ItemStack[] src = kits.get(normalize(name));
        if (src == null) return null;
        ItemStack[] out = new ItemStack[src.length];
        for (int i = 0; i < src.length; i++) {
            ItemStack it = src[i];
            if (it == null || it.getType().isAir()) continue;
            ItemStack c = it.clone();
            c.editMeta(m -> m.getPersistentDataContainer().set(tag, PersistentDataType.BYTE, (byte) 1));
            out[i] = c;
        }
        return out;
    }

    public boolean isKitItem(ItemStack it) {
        if (it == null || it.getType().isAir() || !it.hasItemMeta()) return false;
        return it.getItemMeta().getPersistentDataContainer().has(tag, PersistentDataType.BYTE);
    }

    public int itemCount(String name) {
        ItemStack[] k = kits.get(normalize(name));
        int n = 0;
        if (k != null) for (ItemStack it : k) if (it != null && !it.getType().isAir()) n++;
        return n;
    }
}
