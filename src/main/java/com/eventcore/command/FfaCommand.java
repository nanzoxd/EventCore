package com.eventcore.command;

import com.eventcore.EventCorePlugin;
import com.eventcore.event.FfaEvent;
import com.eventcore.ffa.FfaKitManager;
import org.bukkit.Location;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabExecutor;
import org.bukkit.entity.Player;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * /ffa start [minutes] | stop | reset | setcenter | status | reload | join | tp | leave | kit &lt;create|delete|list|set|info&gt;   (/tpffa = tp)
 * stop = ends the event and crowns the last player standing. reset = ends it without a winner.
 */
public final class FfaCommand implements TabExecutor {
    private static final List<String> SUBS = List.of("start", "stop", "reset", "setcenter", "status", "reload", "join", "tp", "leave", "kit");
    private static final List<String> KIT_SUBS = List.of("create", "delete", "list", "set", "info");
    private static final String PATH = "events.ffa.settings.";
    private final EventCorePlugin pl;

    public FfaCommand(EventCorePlugin pl) { this.pl = pl; }

    private boolean can(CommandSender s, String sub) {
        if (sub.equals("tp") || sub.equals("join")) return s.hasPermission("eventcore.ffa.join");
        if (sub.equals("leave") || sub.equals("status")) return s.hasPermission("eventcore.ffa." + sub);
        return s.hasPermission("eventcore.admin") || s.hasPermission("eventcore.ffa.admin") || s.hasPermission("eventcore.ffa." + sub);
    }

    @Override
    public boolean onCommand(CommandSender s, Command c, String label, String[] a) {
        FfaEvent ev = pl.ffa;
        if (c.getName().equalsIgnoreCase("tpffa")) {
            if (!can(s, "tp")) { s.sendMessage(pl.msg("errors.no-permission")); return true; }
            if (!(s instanceof Player p)) { s.sendMessage(pl.msg("errors.player-only")); return true; }
            ev.openInvite(p);
            return true;
        }
        if (a.length == 0 || !SUBS.contains(a[0].toLowerCase(Locale.ROOT))) { s.sendMessage(pl.msg("ffa.usage")); return true; }
        String sub = a[0].toLowerCase(Locale.ROOT);
        if (!can(s, sub)) { s.sendMessage(pl.msg("errors.no-permission")); return true; }
        switch (sub) {
            case "start" -> {
                Integer minutes = null;
                if (a.length >= 2) {
                    try { minutes = Math.min(ev.maxMinutes(), Integer.parseInt(a[1])); if (minutes < 1) throw new NumberFormatException(); }
                    catch (NumberFormatException e) { s.sendMessage(pl.msg("errors.invalid-number", "input", a[1])); return true; }
                }
                String pre = ev.preflight();
                if (pre != null) { s.sendMessage(pl.msg(pre)); return true; }
                String err = pl.events.start(ev.id(), minutes, false);
                if (err != null) s.sendMessage(pl.msg("errors." + err, "event", ev.displayName()));
                else s.sendMessage(pl.msg("command.started", "event", ev.displayName()));
            }
            case "stop" -> {
                if (pl.events.stop(ev.id(), true)) s.sendMessage(pl.msg("command.stopped", "event", ev.displayName()));
                else s.sendMessage(pl.msg("errors.not-running", "event", ev.displayName()));
            }
            case "reset" -> {
                ev.cancelWithoutWinner();
                pl.events.stop(ev.id(), false);
                ev.sweepAll();
                s.sendMessage(pl.msg("ffa.reset"));
            }
            case "status" -> s.sendMessage(pl.msgMap(ev.running() ? "ffa.status-running" : "ffa.status-idle", ev.statusPlaceholders()));
            case "reload" -> pl.reloadAll(s);
            case "join", "tp" -> {
                if (!(s instanceof Player p)) { s.sendMessage(pl.msg("errors.player-only")); return true; }
                ev.openInvite(p);
            }
            case "leave" -> {
                if (!(s instanceof Player p)) { s.sendMessage(pl.msg("errors.player-only")); return true; }
                if (!ev.leave(p)) s.sendMessage(pl.msg("ffa.not-in"));
            }
            case "setcenter" -> {
                if (!(s instanceof Player p)) { s.sendMessage(pl.msg("errors.player-only")); return true; }
                Location l = p.getLocation();
                pl.cfg.set("events", PATH + "center.world", l.getWorld().getName());
                pl.cfg.set("events", PATH + "center.x", l.getBlockX() + 0.5);
                pl.cfg.set("events", PATH + "center.z", l.getBlockZ() + 0.5);
                pl.afterConfigChange("events");
                s.sendMessage(pl.msg("ffa.setcenter", "world", l.getWorld().getName(), "x", l.getBlockX(), "z", l.getBlockZ()));
            }
            case "kit" -> kit(s, a);
            default -> { }
        }
        return true;
    }

