package com.eventcore.ritual;

import com.eventcore.EventCorePlugin;
import com.eventcore.util.*;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import net.kyori.adventure.bossbar.BossBar;
import net.kyori.adventure.text.Component;
import org.bukkit.*;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.*;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.player.PlayerArmorStandManipulateEvent;
import org.bukkit.event.player.PlayerInteractAtEntityEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.util.Transformation;
import org.joml.AxisAngle4f;
import org.joml.Vector3f;

import java.io.File;
import java.io.IOException;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/** Native port of RitualCreator.sk: several rituals can run at once (rituals.yml max-concurrent), each with a spinning glowing item, timer, bossbar and particle rings. */
public final class RitualManager implements Listener {

    /** The running ritual. */
    private final class Ritual {
        final UUID id;
        final int no = nextNo.incrementAndGet();         // short number used by /ritual stop|finish <no>
        final long startedAt = System.currentTimeMillis();
        volatile boolean closed;                          // completed / stopped: no further saves may recreate its file
        final Object fileLock = new Object();
        final ItemStack item;
        final Location loc;
        final String starter;
        final int total;
        volatile int remaining;
        String plainName;
        Component displayName;
        ItemDisplay display;
        Entity nameText, timerText;
        BossBar bar;
        ScheduledTask spin, particles, countdown, watchdog;
        boolean ticketed;
        float yaw;
        final String palette = currentPalette();
        String lastTimer = "";
        long cycle;

        Ritual(UUID id, ItemStack item, Location loc, int seconds, String starter) {
            this.id = id;
            this.item = item; this.loc = loc; this.starter = starter; this.total = seconds; this.remaining = seconds;
            ItemMetaName();
        }

        private void ItemMetaName() {
            var meta = item.getItemMeta();
            if (meta != null && meta.hasDisplayName()) {
                displayName = meta.displayName();
                plainName = Text.plain(displayName);
            } else {
                plainName = Util.pretty(item.getType());
                displayName = pl.text.render(cfgMsg("ritual.unnamed-format", "<#FFD54A>{item}</#FFD54A>"), Text.ph("item", plainName));
            }
        }

        Map<String, Object> ph() {
            return Text.ph("item", plainName, "item_display", displayName, "player", starter,
                    "world", loc.getWorld().getName(), "x", Math.round(loc.getX()), "y", Math.round(loc.getY()),
                    "z", Math.round(loc.getZ()), "time", Util.mmss(remaining), "minutes", total / 60);
        }

        /** Keeps the ritual's chunk loaded: non-persistent displays vanish with their chunk, which looked like the ritual stopping. */
        void holdChunk() {
            if (ticketed || !rc().getBoolean("keep-chunk-loaded", true)) return;
            try { ticketAdd(loc); ticketed = true; } catch (Throwable ex) { pl.getLogger().warning("ritual chunk ticket: " + ex); }
        }

        void releaseChunk() {
            if (!ticketed) return;
            ticketed = false;
            try { ticketRemove(loc); } catch (Throwable ignored) { }
        }

        void spawn() {
            holdChunk();
            World w = loc.getWorld();
            ConfigurationSection e = rc().getConfigurationSection("entities");
            double dh = e.getDouble("display.height", 1.5);
            display = w.spawn(loc.clone().add(0, dh, 0), ItemDisplay.class, d -> {
                d.setItemStack(item);
                d.setGlowing(e.getBoolean("display.glowing", true));
                d.setPersistent(false);
                d.setBillboard(Display.Billboard.FIXED);
                d.setItemDisplayTransform(ItemDisplay.ItemDisplayTransform.valueOf(
                        e.getString("display.transform", "NONE").toUpperCase(Locale.ROOT)));
                float sc = (float) e.getDouble("display.scale", 1.0);
                d.setTransformation(new Transformation(new Vector3f(), new AxisAngle4f(), new Vector3f(sc, sc, sc),
                        e.getBoolean("display.upright", true) ? ItemPose.upright(item) : new AxisAngle4f()));
                try { d.setTeleportDuration(1); } catch (Throwable ignored) { }
                d.getPersistentDataContainer().set(KEY, PersistentDataType.BYTE, (byte) 1);
            });
            String gc = e.getString("display.glow-color", "");
            if (!gc.isBlank()) {
                try { display.setGlowColorOverride(Color.fromRGB(Integer.parseInt(gc.replace("#", ""), 16))); } catch (Exception ignored) { }
            }
            String mode = e.getString("text-mode", "ARMOR_STAND");
            nameText = spawnText(loc.clone().add(0, e.getDouble("item-name.height", 2.275), 0), nameComponent(), mode);
            timerText = spawnText(loc.clone().add(0, e.getDouble("timer.height", 2.0), 0), timerComponent(), mode);
        }

