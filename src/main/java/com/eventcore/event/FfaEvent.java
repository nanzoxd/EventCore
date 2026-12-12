package com.eventcore.event;

import com.eventcore.EventCorePlugin;
import com.eventcore.event.EventManager.ActiveEvent;
import com.eventcore.ffa.FfaBackupStore;
import com.eventcore.ffa.FfaBackupStore.Backup;
import com.eventcore.ffa.FfaKitManager;
import com.eventcore.util.Rewards;
import com.eventcore.util.Text;
import com.eventcore.util.Util;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.HeightMap;
import org.bukkit.Location;
import org.bukkit.NamespacedKey;
import org.bukkit.World;
import org.bukkit.WorldBorder;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.block.Container;
import org.bukkit.block.DoubleChest;
import org.bukkit.command.Command;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.entity.Allay;
import org.bukkit.entity.Entity;
import org.bukkit.entity.ItemFrame;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityPickupItemEvent;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.inventory.InventoryOpenEvent;
import org.bukkit.event.inventory.InventoryType;
import org.bukkit.event.player.PlayerArmorStandManipulateEvent;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerRespawnEvent;
import org.bukkit.event.player.PlayerTeleportEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.persistence.PersistentDataContainer;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ThreadLocalRandom;
import java.util.function.ToDoubleFunction;

/**
 * FFA: free-for-all in a shrinking square border (80x80 down to 20x20 by default), same virtual per-player border as
 * the Natural Disaster, with an admin-made kit.
 * <p>
 * Safety model (nothing a player owned is ever only in memory):
 * <ol>
 *   <li>Entering: the original inventory + xp + the exact spot where the menu was opened are written to disk
 *       (FfaBackupStore, atomic) BEFORE anything is taken. If that fails the player is not let in and loses nothing.</li>
 *   <li>Leaving (death, /ffa leave, border, disconnect, event end, shutdown): the whole inventory is replaced by the backup
 *       (so every kit item disappears with it), leftovers carrying the kit marker are swept, then the player is teleported
 *       back to the menu spot. Restoring is idempotent, so it may run twice (quit + join, stop + respawn) without duplicating.</li>
 *   <li>Crash / restart: backups stay on disk and are restored on the player's next join.</li>
 * </ol>
 * Kit items cannot be dropped, stored in containers/frames, and nothing drops on death or can be picked up, so no kit
 * item can leave the event and no foreign item can be smuggled in. The event never ends by itself when one player is left:
 * an admin stops it (/ffa stop) and the last player standing is crowned.
 */
public final class FfaEvent extends GameEvent {
    private enum Reason { DEATH, LEFT, BORDER, DISCONNECT }
    private enum Result { WINNER, NONE, CANCELLED, ABORTED }

    /** Why a player can or cannot enter right now. */
    public enum Entry { OK, NOT_RUNNING, ALREADY_IN, USED, NOT_ELIGIBLE, CLOSED, LATE }

    private static final class P {
        final UUID id;
        volatile String name;
        volatile boolean alive = true, entered, left, glowing;
        volatile int kills, outside, highSec;
        volatile double health = 20, dist;
        volatile long enteredAt, lastCombat, lastSurfaceTp, quitAt;   // quitAt: 0 = online, else when they disconnected
        volatile Location origin;
        volatile String killer = "";
        P(UUID id, String name) { this.id = id; this.name = name; }
    }

    private final Map<UUID, P> players = new ConcurrentHashMap<>();
    private final Map<UUID, Location> menuAt = new ConcurrentHashMap<>();    // where each player last opened the event menu
    private final Set<UUID> internalTp = ConcurrentHashMap.newKeySet();
    private final Set<UUID> prompted = ConcurrentHashMap.newKeySet();
    private final Set<UUID> quitting = ConcurrentHashMap.newKeySet();         // disconnecting: inventory only, the teleport waits for the next join
    private final Set<String> warned = ConcurrentHashMap.newKeySet();
    private final Set<Long> placed = ConcurrentHashMap.newKeySet();           // blocks placed by players: they do not count as "surface"
    private final NamespacedKey keyBorder, keyFly;
    private final FfaBackupStore store;
    private final FfaKitManager kits;

    private volatile ActiveEvent run;
    private volatile World world;
    private volatile double cx, cz, initialR = 40;
    private volatile List<double[]> windows = List.of();
    private volatile WorldBorder border;
    private volatile int lastShrink = -1;
    private volatile Result result;
    private volatile List<UUID> winners = List.of();
    private volatile boolean suppressWinner, joinWarned, joinClosedTold, lastTold;

    public FfaEvent(EventCorePlugin pl) {
        super(pl, "ffa");
        keyBorder = new NamespacedKey(pl, "ffa_border");
        keyFly = new NamespacedKey(pl, "ffa_fly");
        store = new FfaBackupStore(pl);
        kits = new FfaKitManager(pl);
    }

    @Override public int minMinutes() { return 1; }

    public FfaKitManager kits() { return kits; }
    public FfaBackupStore backups() { return store; }

    /** Called once from onEnable: loads kits + leftover backups and restores everybody who is already online (reload case). */
    public void boot() {
        kits.load();
        store.load();
        for (Player p : Bukkit.getOnlinePlayers()) pl.sched.entityLater(p, () -> recover(p), 20);
    }

    // =====================================================================================================
    // public API
    // =====================================================================================================
    public boolean running() { return run != null; }

    public boolean isMember(UUID id) {
        if (run == null) return false;
        P p = players.get(id);
        return p != null && !p.left;
    }

    public int maxMinutes() { return Math.max(1, settings().getInt("max-minutes", 120)); }
    public String kitName() { return settings().getString("kit", ""); }

    /** Null when the event can start, otherwise a key under messages.yml. */
    public String preflight() {
        if (Bukkit.getWorld(settings().getString("center.world", "")) == null) return "ffa.not-configured";
        if (!kits.exists(kitName())) return "ffa.no-kit";
        if (pl.disaster != null && pl.disaster.running()) return "ffa.conflict";
        return null;
    }

    public Map<String, Object> statusPlaceholders() {
        ActiveEvent ae = run;
        if (ae == null) return Text.ph("state", "idle", "time", "-", "alive", 0, "total", 0, "radius", (int) initialR, "size", (int) initialR * 2, "next", "-", "kit", kitName());
        double r = radiusAt(elapsed(ae));
        return Text.ph("state", "running", "time", Util.mmss(ae.secondsLeft()), "alive", aliveCount(), "total", players.size(),
                "radius", (int) Math.round(r), "size", (int) Math.round(r * 2), "next", nextText(elapsed(ae)), "kit", kitName());
    }

