package com.eventcore.event;

import com.eventcore.EventCorePlugin;
import com.eventcore.util.Sched;
import com.eventcore.util.Text;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.sound.Sound;
import org.bukkit.Bukkit;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.MemoryConfiguration;
import org.bukkit.configuration.file.YamlConfiguration;

import java.io.File;
import java.io.IOException;
import java.util.*;

/**
 * Automatic random mini event (events.yml: auto-roulette). Every interval-minutes a roulette spins in everyone's title:
 * the names of the pool flash by, slow down and stop on one event, which then starts.
 * The event picked last time is never picked again straight away (no-repeat). The next start time is kept in
 * roulette-state.yml so a restart does not reset the 2 hour timer.
 */
public final class EventRoulette {
    private static final List<String> DEFAULT_POOL = List.of("shieldless", "vulnerable", "golden_trees", "miners_haven",
            "locator_bar", "healthy_feeder", "stubby_legs", "slippery_floors", "speed_run");

    private final EventCorePlugin pl;
    private final File stateFile;
    private volatile long nextAt;
    private volatile String last = "";
    private volatile boolean spinning;
    private boolean armed;
    private ScheduledTask timer;

    public EventRoulette(EventCorePlugin pl) {
        this.pl = pl;
        this.stateFile = new File(pl.getDataFolder(), "roulette-state.yml");
    }

    // ---- state ----
    private ConfigurationSection sec() {
        ConfigurationSection s = pl.cfg.events().getConfigurationSection("auto-roulette");
        return s != null ? s : new MemoryConfiguration();
    }
    public boolean enabled() { return sec().getBoolean("enabled", true); }
    public boolean spinning() { return spinning; }
    private long intervalMs() { return Math.max(1, sec().getInt("interval-minutes", 120)) * 60_000L; }
    private long retryMs() { return Math.max(1, sec().getInt("retry-minutes", 5)) * 60_000L; }
    /** Seconds until the next automatic roll (0 while spinning or when it is due). */
    public int secondsUntilNext() { return (int) Math.max(0, (nextAt - System.currentTimeMillis() + 999) / 1000); }

    private void load() {
        if (!stateFile.exists()) return;
        YamlConfiguration y = YamlConfiguration.loadConfiguration(stateFile);
        nextAt = y.getLong("next-at", 0);
        last = y.getString("last", "");
    }

    private synchronized void save() {
        YamlConfiguration y = new YamlConfiguration();
        y.set("next-at", nextAt);
        y.set("last", last);
        try { y.save(stateFile); } catch (IOException ex) { pl.getLogger().warning("Could not save roulette-state.yml: " + ex.getMessage()); }
    }

    public void start() {
        load();
        timer = pl.sched.globalTimer(t -> tick(), 20, 20);
    }

    public void stop() { Sched.cancel(timer); save(); }

    private void tick() {
        long now = System.currentTimeMillis();
        if (!enabled()) { armed = false; return; }
        if (!armed) {                                   // just switched on (or first start): a fresh timer, unless a saved one is still valid
            armed = true;
            if (nextAt <= now) nextAt = now + intervalMs();
        }
        if (nextAt - now > intervalMs()) nextAt = now + intervalMs();   // the admin shortened the interval
        if (spinning || now < nextAt) return;
        spin(false);
    }

    // ---- picking ----
    /** Every enabled event of the configured pool, in config order. */
    private List<String> wheel() {
        List<String> ids = sec().getStringList("pool");
        if (ids.isEmpty()) ids = DEFAULT_POOL;
        List<String> out = new ArrayList<>();
        for (String raw : ids) {
            String id = pl.events.find(raw);
            if (id == null || out.contains(id)) continue;
            if (!pl.events.get(id).sec().getBoolean("enabled", true)) continue;
            out.add(id);
        }
        return out;
    }

    /** The configured pool as event ids (resolved, not filtered by enabled): what the GUI shows as "in the pool". */
    public List<String> poolIds() {
        List<String> ids = sec().getStringList("pool");
        if (ids.isEmpty()) ids = DEFAULT_POOL;
        List<String> out = new ArrayList<>();
        for (String raw : ids) { String id = pl.events.find(raw); if (id != null && !out.contains(id)) out.add(id); }
        return out;
    }

    /** Pick weight of an event (auto-roulette.weights.<id>, default 1). Higher = picked more often. */
    public double weight(String id) { return Math.max(0.0, sec().getDouble("weights." + id, 1.0)); }

    /** Chance in percent that this event wins a roll (weight share of the enabled pool; ignores momentary blockers). */
    public double chance(String id) {
        List<String> w = wheel();
        if (!w.contains(id)) return 0;
        double total = 0;
        for (String x : w) total += weight(x);
        return total <= 0 ? 100.0 / w.size() : weight(id) / total * 100.0;
    }

    /** Restarts the countdown from now (GUI button). */
    public void resetTimer() { nextAt = System.currentTimeMillis() + intervalMs(); save(); }