        Component nameComponent() {
            return pl.text.render(cfgMsg("ritual.name-text", "{item_display}"), ph());
        }

        Component timerComponent() { return pl.text.render(cfgMsg("ritual.timer-text", "<#FF5555>({time} left)</#FF5555>"), ph()); }

        Entity spawnText(Location l, Component c, String mode) {
            World w = l.getWorld();
            if (mode.equalsIgnoreCase("TEXT_DISPLAY")) {
                return w.spawn(l, TextDisplay.class, t -> {
                    t.text(c); t.setBillboard(Display.Billboard.CENTER); t.setPersistent(false);
                    t.setBackgroundColor(Color.fromARGB(0, 0, 0, 0));
                    t.getPersistentDataContainer().set(KEY, PersistentDataType.BYTE, (byte) 1);
                });
            }
            return w.spawn(l, ArmorStand.class, a -> {
                a.setInvisible(true); a.setMarker(true); a.setSmall(true); a.setGravity(false);
                a.setCustomNameVisible(true); a.customName(c); a.setPersistent(false); a.setInvulnerable(true);
                a.getPersistentDataContainer().set(KEY, PersistentDataType.BYTE, (byte) 1);
            });
        }

        void setText(Entity e, Component c) {
            if (e instanceof TextDisplay t) t.text(c); else if (e != null) e.customName(c);
        }

        void startTasks() {
            startVisuals();
            countdown = pl.sched.globalTimer(t -> {
                if (rituals.get(id) != this) { t.cancel(); return; }
                try {
                    remaining--;
                    updateBar(this);
                    if (remaining > 0 && remaining % Math.max(1, rc().getInt("persistence.save-interval-seconds", 10)) == 0) save(this);
                } catch (Throwable ex) { pl.getLogger().warning("ritual countdown: " + ex); }
                if (remaining <= 0) { try { complete(this); } catch (Throwable ex) { pl.getLogger().warning("ritual complete: " + ex); } }
            }, 20, 20);
            // watchdog: if the display / texts were removed (chunk unload, /kill, another plugin) the ritual is rebuilt in place
            watchdog = pl.sched.regionTimer(loc, t -> {
                if (rituals.get(id) != this) { t.cancel(); return; }
                try { repair(); } catch (Throwable ex) { pl.getLogger().warning("ritual repair: " + ex); }
            }, 20, 20);
        }

        /** The spinning item, the timer text and the sigil particles (all tied to the display entity). */
        void startVisuals() {
            int spinIv = Math.max(1, rc().getInt("rotation.interval-ticks", 1));
            double speed = rc().getDouble("rotation.degrees-per-tick", 3.0) * spinIv;
            boolean rot = rc().getBoolean("rotation.enabled", true);
            spin = pl.sched.entityTimer(display, t -> {
                try {
                    if (rot) { yaw = (float) ((yaw + speed) % 360); display.setRotation(yaw, 0f); }
                    String ts = Util.mmss(remaining);
                    if (!ts.equals(lastTimer)) { lastTimer = ts; setText(timerText, timerComponent()); }
                } catch (Throwable ex) { pl.getLogger().warning("ritual spin: " + ex); }
            }, () -> { }, 1, spinIv);
            if (rc().getBoolean("particles.enabled", true)) {
                // the sigil from RitualCreator.sk: layers of the palette that was active when the ritual started
                List<ParticleEngine.Layer> layers = pl.particles.read(rc().getConfigurationSection("particles.palettes." + palette + ".layers"));
                Location center = loc.clone().add(0, rc().getDouble("particles.height", 2.325), 0);
                double view = Math.max(1.0, rc().getDouble("particles.view-distance", 32.0));
                particles = pl.sched.entityTimer(display, t -> {
                    try {
                        // only draw while a player can see it
                        if (center.getWorld().getNearbyPlayers(center, view).isEmpty()) return;
                        pl.particles.playMaybeAsync(center, layers, cycle++);
                    } catch (Throwable ex) { pl.getLogger().warning("ritual particles: " + ex); }
                }, () -> { }, 1, Math.max(1, rc().getInt("particles.interval-ticks", 4)));
            }
        }