    @Override
    public Map<String, Object> extra(ActiveEvent ae) {
        double t = elapsed(ae);
        return Text.ph("alive", aliveCount(), "total", players.size(), "radius", (int) Math.round(radiusAt(t)),
                "size", (int) Math.round(radiusAt(t) * 2), "next", nextText(t), "kit", kitName());
    }

    /** /ffa reset: ends the event WITHOUT crowning anybody (everyone is still restored). */
    public void cancelWithoutWinner() { suppressWinner = true; }

    /** Safety net used by /ffa reset: restores every online player that still carries an event inventory or mark. */
    public void sweepAll() {
        for (Player p : Bukkit.getOnlinePlayers()) pl.sched.entity(p, () -> recover(p));
    }

    // =====================================================================================================
    // geometry + timeline (same model as the Natural Disaster: radius phases, every reduction ends at its minute)
    // =====================================================================================================
    private double elapsed(ActiveEvent ae) { return Math.max(0, (System.currentTimeMillis() - ae.start) / 1000.0); }
    private double outside(double x, double z, double r) { return Math.max(Math.abs(x - cx), Math.abs(z - cz)) - r; }

    private boolean inArena(Location l) {
        World w = world;
        return w != null && l.getWorld() != null && l.getWorld().equals(w) && outside(l.getX(), l.getZ(), initialR + 2) <= 0;
    }

    private List<double[]> buildWindows(ConfigurationSection s) {
        List<double[]> phases = new ArrayList<>();
        for (Map<?, ?> m : s.getMapList("border.phases"))
            if (m.get("minutes") instanceof Number mi && m.get("radius") instanceof Number ra) phases.add(new double[]{mi.doubleValue() * 60.0, ra.doubleValue()});
        phases.sort(Comparator.comparingDouble(a -> a[0]));
        double shrink = Math.max(1, s.getDouble("border.shrink-seconds", 600));
        List<double[]> out = new ArrayList<>();
        double r = initialR, prev = 0;
        for (double[] ph : phases) {
            double start = Math.max(prev, ph[0] - shrink);
            out.add(new double[]{start, ph[0], r, ph[1]});
            r = ph[1]; prev = ph[0];
        }
        return out;
    }

    private double radiusAt(double t) {
        double r = initialR;
        for (double[] w : windows) {
            if (t <= w[0]) return w[2];
            if (t < w[1]) return w[2] + (w[3] - w[2]) * ((t - w[0]) / (w[1] - w[0]));
            r = w[3];
        }
        return r;
    }

    private String nextText(double t) {
        for (double[] w : windows) {
            if (t >= w[0] && t < w[1]) return pl.text.sc("shrinking");
            if (w[0] > t) return Util.mmss((int) Math.ceil(w[0] - t));
        }
        return "-";
    }

    private int aliveCount() {
        int n = 0;
        for (P p : players.values()) if (p.alive && !p.left) n++;
        return n;
    }

    // =====================================================================================================
    // messaging
    // =====================================================================================================
    private void tellMembers(String path, Map<String, Object> ph) {
        if (pl.fx.msg(pl.cfg.messages(), path).tpl().isBlank()) return;
        var c = pl.msgMap(path, ph);
        for (P p : players.values()) {
            if (p.left) continue;
            Player o = Bukkit.getPlayer(p.id);
            if (o != null) o.sendMessage(c);
        }
    }

    private void soundMembers(ConfigurationSection sec) {
        if (sec == null) return;
        for (P p : players.values()) {
            if (p.left) continue;
            Player o = Bukkit.getPlayer(p.id);
            if (o != null) pl.fx.play(o, sec);
        }
    }

    private void broadcast(String path, Map<String, Object> ph) {
        pl.fx.broadcast(pl.cfg.messages(), path, ph, pl.cfg.messages().getString("prefix", ""));
    }

    // =====================================================================================================
    // start
    // =====================================================================================================
    private void abort(String path) {
        result = Result.ABORTED;
        Bukkit.getServer().sendMessage(pl.msg(path));
        pl.sched.global(() -> pl.events.stop(id(), false));
    }

    @Override
    public void onStart(ActiveEvent ae) {
        players.clear(); warned.clear(); prompted.clear(); placed.clear(); menuAt.clear();
        joinWarned = false; joinClosedTold = false; lastTold = false; suppressWinner = false;
        result = null; winners = List.of(); lastShrink = -1;
        run = ae;
        String err = preflight();
        if (err != null) { abort(err); return; }
        ConfigurationSection s = settings();
        refreshPush();
        world = Bukkit.getWorld(s.getString("center.world", ""));
        cx = s.getDouble("center.x", 0); cz = s.getDouble("center.z", 0);
        initialR = Math.max(5, s.getDouble("border.initial-radius", 40));
        windows = buildWindows(s);
        WorldBorder b = Bukkit.createWorldBorder();      // virtual: the real world border is never touched
        b.setCenter(cx, cz);
        b.setSize(initialR * 2.0);
        b.setWarningDistance(Math.max(0, s.getInt("border.warning-distance", 5)));
        b.setWarningTime(15);
        border = b;
        double jm = s.getDouble("participants.join-until-minutes", 25);
        if (jm > 0) Bukkit.getServer().sendMessage(pl.msg("ffa.join-open", "minutes", (int) jm, "late", (int) Math.round(lateSeconds() / 60.0)));
    }

    private boolean joinClosed() {
        ActiveEvent ae = run;
        double min = settings().getDouble("participants.join-until-minutes", 25);
        return ae != null && min > 0 && elapsed(ae) > min * 60.0;
    }

    private int lateSeconds() { return Math.max(0, settings().getInt("late-entry.seconds", 180)); }

    /** True once the early-entry window is over AND late entrants are sent back instead of being let in. */
    private boolean lateClosed() {
        ActiveEvent ae = run;
        int sec = lateSeconds();
        return ae != null && sec > 0 && "RETURN".equalsIgnoreCase(settings().getString("late-entry.action", "RETURN")) && elapsed(ae) > sec;
    }

    private boolean eligible(Player p) {
        for (String g : settings().getStringList("participants.exclude-gamemodes")) if (p.getGameMode().name().equalsIgnoreCase(g.trim())) return false;
        return pl.disaster == null || !pl.disaster.isMember(p.getUniqueId());
    }

