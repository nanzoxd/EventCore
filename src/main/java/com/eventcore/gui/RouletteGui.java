package com.eventcore.gui;

import com.eventcore.EventCorePlugin;
import com.eventcore.event.EventPlaceholders;
import com.eventcore.event.GameEvent;
import com.eventcore.util.Mouse;
import com.eventcore.util.Util;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.inventory.ClickType;

import java.util.*;

/**
 * Auto roulette menu (Config > Auto roulette, or slot 8 of the main menu):
 * on/off, interval, no-repeat, minimum players, retry time, spin now, timer reset, and every event as a pool tile
 * (LMB in/out of the pool, RMB weight +1, Shift+RMB weight -1). Chance is the weight share of the pool.
 */
public final class RouletteGui {
    private static final String P = "auto-roulette.";
    private static final int[] SLOTS = {19, 20, 21, 22, 23, 24, 25, 28, 29, 30, 31, 32, 33, 34, 37, 38, 39, 40, 41, 42, 43};
    private final EventCorePlugin pl;

    public RouletteGui(EventCorePlugin pl) { this.pl = pl; }

    private void save() { pl.afterConfigChange("events"); }

    public void open(Player p) {
        AdminGui a = pl.adminGui;
        a.open(p, "Auto roulette", 6, pg -> {
            boolean on = pl.roulette.enabled();
            a.set(pg, 10, a.icon(on ? Material.LIME_DYE : Material.GRAY_DYE, "Auto roulette", "Status: " + (on ? "<color:%good%>On" : "<color:%bad%>Off"), "", Mouse.left(pl, on ? "turn off" : "turn on")),
                    (pl2, c) -> { pl.cfg.set("events", P + "enabled", !pl.cfg.events().getBoolean(P + "enabled", true)); save(); pg.fill.run(); });
            number(pg, 11, Material.CLOCK, "Interval (minutes)", "interval-minutes", 120, 10, 5, 1440);
            boolean nr = pl.cfg.events().getBoolean(P + "no-repeat", true);
            a.set(pg, 12, a.icon(Material.COMPARATOR, "No repeat", "Status: " + (nr ? "<color:%good%>On" : "<color:%bad%>Off"), "The last winner is skipped next time.", "", Mouse.left(pl, "switch")),
                    (pl2, c) -> { pl.cfg.set("events", P + "no-repeat", !pl.cfg.events().getBoolean(P + "no-repeat", true)); save(); pg.fill.run(); });
            number(pg, 13, Material.PLAYER_HEAD, "Minimum players", "min-players", 1, 1, 1, 100);
            number(pg, 14, Material.REPEATER, "Retry after (minutes)", "retry-minutes", 5, 1, 1, 120);
            a.set(pg, 15, a.icon(Material.FIREWORK_ROCKET, "Spin now", "Starts the roulette right away.", "", Mouse.left(pl, "spin")), (pl2, c) -> {
                if (pl.roulette.spin(true)) pl2.closeInventory();
                else pl2.sendMessage(pl.msg("errors.nothing-to-start"));
            });
            a.set(pg, 16, a.icon(Material.SUGAR, "Next roll", "Next: <color:%white%>" + (pl.roulette.spinning() ? "Rolling" : EventPlaceholders.fmt(pl.roulette.secondsUntilNext())),
                    "", Mouse.left(pl, "restart the timer"), Mouse.right(pl, "all roulette settings")), (pl2, c) -> {
                if (c.isRightClick()) pl.configGui.open(pl2, "events", "auto-roulette", 0);
                else { pl.roulette.resetTimer(); pg.fill.run(); }
            });

            List<String> pool = pl.roulette.poolIds();
            int i = 0;
            for (GameEvent ev : pl.events.registry().values()) {
                if (ev.id().equals("quest") || !ev.sec().getBoolean("random-pool", true)) continue;
                if (i >= SLOTS.length) break;
                String id = ev.id();
                boolean in = pool.contains(id);
                double w = pl.roulette.weight(id);
                String chance = in && ev.sec().getBoolean("enabled", true) ? String.format(Locale.ROOT, "%.1f%%", pl.roulette.chance(id)) : "-";
                a.set(pg, SLOTS[i++], a.iconG(a.eventIcon(id), Util.title(ev.displayName()), ev.sec().getStringList("bossbar.gradient"),
                        "In pool: " + (in ? "<color:%good%>Yes" : "<color:%bad%>No"),
                        "Weight: <color:%white%>" + (w == Math.rint(w) ? String.valueOf((long) w) : String.valueOf(w)),
                        "Chance: <color:%white%>" + chance,
                        "", Mouse.left(pl, in ? "remove from pool" : "add to pool"), Mouse.right(pl, "weight +1"), Mouse.shiftRight(pl, "weight -1")), (pl2, c) -> {
                    if (c == ClickType.LEFT) {
                        List<String> cur = new ArrayList<>(pl.roulette.poolIds());
                        if (!cur.remove(id)) cur.add(id);
                        pl.cfg.set("events", P + "pool", cur);
                    } else if (c == ClickType.RIGHT || c == ClickType.SHIFT_RIGHT) {
                        double nw = Math.max(0, Math.min(100, pl.roulette.weight(id) + (c == ClickType.RIGHT ? 1 : -1)));
                        pl.cfg.set("events", P + "weights." + id, nw);
                    } else return;
                    save();
                    pg.fill.run();
                });
            }
            a.set(pg, 45, a.icon(Material.ARROW, "Back", Mouse.left(pl, "go back")), (pl2, c) -> pl.adminGui.openConfig(pl2));
            a.set(pg, 49, a.icon(Material.BARRIER, "Close", "", Mouse.left(pl, "close")), (pl2, c) -> pl2.closeInventory());
        });
    }

    private void number(AdminGui.Page pg, int slot, Material m, String label, String key, int def, int step, int min, int max) {
        AdminGui a = pl.adminGui;
        int v = pl.cfg.events().getInt(P + key, def);
        a.set(pg, slot, a.icon(m, label, "Value: <color:%white%>" + v, "", Mouse.left(pl, "+" + step), Mouse.right(pl, "-" + step), Mouse.shiftLeft(pl, "+" + step * 5), Mouse.shiftRight(pl, "-" + step * 5)), (p, c) -> {
            int cur = pl.cfg.events().getInt(P + key, def);
            int nv = Math.max(min, Math.min(max, cur + (c.isLeftClick() ? 1 : -1) * step * (c.isShiftClick() ? 5 : 1)));
            pl.cfg.set("events", P + key, nv);
            save();
            pg.fill.run();
        });
    }
}