        void repair() {
            holdChunk();
            boolean bad = display == null || !display.isValid() || nameText == null || !nameText.isValid() || timerText == null || !timerText.isValid();
            if (!bad) return;
            Sched.cancel(spin); Sched.cancel(particles);
            removeEntities();
            lastTimer = "";
            spawn();
            startVisuals();
            pl.getLogger().info("Ritual entities were missing and have been restored.");
        }

        void cancelTasks() { Sched.cancel(spin); Sched.cancel(particles); Sched.cancel(countdown); Sched.cancel(watchdog); }

        void removeEntities() {
            for (Entity e : new Entity[]{display, nameText, timerText}) if (e != null && e.isValid()) e.remove();
        }

        void cleanup() { removeEntities(); releaseChunk(); }
    }

    private final EventCorePlugin pl;
    private final NamespacedKey KEY;
    private final Map<UUID, Ritual> rituals = new ConcurrentHashMap<>();
    private final AtomicInteger nextNo = new AtomicInteger();
    private final Map<String, Integer> tickets = new HashMap<>();   // chunk -> number of rituals holding it
    private final File ritualDir;
    private final File legacyFile;

    public RitualManager(EventCorePlugin pl) {
        this.pl = pl;
        this.KEY = new NamespacedKey(pl, "ritual_entity");
        File data = new File(pl.getDataFolder(), "data");
        this.ritualDir = new File(data, "rituals");
        this.legacyFile = new File(data, "ritual.yml");        // the single-ritual save of older versions: migrated on enable
    }

    private ConfigurationSection rc() { return pl.cfg.rituals(); }
    private String cfgMsg(String path, String def) { return pl.cfg.messages().getString(path, def); }
    private Component m(String path, Map<String, Object> ph) { return pl.msgMap(path, ph); }

    // ---------- how many rituals ----------
    /** True while at least one ritual is running. */
    public boolean active() { return !rituals.isEmpty(); }
    public int count() { return rituals.size(); }
    /** rituals.yml max-concurrent: how many may run at once (0 or less = unlimited). */
    public int maxConcurrent() { return rc().getInt("max-concurrent", 5); }
    public boolean canStart() { int max = maxConcurrent(); return max <= 0 || rituals.size() < max; }

    /** Claims a slot atomically, so two admins starting at the same moment can never exceed the limit. */
    private boolean register(Ritual r) {
        synchronized (rituals) {
            if (!canStart()) return false;
            rituals.put(r.id, r);
            return true;
        }
    }

    public int minutes() { return clampMin(rc().getInt("time.minutes", 15)); }
    private int clampMin(int v) { return Math.max(rc().getInt("time.min", 1), Math.min(rc().getInt("time.max", 60), v)); }
    public int minMinutes() { return rc().getInt("time.min", 1); }
    public int maxMinutes() { return rc().getInt("time.max", 60); }
    public void setMinutes(int v) {
        pl.cfg.rituals().set("time.minutes", clampMin(v));
        pl.sched.async(() -> pl.cfg.save("rituals"));
    }

    // ---------- particle palette (nether star in the GUI) ----------
    public List<String> paletteList() { return paletteCycle(); }
    public String paletteLabel(String n) { return rc().getString("particles.palettes." + n + ".label", n); }
    public String paletteColor(String n) { return rc().getString("particles.palettes." + n + ".color", "#ffffff"); }

    private List<String> paletteCycle() {
        List<String> c = new ArrayList<>(rc().getStringList("particles.cycle"));
        c.removeIf(n -> rc().getConfigurationSection("particles.palettes." + n) == null);
        // every palette defined in rituals.yml is selectable, even if an older cycle list does not mention it
        ConfigurationSection all = rc().getConfigurationSection("particles.palettes");
        if (all != null) for (String n : all.getKeys(false)) if (!c.contains(n)) c.add(n);
        if (c.isEmpty()) c.add("gold");
        return c;
    }