    // =====================================================================================================
    // entry menu (same flow as the Natural Disaster: menu on start, on join, and by command)
    // =====================================================================================================
    public Entry entryState(Player p) {
        if (run == null) return Entry.NOT_RUNNING;
        P pp = players.get(p.getUniqueId());
        if (pp != null) return !pp.left && pp.alive ? Entry.ALREADY_IN : Entry.USED;      // took part once: never again
        if (joinClosed()) return Entry.CLOSED;
        if (lateClosed()) return Entry.LATE;
        return eligible(p) ? Entry.OK : Entry.NOT_ELIGIBLE;
    }

    /** Remembers where the player opened the menu: this is where they come back to when they die or leave. */
    public void noteMenuSpot(Player p) { menuAt.put(p.getUniqueId(), p.getLocation().clone()); }

    /** Runs on the player's own thread. */
    public void openInvite(Player p) {
        Entry st = entryState(p);
        if (st != Entry.OK) {
            p.sendMessage(pl.msg(switch (st) {
                case NOT_RUNNING -> "ffa.invite-not-running";
                case ALREADY_IN -> "ffa.invite-already-in";
                case USED -> "ffa.invite-used";
                case CLOSED -> "ffa.invite-closed";
                case LATE -> "ffa.late-entry";
                default -> "ffa.invite-not-eligible";
            }, "seconds", lateSeconds(), "minutes", Math.round(lateSeconds() / 60.0)));
            return;
        }
        pl.ffaInviteGui.open(p);
    }

    private void offerInvite(Player p) {
        if (!eligible(p) || !prompted.add(p.getUniqueId())) return;
        pl.sched.entityLater(p, () -> { if (run != null && entryState(p) == Entry.OK) pl.ffaInviteGui.open(p); }, 20);
    }

    /** The Yes button. Runs on the player's own thread. */
    public boolean accept(Player p) {
        Entry st = entryState(p);
        if (st == Entry.LATE) {                                     // too late: back to where the menu was opened, nothing is taken
            Location back = menuAt.get(p.getUniqueId());
            if (back != null) tp(p, back, null);
            p.sendMessage(pl.msg("ffa.late-entry", "seconds", lateSeconds(), "minutes", Math.round(lateSeconds() / 60.0)));
            return false;
        }
        if (st != Entry.OK) { openInvite(p); return false; }
        P pp = new P(p.getUniqueId(), p.getName());
        if (players.putIfAbsent(p.getUniqueId(), pp) != null) return false;
        Location spot = menuAt.get(p.getUniqueId());
        pp.origin = spot != null ? spot : p.getLocation().clone();
        apply(p);                                                    // marks the player and runs doApply -> enter
        return true;
    }

    @Override
    protected void doApply(Player p) {
        if (run == null) return;
        P pp = players.get(p.getUniqueId());
        if (pp == null) { offerInvite(p); return; }
        if (pp.left) return;
        if (!pp.entered) {
            pp.entered = true;
            if (!enter(p, pp)) { players.remove(p.getUniqueId()); pp.entered = false; return; }
        }
        showBorder(p);
    }

    // =====================================================================================================
    // entering: backup first, then kit, then teleport
    // =====================================================================================================
    private boolean enter(Player p, P pp) {
        UUID id = p.getUniqueId();
        ConfigurationSection s = settings();
        ItemStack[] kit = kits.tagged(kitName());
        if (kit == null) { p.sendMessage(pl.msg("ffa.no-kit")); return false; }       // nothing has been touched yet

        p.closeInventory();                                          // returns cursor / crafting grid items to the inventory first
        if (store.has(id)) restoreFor(p, false, null);               // a leftover backup is their REAL inventory: put it back before taking a new one

        Location origin = pp.origin != null ? pp.origin : p.getLocation().clone();
        Backup b = new Backup(id, p.getName(), snapshot(p), p.getLevel(), p.getExp(), origin);
        if (!store.save(b)) { p.sendMessage(pl.msg("ffa.backup-failed")); return false; }   // not saved = not let in = nothing lost

        PlayerInventory inv = p.getInventory();
        p.setItemOnCursor(null);
        inv.clear();
        inv.setContents(Arrays.copyOf(kit, inv.getContents().length));
        p.setLevel(0);
        p.setExp(0f);
        if (s.getBoolean("participants.clear-effects", true)) for (PotionEffect ef : p.getActivePotionEffects()) p.removePotionEffect(ef.getType());

        PersistentDataContainer d = p.getPersistentDataContainer();
        if (p.getGameMode() != GameMode.CREATIVE && p.getGameMode() != GameMode.SPECTATOR) {
            if (p.getAllowFlight()) d.set(keyFly, PersistentDataType.BYTE, (byte) 1);
            p.setFlying(false);
            p.setAllowFlight(false);
        }
        AttributeInstance a = p.getAttribute(Attribute.MAX_HEALTH);
        p.setHealth(a == null ? 20 : a.getValue());
        p.setFoodLevel(20);
        p.setSaturation(20f);
        p.setFireTicks(0);
        p.setFallDistance(0f);

        long now = System.currentTimeMillis();
        pp.enteredAt = now; pp.lastCombat = now; pp.lastSurfaceTp = now;
        lastTold = false;
        teleportIn(p);
        p.sendMessage(pl.msg("ffa.briefing", "size", (int) initialR * 2, "kit", kitName()));
        return true;
    }

    /** Copy of the inventory without anything carrying the kit marker (so a stray kit item can never become "original"). */
    private ItemStack[] snapshot(Player p) {
        ItemStack[] src = p.getInventory().getContents();
        ItemStack[] out = new ItemStack[src.length];
        for (int i = 0; i < src.length; i++) {
            ItemStack it = src[i];
            if (it == null || it.getType().isAir() || kits.isKitItem(it)) continue;
            out[i] = it.clone();
        }
        return out;
    }

    private void teleportIn(Player p) {
        World w = world;
        ConfigurationSection s = settings();
        ActiveEvent now = run;
        double rNow = now == null ? initialR : Math.min(initialR, Math.max(6, radiusAt(elapsed(now))));   // late joiners land inside the current border
        double spread = Math.max(0, rNow - 3);
        ThreadLocalRandom rnd = ThreadLocalRandom.current();
        double ang = rnd.nextDouble(Math.PI * 2), dist = Math.sqrt(rnd.nextDouble()) * spread;
        int x = (int) Math.floor(cx + Math.cos(ang) * dist), z = (int) Math.floor(cz + Math.sin(ang) * dist);
        double lim = rNow - 2;
        final int fx = (int) Math.max(cx - lim, Math.min(cx + lim, x)), fz = (int) Math.max(cz - lim, Math.min(cz + lim, z));
        final float yaw = rnd.nextFloat() * 360f;
        w.getChunkAtAsync(fx >> 4, fz >> 4, true).thenAccept(ch -> pl.sched.region(new Location(w, fx, 64, fz), () -> {
            double y = w.getHighestBlockYAt(fx, fz, HeightMap.MOTION_BLOCKING_NO_LEAVES) + 1;
            tp(p, new Location(w, fx + 0.5, y, fz + 0.5, yaw, 0f), null);
        })).exceptionally(t -> {
            pl.getLogger().warning("FFA: could not place " + p.getName() + ": " + t);
            return null;
        });
    }