    /** Starts the roulette now. manual = from the command: ignores the player minimum and the timer. */
    public boolean spin(boolean manual) {
        if (spinning) return false;
        long now = System.currentTimeMillis();
        List<String> wheel = wheel();
        List<String> eligible = new ArrayList<>();
        for (String id : wheel) if (pl.events.blocker(id) == null) eligible.add(id);
        if (sec().getBoolean("no-repeat", true) && wheel.size() > 1) eligible.remove(last);
        boolean noPlayers = !manual && Bukkit.getOnlinePlayers().size() < Math.max(1, sec().getInt("min-players", 1));
        if (eligible.isEmpty() || noPlayers) {
            if (!manual) { nextAt = now + retryMs(); save(); }       // event limit reached / nobody online: try again soon
            return false;
        }
        String winner = weightedPick(eligible);
        spinning = true;
        nextAt = now + intervalMs();      // the timer restarts from this roll, so [random events][in 02:00:00] is correct while an event runs
        save();

        List<String> order = new ArrayList<>(wheel);
        Collections.shuffle(order);
        int size = order.size();
        int frames = Math.max(Math.max(3, size * 3), sec().getInt("spin-frames", 24));
        // the last frame is the winner: walk backwards from its position so the wheel lands exactly on it
        int begin = (((order.indexOf(winner) - (frames - 1)) % size) + size) % size;
        step(order, begin, 0, frames, winner);
        return true;
    }

    private String weightedPick(List<String> ids) {
        double total = 0;
        for (String id : ids) total += weight(id);
        java.util.concurrent.ThreadLocalRandom rnd = java.util.concurrent.ThreadLocalRandom.current();
        if (total <= 0) return ids.get(rnd.nextInt(ids.size()));
        double r = rnd.nextDouble() * total;
        for (String id : ids) { r -= weight(id); if (r < 0) return id; }
        return ids.get(ids.size() - 1);
    }

    private void step(List<String> order, int begin, int i, int frames, String winner) {
        if (!pl.isEnabled()) { spinning = false; return; }
        int size = order.size();
        if (i >= frames) { land(winner); return; }
        String cur = order.get((begin + i) % size);
        String prev = order.get(((begin + i - 1) % size + size) % size);
        String next = order.get((begin + i + 1) % size);
        double f = frames <= 1 ? 1.0 : i / (double) (frames - 1);
        show("titles.spin", cur, prev, next);
        tick("sounds.tick", 0.7f + 1.3f * (float) f);
        int slow = Math.max(2, sec().getInt("slow-ticks", 10));
        long delay = 2 + Math.round((slow - 2) * f * f);          // starts fast, slows down towards the end
        pl.sched.globalLater(() -> step(order, begin, i + 1, frames, winner), delay);
    }

    private void land(String winner) {
        show("titles.win", winner, winner, winner);
        tick("sounds.win", 1.0f);
        last = winner;
        save();
        long reveal = Math.max(1, sec().getInt("reveal-ticks", 40));
        pl.sched.globalLater(() -> {
            spinning = false;
            if (!pl.isEnabled()) return;
            int m = sec().getInt("duration-minutes", 0);
            String err = pl.events.start(winner, m > 0 ? m : null, false);
            if (err != null) {
                pl.getLogger().info("Roulette start of " + winner + " skipped: " + err);
                nextAt = System.currentTimeMillis() + retryMs();
                save();
            }
        }, reveal);
    }

    // ---- display ----
    private void show(String path, String id, String prevId, String nextId) {
        ConfigurationSection t = sec().getConfigurationSection(path);
        if (t == null) return;
        GameEvent ev = pl.events.get(id);
        if (ev == null) return;
        Map<String, Object> ph = Text.ph(
                "event", pl.text.sc(ev.displayName()),
                "prev", pl.text.sc(name(prevId)),
                "next", pl.text.sc(name(nextId)),
                "description", pl.text.sc(ev.sec().getString("description", "")),
                "gradient_raw", ev.gradientRaw(),
                "color_raw", ev.sec().getString("color", "#ffffff"));
        pl.fx.title(Bukkit.getServer(), t, ph);
    }

    private String name(String id) { GameEvent e = pl.events.get(id); return e == null ? id : e.displayName(); }

    /** Plays a sound section with its own pitch for this frame (the tick sound rises while the wheel spins). */
    private void tick(String path, float pitchMul) {
        ConfigurationSection s = sec().getConfigurationSection(path);
        if (s == null) return;
        String n = s.getString("sound", "");
        if (n.isBlank() || n.equalsIgnoreCase("none")) return;
        try {
            float pitch = path.endsWith("tick") ? (float) s.getDouble("pitch", 1.0) * pitchMul : (float) s.getDouble("pitch", 1.0);
            Bukkit.getServer().playSound(Sound.sound(Key.key(n.toLowerCase(Locale.ROOT)), Sound.Source.MASTER,
                    (float) s.getDouble("volume", 1.0), Math.max(0.5f, Math.min(2.0f, pitch))));
        } catch (Exception ignored) { }
    }
}