    public String currentPalette() {
        String p = rc().getString("particles.palette", "gold");
        return rc().getConfigurationSection("particles.palettes." + p) != null ? p : paletteCycle().get(0);
    }

    public String paletteLabel() { return rc().getString("particles.palettes." + currentPalette() + ".label", currentPalette()); }
    public String paletteColor() { return rc().getString("particles.palettes." + currentPalette() + ".color", "#d8b04a"); }

    /** Next palette in particles.cycle; saved to rituals.yml. */
    public String cyclePalette() {
        List<String> c = paletteCycle();
        String next = c.get((Math.max(0, c.indexOf(currentPalette())) + 1) % c.size());
        pl.cfg.rituals().set("particles.palette", next);
        pl.sched.async(() -> pl.cfg.save("rituals"));
        return next;
    }

    private void updateBar(Ritual r) {
        if (r.bar != null) r.bar.name(pl.text.render(cfgMsg("ritual.bossbar-title", "<bb>{item} Ritual | {time}</bb>"), r.ph()));
        if (r.bar != null && rc().getString("bossbar.progress-mode", "STATIC").equalsIgnoreCase("COUNTDOWN"))
            r.bar.progress(BossBars.clamp(r.remaining / (double) Math.max(1, r.total)));
    }

    // ---------- chunk tickets (reference counted) ----------
    private static String chunkKey(Location l) { return l.getWorld().getUID() + ":" + (l.getBlockX() >> 4) + ":" + (l.getBlockZ() >> 4); }

    private void ticketAdd(Location l) {
        String k = chunkKey(l);
        synchronized (tickets) {
            int n = tickets.merge(k, 1, Integer::sum);
            if (n == 1) {
                try { l.getWorld().addPluginChunkTicket(l.getBlockX() >> 4, l.getBlockZ() >> 4, pl); }
                catch (Throwable t) { tickets.remove(k); throw t; }
            }
        }
    }

    private void ticketRemove(Location l) {
        String k = chunkKey(l);
        synchronized (tickets) {
            Integer n = tickets.get(k);
            if (n == null) return;
            if (n > 1) { tickets.put(k, n - 1); return; }
            tickets.remove(k);                                     // the last ritual in this chunk lets go of it
            l.getWorld().removePluginChunkTicket(l.getBlockX() >> 4, l.getBlockZ() >> 4, pl);
        }
    }

    // ---------- start ----------
    /** Starts a ritual at the admin's location. Call from the admin's own thread. False when the limit is reached (or it could not be built). */
    public boolean start(Player admin, ItemStack item) {
        return launch(new Ritual(UUID.randomUUID(), item.clone(), admin.getLocation().clone(), minutes() * 60, admin.getName()), admin);
    }

    /** Starts a scheduled ritual at a saved spot. Call on the spot's region thread. False while the limit is reached. */
    public boolean startScheduled(Location loc, ItemStack item, int minutes, String starter) {
        return launch(new Ritual(UUID.randomUUID(), item.clone(), loc.clone(), Math.max(1, minutes) * 60, starter), null);
    }

    private boolean launch(Ritual r, Player admin) {
        if (!register(r)) return false;
        try {
            r.spawn();
        } catch (Throwable t) {                                        // never leave a half-built ritual registered: the caller gets the item back
            rituals.remove(r.id, r);
            try { r.cleanup(); } catch (Throwable ignored) { }
            pl.getLogger().severe("Could not start the ritual: " + t);
            return false;
        }
        begin(r, true, admin);
        save(r);
        return true;
    }