    /** Teleport that the event's own teleport guard lets through. onDone runs on the player's thread after a successful teleport. */
    private void tp(Player p, Location l, Runnable onDone) {
        UUID id = p.getUniqueId();
        internalTp.add(id);
        p.teleportAsync(l).whenComplete((ok, err) -> {
            try {
                pl.sched.globalLater(() -> internalTp.remove(id), 3);
                if (Boolean.TRUE.equals(ok) && onDone != null) pl.sched.entity(p, onDone);
            } catch (Throwable ignored) { internalTp.remove(id); }
        });
    }

    private void showBorder(Player p) {
        WorldBorder b = border;
        if (b == null) return;
        try {
            p.setWorldBorder(b);
            p.getPersistentDataContainer().set(keyBorder, PersistentDataType.BYTE, (byte) 1);
        } catch (Throwable t) {
            pl.getLogger().warning("FFA: could not show the border to " + p.getName() + ": " + t);
        }
    }

    private void resendBorders() {
        for (P pp : players.values()) {
            if (pp.left) continue;
            Player o = Bukkit.getPlayer(pp.id);
            if (o != null) pl.sched.entity(o, () -> showBorder(o));
        }
    }

    // =====================================================================================================
    // restoring: the only place inventories are given back
    // =====================================================================================================
    /**
     * Puts the saved inventory + xp back (replacing EVERYTHING, so all kit items vanish), sweeps leftover kit items,
     * strips border / flight / glow, then teleports the player to the menu spot. Idempotent. Player's own thread.
     * A dead player is skipped: the respawn handler calls this again.
     *
     * @param tp              teleport to the stored menu spot afterwards
     * @param afterInventory  runs once the inventory is back (winner rewards go here so they are not wiped)
     */
    private void restoreFor(Player p, boolean tp, Runnable afterInventory) {
        UUID id = p.getUniqueId();
        clearMarks(p);
        Backup b = store.get(id);
        if (b == null) { if (afterInventory != null) afterInventory.run(); return; }
        if (p.isDead()) return;
        if (b.contents != null) applyInventory(p, b);
        if (quitting.contains(id)) return;                              // the file stays: the next join finishes the teleport and deletes it
        Location o = tp ? b.origin() : null;
        Backup tpOnly = null;
        if (o == null) store.delete(id);
        else {
            tpOnly = b.withoutInventory();                              // inventory is back: the file now only remembers where to teleport
            if (!store.save(tpOnly)) { store.delete(id); tpOnly = null; }   // disk problem: never keep the full backup, it would roll the inventory back later
        }
        if (afterInventory != null) afterInventory.run();
        if (o == null) return;
        final Backup keep = tpOnly;
        if (!pl.isEnabled()) {                                          // server shutting down: schedulers are gone, teleport directly
            try { p.teleport(o); store.deleteIf(id, keep); } catch (Throwable t) { /* the file stays: next join teleports */ }
            return;
        }
        tp(p, o, () -> store.deleteIf(id, keep));
    }

    private void applyInventory(Player p, Backup b) {
        PlayerInventory inv = p.getInventory();
        p.closeInventory();
        p.setItemOnCursor(null);
        inv.clear();
        int len = inv.getContents().length;
        ItemStack[] arr = Arrays.copyOf(b.contents, len);
        for (int i = 0; i < arr.length; i++) if (arr[i] != null && (arr[i].getType().isAir() || kits.isKitItem(arr[i]))) arr[i] = null;
        inv.setContents(arr);
        for (Inventory ec : new Inventory[]{p.getEnderChest()})          // belt and braces: no marked item survives anywhere
            for (int i = 0; i < ec.getSize(); i++) if (kits.isKitItem(ec.getItem(i))) ec.setItem(i, null);
        p.setLevel(b.level);
        p.setExp(Math.max(0f, Math.min(1f, b.exp)));
    }

    private void clearMarks(Player p) {
        PersistentDataContainer d = p.getPersistentDataContainer();
        if (d.has(keyBorder, PersistentDataType.BYTE)) {
            try { p.setWorldBorder(null); } catch (Throwable ignored) { }
            d.remove(keyBorder);
        }
        if (d.has(keyFly, PersistentDataType.BYTE)) { p.setAllowFlight(true); d.remove(keyFly); }
        P pp = players.get(p.getUniqueId());
        if (pp != null && pp.glowing) { pp.glowing = false; p.removePotionEffect(PotionEffectType.GLOWING); }
    }

    /** Restore anything left over (join, event stop, reload), unless the player is actively playing right now. */
    private void recover(Player p) {
        P pp = players.get(p.getUniqueId());
        if (run != null && pp != null && !pp.left && pp.alive) return;
        if (p.isDead()) return;
        restoreFor(p, true, null);
    }

    @Override protected void doStrip(Player p) { recover(p); }
    @Override public void sweep(Player p) { recover(p); }