    /** /ffa kit create <name> (saves YOUR current inventory) | delete <name> | list | set <name> | info */
    private void kit(CommandSender s, String[] a) {
        FfaKitManager kits = pl.ffa.kits();
        String sub = a.length >= 2 ? a[1].toLowerCase(Locale.ROOT) : "";
        String name = a.length >= 3 ? FfaKitManager.normalize(a[2]) : "";
        switch (sub) {
            case "create" -> {
                if (!(s instanceof Player p)) { s.sendMessage(pl.msg("errors.player-only")); return; }
                if (!FfaKitManager.validName(name)) { s.sendMessage(pl.msg("ffa.kit-invalid-name")); return; }
                if (pl.ffa.backups().has(p.getUniqueId())) { s.sendMessage(pl.msg("ffa.kit-in-event")); return; }
                boolean existed = kits.exists(name);
                if (!kits.create(name, p.getInventory().getContents())) { s.sendMessage(pl.msg("ffa.kit-empty")); return; }
                s.sendMessage(pl.msg(existed ? "ffa.kit-updated" : "ffa.kit-created", "kit", name, "items", kits.itemCount(name)));
            }
            case "delete" -> {
                if (!kits.exists(name)) { s.sendMessage(pl.msg("ffa.kit-unknown", "kit", name)); return; }
                if (pl.ffa.running() && name.equalsIgnoreCase(pl.ffa.kitName())) { s.sendMessage(pl.msg("ffa.kit-in-use")); return; }
                kits.delete(name);
                s.sendMessage(pl.msg("ffa.kit-deleted", "kit", name));
            }
            case "set" -> {
                if (!kits.exists(name)) { s.sendMessage(pl.msg("ffa.kit-unknown", "kit", name)); return; }
                pl.cfg.set("events", PATH + "kit", name);
                pl.afterConfigChange("events");
                s.sendMessage(pl.msg("ffa.kit-set", "kit", name));
            }
            case "list" -> s.sendMessage(pl.msg("ffa.kit-list", "kits", kits.names().isEmpty() ? "-" : String.join(", ", kits.names()), "kit", pl.ffa.kitName()));
            case "info" -> s.sendMessage(pl.msg("ffa.kit-info", "kit", pl.ffa.kitName().isBlank() ? "-" : pl.ffa.kitName(), "items", kits.itemCount(pl.ffa.kitName())));
            default -> s.sendMessage(pl.msg("ffa.kit-usage"));
        }
    }

    @Override
    public List<String> onTabComplete(CommandSender s, Command c, String label, String[] a) {
        List<String> out = new ArrayList<>();
        if (a.length == 1) { for (String x : SUBS) if (can(s, x)) out.add(x); }
        else if (a.length == 2 && a[0].equalsIgnoreCase("start")) out.addAll(List.of("30", "60"));
        else if (a[0].equalsIgnoreCase("kit") && can(s, "kit")) {
            if (a.length == 2) out.addAll(KIT_SUBS);
            else if (a.length == 3 && List.of("delete", "set").contains(a[1].toLowerCase(Locale.ROOT))) out.addAll(pl.ffa.kits().names());
        }
        String last = a.length == 0 ? "" : a[a.length - 1].toLowerCase(Locale.ROOT);
        out.removeIf(x -> !x.toLowerCase(Locale.ROOT).startsWith(last));
        return out;
    }
}