    private void begin(Ritual r, boolean announce, Player starter) {
        Map<String, Object> ph = r.ph();
        if (announce) {
            pl.fx.playAll(rc().getConfigurationSection("sounds.start"));
            if (starter != null) pl.fx.title(starter, pl.cfg.messages().getConfigurationSection("ritual.start-title"), ph);
            Bukkit.getServer().sendMessage(m("ritual.broadcast", ph));
            pl.fx.title(Bukkit.getServer(), pl.cfg.messages().getConfigurationSection("ritual.announce-title"), ph);
            pl.discord.ritualStarted(r.plainName, r.starter, r.loc.getWorld().getName(), Math.round(r.loc.getX()) + " " + Math.round(r.loc.getY()) + " " + Math.round(r.loc.getZ()), r.total / 60);
        }
        ConfigurationSection bb = rc().getConfigurationSection("bossbar");
        if (bb != null && bb.getBoolean("enabled", true)) {
            ConfigurationSection tmp = new org.bukkit.configuration.MemoryConfiguration();
            tmp.set("text", cfgMsg("ritual.bossbar-title", "<g>{item} ritual | {world} [{x}, {y}, {z}]</g>"));
            tmp.set("color", rc().getString("particles.palettes." + r.palette + ".bossbar-color", bb.getString("color", "YELLOW")));
            tmp.set("style", bb.getString("style", "PROGRESS"));
            double prog = bb.getString("progress-mode", "STATIC").equalsIgnoreCase("COUNTDOWN")
                    ? r.remaining / (double) r.total : bb.getDouble("static-progress", 1.0);
            r.bar = pl.bars.create(tmp, ph, (float) prog);
            pl.bars.show(r.bar);
        }
        r.startTasks();
    }

    // ---------- finding a ritual ----------
    private Ritual byNo(int no) {
        for (Ritual r : rituals.values()) if (r.no == no) return r;
        return null;
    }

    /** The ritual nearest to the admin (same world), otherwise the most recently started one. */
    private Ritual pick(Player p) {
        Ritual best = null, newest = null;
        double bd = Double.MAX_VALUE;
        for (Ritual r : rituals.values()) {
            if (newest == null || r.startedAt > newest.startedAt) newest = r;
            if (p != null && r.loc.getWorld().equals(p.getWorld())) {
                double d = r.loc.distanceSquared(p.getLocation());
                if (d < bd) { bd = d; best = r; }
            }
        }
        return best != null ? best : newest;
    }

    private List<Ritual> snapshot() {
        List<Ritual> l = new ArrayList<>(rituals.values());
        l.sort(Comparator.comparingInt(r -> r.no));
        return l;
    }