    // =====================================================================================================
    // every second
    // =====================================================================================================
    @Override
    public void onSecond(ActiveEvent ae, int left) {
        if (run != ae) return;
        ConfigurationSection s = settings();
        refreshPush();
        double t = elapsed(ae);

        for (int i = 0; i < windows.size(); i++) {
            double[] w = windows.get(i);
            if (t >= w[0] && t < w[1] && i > lastShrink) {
                lastShrink = i;
                double remaining = Math.max(1, w[1] - t);
                WorldBorder b = border;
                if (b != null) { b.setSize(w[3] * 2.0, (long) Math.ceil(remaining)); resendBorders(); }
                tellMembers("ffa.shrinking", Text.ph("radius", (int) w[3], "size", (int) (w[3] * 2), "seconds", (int) Math.ceil(remaining)));
                soundMembers(s.getConfigurationSection("border.shrink-sound"));
            }
            if (w[0] > t) {
                int until = (int) Math.ceil(w[0] - t);
                for (int warn : s.getIntegerList("border.warnings")) {
                    if (until <= warn && until > warn - 3 && warned.add(i + ":" + warn)) {
                        tellMembers("ffa.warning", Text.ph("time", Util.mmss(until), "radius", (int) w[3], "size", (int) (w[3] * 2)));
                        soundMembers(s.getConfigurationSection("border.warning-sound"));
                    }
                }
                break;
            }
        }

        double joinMin = s.getDouble("participants.join-until-minutes", 25);
        if (joinMin > 0) {
            if (!joinWarned && t >= joinMin * 60 - 300 && t < joinMin * 60) { joinWarned = true; Bukkit.getServer().sendMessage(pl.msg("ffa.join-closing", "minutes", 5)); }
            if (!joinClosedTold && t >= joinMin * 60) { joinClosedTold = true; Bukkit.getServer().sendMessage(pl.msg("ffa.join-closed", "minutes", (int) joinMin)); }
        }

        long now = System.currentTimeMillis();
        long graceMs = s.getInt("participants.rejoin-seconds", 180) * 1000L;      // rule 9: gone for more than 3 minutes = out, sent back on next login
        for (P pp : players.values())
            if (pp.quitAt > 0 && !pp.left && now - pp.quitAt > graceMs) { pp.quitAt = 0; pp.left = true; eliminate(pp, Reason.DISCONNECT, null, null); }
        double radius = radiusAt(t);
        double entryGrace = s.getDouble("participants.entry-grace-seconds", 8);
        Map<String, Object> ph = Text.ph("time", Util.mmss(left), "radius", (int) Math.round(radius), "size", (int) Math.round(radius * 2),
                "next", nextText(t), "alive", aliveCount(), "total", players.size());
        String bar = pl.fx.msg(pl.cfg.messages(), "ffa.actionbar").tpl();
        var barC = bar.isBlank() ? null : pl.text.render(bar, ph);
        for (P pp : players.values()) {
            if (pp.left) continue;
            Player p = Bukkit.getPlayer(pp.id);
            if (p == null) continue;
            pl.sched.entity(p, () -> {
                if (barC != null) p.sendActionBar(barC);
                if (pp.alive && pp.entered && now - pp.enteredAt >= entryGrace * 1000) tickPlayer(ae, p, pp, radius, now);
            });
        }
    }

    // border push settings, read once per second instead of on every PlayerMoveEvent (edits still apply within a second)
    private volatile boolean pushOn = true;
    private volatile double pushDist = 2.0, pushStr = 0.18;

    private void refreshPush() {
        ConfigurationSection ps = settings().getConfigurationSection("border.push");
        pushOn = ps == null || ps.getBoolean("enabled", true);
        pushDist = ps == null ? 2.0 : Math.max(0.5, ps.getDouble("distance", 2.0));
        pushStr = ps == null ? 0.18 : Math.max(0.05, Math.min(2.0, ps.getDouble("strength", 0.18)));
    }

    private void pushFromBorder(Player p, Location at, double radius) {
        if (!pushOn) return;
        double dist = pushDist, str = pushStr;
        double dx = at.getX() - cx, dz = at.getZ() - cz;
        double innerX = radius - Math.abs(dx), innerZ = radius - Math.abs(dz);
        if (innerX >= dist && innerZ >= dist) return;
        org.bukkit.util.Vector v = p.getVelocity();
        double vx = v.getX(), vz = v.getZ();
        if (innerX < dist) vx = -Math.signum(dx) * str * Math.min(2.0, 1.0 + (dist - innerX) / dist);
        if (innerZ < dist) vz = -Math.signum(dz) * str * Math.min(2.0, 1.0 + (dist - innerZ) / dist);
        p.setVelocity(new org.bukkit.util.Vector(vx, v.getY(), vz));
    }

    /** One cheap pass per player per second, on the player's own thread: border, anti-camp, no-combat teleport, glow. */
    private void tickPlayer(ActiveEvent ae, Player p, P pp, double radius, long now) {
        if (run != ae || !pp.alive || pp.left || p.isDead()) return;
        ConfigurationSection s = settings();
        Location l = p.getLocation();
        World w = world;
        pp.health = p.getHealth();
        pp.dist = Math.max(Math.abs(l.getX() - cx), Math.abs(l.getZ() - cz));

        // ---- border: push, damage, elimination ----
        boolean wrongWorld = !l.getWorld().equals(w);
        if (!wrongWorld) pushFromBorder(p, l, radius);
        if (wrongWorld || outside(l.getX(), l.getZ(), radius + 1.0) > 0) {
            pp.outside++;
            int limit = s.getInt("elimination.out-of-border-seconds", 15);
            if (limit > 0 && pp.outside >= limit) { eliminate(pp, Reason.BORDER, null, null); return; }
            p.sendActionBar(pl.msg("ffa.outside", "seconds", Math.max(0, limit - pp.outside)));
            double dmg = s.getDouble("elimination.out-of-border-damage", 2.0);
            if (dmg > 0) p.damage(dmg);
            return;
        }
        pp.outside = 0;

        // ---- anti-camping: more than N blocks above the surface for a few seconds -> back to the surface ----
        int surf = surfaceY(w, l.getBlockX(), l.getBlockZ());
        int maxAbove = s.getInt("anti-camp.max-height", 30);
        if (maxAbove > 0 && l.getY() - (surf + 1) > maxAbove) {
            int grace = Math.max(1, s.getInt("anti-camp.grace-seconds", 5));
            if (++pp.highSec >= grace) {
                pp.highSec = 0;
                pp.lastSurfaceTp = now;
                toSurface(p, l, surf, "ffa.camping-tp");
                return;
            }
            p.sendActionBar(pl.msg("ffa.camping-warn", "blocks", maxAbove, "seconds", grace - pp.highSec));
        } else pp.highSec = 0;

        // ---- no combat for N minutes -> teleported to the surface (once per period) ----
        int afkSec = s.getInt("afk.no-combat-seconds", 600);
        if (afkSec > 0 && now - Math.max(pp.lastCombat, pp.lastSurfaceTp) >= afkSec * 1000L) {
            pp.lastSurfaceTp = now;
            if (Math.abs(l.getY() - (surf + 1)) > 3) { toSurface(p, l, surf, "ffa.afk-tp"); return; }
        }

        // ---- no combat for N seconds -> glowing (refreshed every second, so it can never outlive the event by more than 3s) ----
        int glowSec = s.getInt("glow.no-combat-seconds", 180);
        if (glowSec > 0 && now - pp.lastCombat >= glowSec * 1000L) {
            if (!pp.glowing) { pp.glowing = true; p.sendMessage(pl.msg("ffa.glow", "minutes", Math.max(1, glowSec / 60))); }
            p.addPotionEffect(new PotionEffect(PotionEffectType.GLOWING, 60, 0, false, false, false));
        }
    }

