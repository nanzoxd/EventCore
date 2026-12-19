package com.eventcore.event;

import com.eventcore.EventCorePlugin;
import com.eventcore.event.EventManager.ActiveEvent;
import com.eventcore.util.Sched;
import io.papermc.paper.threadedregions.scheduler.ScheduledTask;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.entity.Player;
import org.bukkit.util.Vector;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Slippery Floors: every floor behaves like ice. Each tick a player on the ground keeps their momentum: when they stop
 * pushing, their last horizontal speed fades out by settings.friction per tick instead of stopping at once.
 * Sneaking brakes (settings.sneak-friction). Flying, gliding, swimming and vehicles are left alone.
 */
public final class SlipperyFloorsEvent extends GameEvent {
    private final Map<UUID, Location> last = new ConcurrentHashMap<>();
    private final Map<UUID, Vector> slide = new ConcurrentHashMap<>();
    private ScheduledTask task;

    public SlipperyFloorsEvent(EventCorePlugin pl) { super(pl, "slippery_floors"); }

    @Override public void onStart(ActiveEvent ae) {
        Sched.cancel(task);
        task = pl.sched.globalTimer(t -> {
            if (!active()) return;
            for (Player p : Bukkit.getOnlinePlayers()) pl.sched.entity(p, () -> glide(p));
        }, 1, 1);
    }

    @Override public void onStop(ActiveEvent ae) {
        Sched.cancel(task);
        task = null;
        last.clear();
        slide.clear();
    }

    @Override protected void doStrip(Player p) { last.remove(p.getUniqueId()); slide.remove(p.getUniqueId()); }

    private void glide(Player p) {
        UUID id = p.getUniqueId();
        Location now = p.getLocation(), prev = last.put(id, now);
        GameMode gm = p.getGameMode();
        if (prev == null || prev.getWorld() != now.getWorld() || !p.isOnGround() || p.isFlying() || p.isGliding() || p.isSwimming()
                || p.isInsideVehicle() || gm == GameMode.SPECTATOR) { slide.remove(id); return; }
        Vector moved = new Vector(now.getX() - prev.getX(), 0, now.getZ() - prev.getZ());
        double f = Math.max(0.5, Math.min(0.99, settings().getDouble("friction", 0.93)));
        if (p.isSneaking()) f = Math.min(f, Math.max(0.3, settings().getDouble("sneak-friction", 0.6)));
        Vector s = slide.getOrDefault(id, new Vector()).clone().multiply(f);
        if (moved.length() >= s.length()) { slide.put(id, moved); return; }   // the player is pushing harder than the slide: follow them
        if (s.length() < 0.01) { slide.remove(id); return; }
        slide.put(id, s);
        p.setVelocity(new Vector(s.getX(), p.getVelocity().getY(), s.getZ()));
    }
}