    /** Placeholders of every running ritual (plus "no"), oldest first, for /ritual running. */
    public List<Map<String, Object>> running() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Ritual r : snapshot()) { Map<String, Object> ph = r.ph(); ph.put("no", r.no); out.add(ph); }
        return out;
    }

    // ---------- finish ----------
    /** Normal completion (timer 0 or Submitter): drop the item, announce, clean up. Runs once per ritual. */
    private void complete(Ritual r) {
        if (!rituals.remove(r.id, r)) return;
        r.closed = true;
        r.remaining = 0;
        r.cancelTasks();
        pl.bars.hide(r.bar);
        Location drop = r.display != null && r.display.isValid() ? r.display.getLocation() : r.loc.clone().add(0, 1.5, 0);
        pl.sched.region(drop, () -> {
            drop.getWorld().dropItem(drop, r.item);
            r.cleanup();
            deleteSave(r);                                              // only once the item is really in the world: a crash before this restores the ritual
        });
        pl.fx.playAll(rc().getConfigurationSection("sounds.complete"));
        pl.fx.title(Bukkit.getServer(), pl.cfg.messages().getConfigurationSection("ritual.complete-title"), r.ph());
        pl.discord.ritualComplete(r.plainName);
    }

    /** Submitter button: completes the ritual nearest to the admin right now. */
    public void finishNow(Player admin) { Ritual r = pick(admin); if (r != null) complete(r); }
    public boolean finishNo(int no) { Ritual r = byNo(no); if (r == null) return false; complete(r); return true; }
    public int finishAll() { int n = 0; for (Ritual r : snapshot()) if (rituals.containsKey(r.id)) { complete(r); n++; } return n; }

    // ---------- cancel ----------
    private boolean stopRitual(Ritual r, Player admin, boolean announce) {
        if (!rituals.remove(r.id, r)) return false;
        r.closed = true;
        r.remaining = 0;
        r.cancelTasks();
        pl.bars.hide(r.bar);
        Location at = r.loc.clone();
        boolean back = rc().getBoolean("cancel.return-item-to-admin", false);
        pl.sched.region(at, r::cleanup);
        if (back && admin != null) Util.give(admin, r.item);
        deleteSave(r);
        pl.discord.ritualStopped(r.plainName);
        if (announce) announceStop(r);
        return true;
    }

    private void announceStop(Ritual r) {
        pl.fx.playAll(rc().getConfigurationSection("sounds.stop"));
        pl.fx.title(Bukkit.getServer(), pl.cfg.messages().getConfigurationSection("ritual.stopped-title"), r.ph());
        // the original wording says "all rituals ended": only true when this was the last one
        Bukkit.getServer().sendMessage(m(rituals.isEmpty() ? "ritual.stopped-broadcast" : "ritual.stopped-one", r.ph()));
    }

    /** Cancel button: stops the ritual nearest to the admin. */
    public void stop(Player admin) { Ritual r = pick(admin); if (r != null) stopRitual(r, admin, true); }
    public boolean stopNo(int no, Player admin) { Ritual r = byNo(no); return r != null && stopRitual(r, admin, true); }

    public int stopAll(Player admin) {
        int n = 0;
        Ritual last = null;
        for (Ritual r : snapshot()) if (stopRitual(r, admin, false)) { n++; last = r; }
        if (last != null) announceStop(last);                           // one announcement for the whole batch
        return n;
    }

    // ---------- persistence: one file per ritual (data/rituals/<id>.yml), written atomically ----------
    private YamlConfiguration snapshotOf(Ritual r) {
        YamlConfiguration y = new YamlConfiguration();
        y.set("world", r.loc.getWorld().getName());
        y.set("x", r.loc.getX()); y.set("y", r.loc.getY()); y.set("z", r.loc.getZ());
        y.set("remaining", r.remaining); y.set("total", r.total); y.set("starter", r.starter);
        y.set("item", Base64.getEncoder().encodeToString(r.item.serializeAsBytes()));
        return y;
    }

    /** Caller holds r.fileLock. */
    private void writeFile(Ritual r, YamlConfiguration y) throws IOException {
        ritualDir.mkdirs();
        File f = new File(ritualDir, r.id + ".yml"), tmp = new File(ritualDir, r.id + ".tmp");
        y.save(tmp);
        try { Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE); }
        catch (AtomicMoveNotSupportedException ex) { Files.move(tmp.toPath(), f.toPath(), StandardCopyOption.REPLACE_EXISTING); }
    }

    private void save(Ritual r) {
        if (r.closed || !rc().getBoolean("persistence.enabled", true)) return;
        YamlConfiguration y = snapshotOf(r);
        pl.sched.async(() -> {
            synchronized (r.fileLock) {
                if (r.closed) return;                                   // finished meanwhile: a late save must not bring its file back
                try { writeFile(r, y); } catch (Exception ex) { pl.getLogger().warning("ritual save: " + ex); }
            }
        });
    }

    private void saveBlocking(Ritual r) {
        synchronized (r.fileLock) {
            try { writeFile(r, snapshotOf(r)); } catch (Exception ex) { pl.getLogger().warning("ritual save: " + ex); }
        }
    }

    private void deleteSave(Ritual r) {
        synchronized (r.fileLock) {
            //noinspection ResultOfMethodCallIgnored
            new File(ritualDir, r.id + ".yml").delete();
            //noinspection ResultOfMethodCallIgnored
            new File(ritualDir, r.id + ".tmp").delete();
        }
    }

    /** On enable: restore (or cleanly cancel) every ritual that was running at shutdown, including the single save of older versions. */
    public void restore() {
        if (!rc().getBoolean("persistence.enabled", true)) return;
        List<File> files = new ArrayList<>();
        File[] found = ritualDir.listFiles((d, n) -> n.endsWith(".yml"));
        if (found != null) files.addAll(Arrays.asList(found));
        if (legacyFile.exists()) files.add(legacyFile);
        for (File f : files) restoreOne(f, f.equals(legacyFile));
    }

    private void quarantine(File f, Throwable why) {
        File bad = new File(f.getParentFile(), f.getName() + ".corrupt");
        //noinspection ResultOfMethodCallIgnored
        f.renameTo(bad);
        pl.getLogger().severe("Ritual save " + f.getName() + " could not be read (" + why + "). It was kept as " + bad.getName() + ".");
    }

    private void restoreOne(File f, boolean legacy) {
        YamlConfiguration y = new YamlConfiguration();
        try { y.load(f); } catch (Exception e) { quarantine(f, e); return; }
        World w = Bukkit.getWorld(y.getString("world", ""));
        if (w == null) {                                                // the save is kept: deleting it would destroy the ritual item for good
            pl.getLogger().warning("Ritual save " + f.getName() + ": world '" + y.getString("world", "") + "' is not loaded, the save was kept.");
            return;
        }
        ItemStack item;
        try { item = ItemStack.deserializeBytes(Base64.getDecoder().decode(y.getString("item", ""))); }
        catch (Exception e) { quarantine(f, e); return; }
        UUID id = UUID.randomUUID();
        if (!legacy) { try { id = UUID.fromString(f.getName().substring(0, f.getName().length() - 4)); } catch (IllegalArgumentException ignored) { } }
        final UUID rid = id;
        Location loc = new Location(w, y.getDouble("x"), y.getDouble("y"), y.getDouble("z"));
        boolean restore = rc().getString("persistence.on-restart", "RESTORE").equalsIgnoreCase("RESTORE");
        int rem = y.getInt("remaining", 60), total = y.getInt("total", rem);
        String starter = y.getString("starter", "?");
        w.getChunkAtAsync(loc).thenAccept(ch -> pl.sched.region(loc, () -> {
            if (!restore) {
                if (rc().getBoolean("persistence.cancel-drops-item", true)) w.dropItem(loc.clone().add(0, 1, 0), item);
                //noinspection ResultOfMethodCallIgnored
                f.delete();
                return;
            }
            Ritual r = new Ritual(rid, item, loc, total, starter);
            r.remaining = rem;
            if (rituals.putIfAbsent(r.id, r) != null) return;          // restored already (never counts against max-concurrent: nothing may be lost)
            try {
                r.spawn();
            } catch (Throwable t) {
                rituals.remove(r.id, r);
                try { r.cleanup(); } catch (Throwable ignored) { }
                pl.getLogger().severe("Could not restore ritual " + f.getName() + " (the save was kept): " + t);
                return;
            }
            begin(r, false, null);
            saveBlocking(r);                                            // written under the ritual's own id before the old single-file save goes
            if (legacy) { //noinspection ResultOfMethodCallIgnored
                f.delete(); }
        })).exceptionally(ex -> { pl.getLogger().severe("Could not restore ritual " + f.getName() + " (the save was kept): " + ex); return null; });
    }

    /** Plugin disable: remove entities and bossbars, keep or drop the items per config. */
    public void shutdown() {
        boolean persist = rc().getBoolean("persistence.enabled", true);
        for (Ritual r : snapshot()) {
            rituals.remove(r.id, r);
            r.cancelTasks();
            pl.bars.hide(r.bar);
            if (persist) saveBlocking(r);
            try { r.cleanup(); } catch (Throwable ignored) { }
            if (!persist) {
                try { r.loc.getWorld().dropItem(r.loc.clone().add(0, 1, 0), r.item); } catch (Throwable ignored) { }
            }
        }
    }

    /** Warn about reloading while a ritual runs (like the original script). The rituals keep running. */
    public void warnReload(org.bukkit.command.CommandSender who) {
        if (rituals.isEmpty()) return;
        Component c = pl.msg("ritual.reload-warning");
        who.sendMessage(c);
        Bukkit.broadcast(c, "eventcore.ritual");
    }

    // ---------- protection ----------
    private boolean isRitual(Entity e) { return e != null && e.getPersistentDataContainer().has(KEY, PersistentDataType.BYTE); }

    @EventHandler public void onInteract(PlayerInteractEntityEvent e) { if (isRitual(e.getRightClicked())) e.setCancelled(true); }
    @EventHandler public void onInteractAt(PlayerInteractAtEntityEvent e) { if (isRitual(e.getRightClicked())) e.setCancelled(true); }
    @EventHandler public void onManip(PlayerArmorStandManipulateEvent e) { if (isRitual(e.getRightClicked())) e.setCancelled(true); }
    @EventHandler public void onDamage(EntityDamageEvent e) { if (isRitual(e.getEntity())) e.setCancelled(true); }
    @EventHandler public void onHit(io.papermc.paper.event.player.PrePlayerAttackEntityEvent e) { if (isRitual(e.getAttacked())) e.setCancelled(true); }
}