    private void toSurface(Player p, Location l, int surfaceY, String msg) {
        p.setFallDistance(0f);
        p.sendMessage(pl.msg(msg));
        tp(p, new Location(l.getWorld(), l.getX(), surfaceY + 1.0, l.getZ(), l.getYaw(), l.getPitch()), null);
    }

    private static long key(int x, int y, int z) {
        return ((long) x & 0x3FFFFFFL) << 38 | ((long) z & 0x3FFFFFFL) << 12 | ((long) (y + 2048) & 0xFFFL);
    }

    /** Highest natural block of the column: blocks players placed (pillars) are skipped, so building up never "moves" the surface. */
    private int surfaceY(World w, int x, int z) {
        int y = w.getHighestBlockYAt(x, z, HeightMap.MOTION_BLOCKING_NO_LEAVES);
        int min = w.getMinHeight(), guard = 0;
        while (y > min && guard++ < 400 && placed.contains(key(x, y, z))) y--;
        return y;
    }

    // =====================================================================================================
    // elimination + winning (the event never ends by itself: admins stop it)
    // =====================================================================================================
    private void eliminate(P pp, Reason why, UUID killerId, String killerName) {
        ActiveEvent ae = run;
        if (ae == null) return;
        synchronized (this) {
            if (!pp.alive) return;
            pp.alive = false;
            pp.left = true;                       // out for good: the next step is restoring + teleporting them back
            pp.killer = killerName == null ? "" : killerName;
            if (killerId != null) { P k = players.get(killerId); if (k != null && k != pp) k.kills++; }
        }
        Map<String, Object> ph = Text.ph("player", pp.name, "killer", pp.killer, "alive", aliveCount());
        Player self = Bukkit.getPlayer(pp.id);
        if (why != Reason.DISCONNECT && self != null) self.sendMessage(pl.msgMap("ffa.you-eliminated", ph));
        String path = switch (why) {
            case DEATH -> pp.killer.isEmpty() ? "ffa.eliminated-death" : "ffa.eliminated-killed";
            case BORDER -> "ffa.eliminated-border";
            case DISCONNECT -> "ffa.eliminated-disconnect";
            case LEFT -> "ffa.eliminated-left";
        };
        for (P o : players.values()) {
            if (o.left) continue;
            Player m = Bukkit.getPlayer(o.id);
            if (m != null) m.sendMessage(pl.msgMap(path, ph));
        }
        if ((why == Reason.BORDER || why == Reason.LEFT) && self != null) pl.sched.entity(self, () -> restoreFor(self, true, null));
        // DEATH: restored by the respawn handler. DISCONNECT: restored by the quit handler (and again on join if needed).
        checkLastStanding();
    }

    /** Only an announcement: the event keeps running until an admin stops it. */
    private void checkLastStanding() {
        int alive = aliveCount();
        if (alive > 1) { lastTold = false; return; }
        if (alive == 1 && players.size() >= 2 && !lastTold) {
            lastTold = true;
            for (P p : players.values()) if (p.alive && !p.left) {
                Bukkit.getServer().sendMessage(pl.msg("ffa.last-standing", "player", p.name));
                break;
            }
        }
    }

    private void resolveWinners() {
        ConfigurationSection s = settings();
        List<P> c = new ArrayList<>();
        for (P p : players.values()) if (p.alive && !p.left) c.add(p);
        if (c.isEmpty()) { result = Result.NONE; return; }
        for (String rule : s.getStringList("winner.tie-breaker")) {
            if (c.size() <= 1) break;
            switch (rule.trim().toUpperCase(Locale.ROOT)) {
                case "KILLS" -> c = best(c, p -> p.kills, true);
                case "HEALTH" -> c = best(c, p -> p.health, true);
                case "CENTER" -> c = best(c, p -> p.dist, false);
                default -> { }
            }
        }
        if (c.size() > 1 && !"DRAW".equalsIgnoreCase(s.getString("winner.fallback", "RANDOM")))
            c = List.of(c.get(ThreadLocalRandom.current().nextInt(c.size())));
        List<UUID> ids = new ArrayList<>();
        for (P p : c) ids.add(p.id);
        winners = ids;
        result = Result.WINNER;
    }

    private static List<P> best(List<P> in, ToDoubleFunction<P> f, boolean max) {
        double b = max ? -Double.MAX_VALUE : Double.MAX_VALUE;
        for (P p : in) b = max ? Math.max(b, f.applyAsDouble(p)) : Math.min(b, f.applyAsDouble(p));
        List<P> out = new ArrayList<>();
        for (P p : in) if (Math.abs(f.applyAsDouble(p) - b) < 1e-9) out.add(p);
        return out;
    }

    // =====================================================================================================
    // stop
    // =====================================================================================================
    @Override
    public void onStop(ActiveEvent ae) {
        if (run != ae) return;
        boolean shutdown = !pl.isEnabled();
        boolean timeUp = !shutdown && ae.secondsLeft() <= 0;
        synchronized (this) {
            if (result == null) {
                if (shutdown || suppressWinner) result = Result.CANCELLED;
                else resolveWinners();                  // admin stop (or timer): the last player standing is crowned
            }
        }
        run = null;                                      // from here on every restriction and listener is off
        Result res = result;
        List<UUID> won = winners;
        Map<UUID, P> snapshot = new ConcurrentHashMap<>(players);
        border = null;
        players.clear(); warned.clear(); prompted.clear(); placed.clear(); menuAt.clear();

        Rewards.Entry reward = Rewards.section(settings().getConfigurationSection("rewards.winner"));
        Map<String, Object> ph = Text.ph();
        if (res == Result.WINNER) {
            List<String> names = new ArrayList<>();
            int kills = 0;
            for (UUID id : won) { P p = snapshot.get(id); if (p != null) { names.add(p.name); kills = Math.max(kills, p.kills); } }
            ph = Text.ph("player", String.join(", ", names), "kills", kills, "count", names.size());
            broadcast(won.size() > 1 ? "ffa.draw" : timeUp ? "ffa.winner-timeup" : "ffa.winner", ph);
            pl.fx.title(Bukkit.getServer(), pl.cfg.messages().getConfigurationSection("ffa.winner-title"), ph);
        } else if (res == Result.NONE) broadcast("ffa.no-winner", Text.ph());
        else if (res == Result.CANCELLED && !shutdown) broadcast("ffa.cancelled", Text.ph());

        // every online player gets their inventory back; offline ones are restored by the backup file on their next join
        final Map<String, Object> fph = ph;
        for (P m : snapshot.values()) {
            Player online = Bukkit.getPlayer(m.id);
            if (online == null) continue;
            boolean win = res == Result.WINNER && won.contains(m.id);
            Runnable after = !win || shutdown ? null : () -> {
                Rewards.give(pl, m.name, online, reward, Text.ph("uuid", m.id, "kills", m.kills));
                if (!reward.message().isBlank()) online.sendMessage(pl.text.render(pl.cfg.messages().getString("prefix", "") + reward.message(), fph));
            };
            Runnable job = () -> {
                try {
                    if (m.glowing) { m.glowing = false; online.removePotionEffect(PotionEffectType.GLOWING); }
                    restoreFor(online, true, after);
                } catch (Throwable t) { pl.getLogger().severe("FFA: restoring " + m.name + " failed (the backup file is kept): " + t); }
            };
            if (shutdown) job.run(); else pl.sched.entity(online, job);
        }
    }

    // =====================================================================================================
    // listeners
    // =====================================================================================================
    /** True while the player holds event items: from entering until their inventory is restored. */
    private boolean carrying(Player p) { return store.has(p.getUniqueId()); }

    @EventHandler(priority = EventPriority.HIGH)
    public void onDeath(PlayerDeathEvent e) {
        Player dead = e.getEntity();
        if (!carrying(dead)) return;
        e.getDrops().clear();                       // nothing from the event may drop: the originals are on disk
        e.setKeepInventory(false);
        e.setKeepLevel(false);
        e.setDroppedExp(0);
        P pp = players.get(dead.getUniqueId());
        if (run == null || pp == null || pp.left || !pp.alive) return;
        Player k = dead.getKiller();
        eliminate(pp, Reason.DEATH, k == null ? null : k.getUniqueId(), k == null ? null : k.getName());
    }

    @EventHandler(priority = EventPriority.HIGH)
    public void onRespawn(PlayerRespawnEvent e) {
        Player p = e.getPlayer();
        Backup b = store.get(p.getUniqueId());
        if (b == null) return;
        Location o = b.origin();
        if (o != null) e.setRespawnLocation(o);      // straight back to the spot where the menu was opened
        pl.sched.entityLater(p, () -> restoreFor(p, o == null, null), 3);
    }

    @EventHandler(priority = EventPriority.LOWEST)
    public void markQuit(PlayerQuitEvent e) {
        UUID id = e.getPlayer().getUniqueId();
        if (store.has(id) || players.containsKey(id)) quitting.add(id);     // removed again on join
    }

    @EventHandler(priority = EventPriority.NORMAL)
    public void onQuit(PlayerQuitEvent e) {
        Player p = e.getPlayer();
        UUID id = p.getUniqueId();
        prompted.remove(id);
        menuAt.remove(id);
        P pp = players.get(id);
        if (pp != null && !pp.left && pp.alive && pp.entered && run != null && settings().getInt("participants.rejoin-seconds", 180) > 0) {
            pp.quitAt = System.currentTimeMillis();       // may come back within rejoin-seconds and stays in; the backup file keeps their items safe meanwhile
            return;
        }
        if (pp != null && !pp.left && run != null) { pp.left = true; if (pp.alive) eliminate(pp, Reason.DISCONNECT, null, null); }
        if (store.has(id) && !p.isDead()) {
            try {
                Backup b = store.get(id);
                if (b != null && b.contents != null) applyInventory(p, b);     // inventory back before the player data is saved; the file stays until the next join finishes the teleport
                clearMarks(p);
            } catch (Throwable t) { pl.getLogger().warning("FFA: could not restore " + p.getName() + " on quit (the backup file is kept): " + t); }
        }
    }

    @EventHandler(priority = EventPriority.NORMAL)
    public void onJoin(PlayerJoinEvent e) {
        Player p = e.getPlayer();
        UUID id = p.getUniqueId();
        quitting.remove(id);
        P back = players.get(id);
        if (run != null && back != null && back.quitAt > 0 && !back.left
                && System.currentTimeMillis() - back.quitAt > settings().getInt("participants.rejoin-seconds", 180) * 1000L) {
            back.quitAt = 0;                               // rule 9: back after more than 3 minutes = out, even if the tick has not run yet
            back.left = true;
            eliminate(back, Reason.DISCONNECT, null, null);
        }
        if (run != null && back != null && back.quitAt > 0 && !back.left) {          // came back in time: still in the event
            back.quitAt = 0;
            pl.sched.entityLater(p, () -> { showBorder(p); p.sendMessage(pl.msg("ffa.rejoin-welcome")); }, 10);   // the per-player border does not survive a relog
            return;
        }
        boolean tooLate = run != null && back != null && back.left && store.has(id);
        pl.sched.entityLater(p, () -> {
            recover(p);                                    // items back + teleported to where they joined from
            if (tooLate) p.sendMessage(pl.msg("ffa.rejoin-too-late", "minutes", Math.max(1, settings().getInt("participants.rejoin-seconds", 180) / 60)));
        }, 10);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onMove(PlayerMoveEvent e) {
        ActiveEvent ae = run;
        if (ae == null || !e.hasChangedPosition()) return;
        P pp = players.get(e.getPlayer().getUniqueId());
        if (pp == null || pp.left || !pp.alive || !pp.entered) return;
        Location to = e.getTo();
        if (to == null || !to.getWorld().equals(world)) return;
        double r = radiusAt(elapsed(ae)) + 0.4;
        pushFromBorder(e.getPlayer(), to, r - 0.4);
        double dTo = outside(to.getX(), to.getZ(), r);
        if (dTo <= 0) return;
        Location from = e.getFrom();
        double dFrom = outside(from.getX(), from.getZ(), r);
        if (dFrom > 0 && dTo < dFrom) return;
        e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onTeleport(PlayerTeleportEvent e) {
        ActiveEvent ae = run;
        if (ae == null) return;
        Player p = e.getPlayer();
        UUID id = p.getUniqueId();
        Location to = e.getTo();
        if (to == null || internalTp.contains(id) || p.hasPermission("eventcore.bypass")) return;
        P pp = players.get(id);
        if (pp != null && !pp.left && pp.entered) {
            if (to.getWorld().equals(world) && outside(to.getX(), to.getZ(), radiusAt(elapsed(ae))) <= 0) return;   // inside the current border: fine
            e.setCancelled(true);                                  // pearls, portals, commands: nobody leaves mid-event (use /ffa leave)
            p.sendActionBar(pl.msg("ffa.cannot-leave"));
            return;
        }
        if (inArena(to) && settings().getBoolean("protect-arena-entry", true)) {
            e.setCancelled(true);
            p.sendMessage(pl.msg("ffa.arena-closed"));
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onPvp(EntityDamageByEntityEvent e) {
        if (run == null || !(e.getEntity() instanceof Player victim)) return;
        Player attacker = attackerOf(e);
        if (attacker == null || attacker == victim) return;
        P v = players.get(victim.getUniqueId()), a = players.get(attacker.getUniqueId());
        if (v == null || a == null || v.left || a.left) return;
        long grace = settings().getLong("participants.grace-seconds", 10) * 1000L, now = System.currentTimeMillis();
        if (now - v.enteredAt < grace || now - a.enteredAt < grace) {      // spawn protection: nobody hits, nobody gets hit right after entering
            e.setCancelled(true);
            attacker.sendActionBar(pl.msg("ffa.grace"));
        }
    }

    /** Combat bookkeeping: any hit between two event players resets both no-combat timers and removes the glow. */
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onCombat(EntityDamageByEntityEvent e) {
        if (run == null || !(e.getEntity() instanceof Player victim)) return;
        Player attacker = attackerOf(e);
        if (attacker == null || attacker == victim) return;
        P v = players.get(victim.getUniqueId()), a = players.get(attacker.getUniqueId());
        if (v == null || a == null || v.left || a.left || !v.alive || !a.alive) return;
        long now = System.currentTimeMillis();
        v.lastCombat = now; a.lastCombat = now;
        unglow(victim, v);
        unglow(attacker, a);
    }

    private void unglow(Player p, P pp) {
        if (!pp.glowing) return;
        pp.glowing = false;
        pl.sched.entity(p, () -> p.removePotionEffect(PotionEffectType.GLOWING));
    }

    private static Player attackerOf(EntityDamageByEntityEvent e) {
        return e.getDamager() instanceof Player a ? a : e.getDamager() instanceof Projectile pr && pr.getShooter() instanceof Player a2 ? a2 : null;
    }

    // ---- anti-camping: nothing can be built higher than the limit above the surface ----
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onPlaceCheck(BlockPlaceEvent e) {
        if (run == null || !isMember(e.getPlayer().getUniqueId())) return;
        int max = settings().getInt("anti-camp.max-height", 30);
        if (max <= 0) return;
        var b = e.getBlock();
        if (b.getY() - (surfaceY(b.getWorld(), b.getX(), b.getZ()) + 1) > max) {
            e.setCancelled(true);
            e.getPlayer().sendActionBar(pl.msg("ffa.build-limit", "blocks", max));
        }
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlaced(BlockPlaceEvent e) {
        if (run != null && isMember(e.getPlayer().getUniqueId())) placed.add(key(e.getBlock().getX(), e.getBlock().getY(), e.getBlock().getZ()));
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onBroken(BlockBreakEvent e) {
        if (run != null && !placed.isEmpty()) placed.remove(key(e.getBlock().getX(), e.getBlock().getY(), e.getBlock().getZ()));
    }

    // ---- kit / duplication protection: nothing leaves the player's own inventory ----
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onDrop(PlayerDropItemEvent e) {
        if (!carrying(e.getPlayer())) return;
        e.setCancelled(true);
        e.getPlayer().sendActionBar(pl.msg("ffa.no-drop"));
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onPickup(EntityPickupItemEvent e) {
        if (e.getEntity() instanceof Player p && carrying(p)) e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onOpen(InventoryOpenEvent e) {
        if (!(e.getPlayer() instanceof Player p) || !carrying(p)) return;
        Inventory top = e.getInventory();
        InventoryHolder h = top.getHolder();
        boolean container = top.getType() == InventoryType.ENDER_CHEST || h instanceof Container || h instanceof DoubleChest
                || (h instanceof Entity en && !(en instanceof Player) && top.getType() != InventoryType.MERCHANT);
        if (!container) return;
        e.setCancelled(true);
        p.sendActionBar(pl.msg("ffa.no-containers"));
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onEntityInteract(PlayerInteractEntityEvent e) {
        if (carrying(e.getPlayer()) && (e.getRightClicked() instanceof ItemFrame || e.getRightClicked() instanceof org.bukkit.entity.ArmorStand || e.getRightClicked() instanceof Allay))
            e.setCancelled(true);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onArmorStand(PlayerArmorStandManipulateEvent e) {
        if (carrying(e.getPlayer())) e.setCancelled(true);
    }

    // ---- command restrictions: whitelist, only while the event is active, only for event players ----
    @EventHandler(priority = EventPriority.LOWEST, ignoreCancelled = true)
    public void onCommand(PlayerCommandPreprocessEvent e) {
        if (run == null) return;
        ConfigurationSection s = settings();
        if (!s.getBoolean("commands.restrict", true)) return;
        Player p = e.getPlayer();
        if (p.hasPermission("eventcore.bypass")) return;
        boolean everyone = "EVERYONE".equalsIgnoreCase(s.getString("commands.scope", "EVENT_PLAYERS"));
        if (!everyone && !isMember(p.getUniqueId())) return;
        String msg = e.getMessage().trim();
        if (msg.startsWith("/")) msg = msg.substring(1);
        String[] tok = msg.toLowerCase(Locale.ROOT).split("\\s+");
        if (tok.length == 0 || tok[0].isEmpty()) return;
        String root = tok[0].contains(":") ? tok[0].substring(tok[0].indexOf(':') + 1) : tok[0];
        if (allowed(root, s)) return;
        e.setCancelled(true);
        p.sendMessage(pl.msg("ffa.command-blocked", "command", "/" + root));
    }

    private boolean allowed(String root, ConfigurationSection s) {
        Set<String> allow = new HashSet<>();
        for (String a : s.getStringList("commands.allowed")) allow.add(a.trim().toLowerCase(Locale.ROOT).replaceFirst("^/", ""));
        allow.add("ffa"); allow.add("tpffa");
        if (allow.contains(root)) return true;
        try {
            Command c = Bukkit.getCommandMap().getCommand(root);
            if (c == null) return false;
            if (allow.contains(c.getName().toLowerCase(Locale.ROOT))) return true;
            for (String a : c.getAliases()) if (allow.contains(a.toLowerCase(Locale.ROOT))) return true;
        } catch (Throwable ignored) { }
        return false;
    }

    // ---- /ffa leave ----
    /** The player leaves the running event on their own: restored and teleported back to the menu spot. Player's own thread. */
    public boolean leave(Player p) {
        P pp = players.get(p.getUniqueId());
        if (run == null || pp == null || pp.left || !pp.alive) return false;
        eliminate(pp, Reason.LEFT, null, null);
        return true;
    }
}
