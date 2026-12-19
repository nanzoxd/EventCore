package com.eventcore.gui;

import com.eventcore.EventCorePlugin;
import com.eventcore.event.EventManager.ActiveEvent;
import com.eventcore.event.GameEvent;
import com.eventcore.util.Mouse;
import com.eventcore.util.Util;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemFlag;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;

import java.util.*;
import java.util.function.BiConsumer;
import java.util.function.Consumer;

/**
 * Admin menu (/eventcore gui), peach + gold theme from config.yml theme.*:
 *   main menu: mini events in four category rows (Combat, World, Fun, Utility), Config in slot 9, Event display | Close | Reload below;
 *   Config menu: Airdrop | Loot tables | Altar recipes | Ritual creator | Player hunt | Bounty | Quests
 * Every control line in a tooltip uses the mouse icons (see util/Mouse).
 * Events: left = on/off, right = start/stop, shift = duration +-5m.
 * Airdrop: every number is a stepper (left +, right -, shift x5). Everything else lives in the yml files.
 */
public final class AdminGui implements Listener {
    private static final MiniMessage MM = MiniMessage.miniMessage();
    private static final String AIR = "events.airdrop.settings.";

    static final class Page implements InventoryHolder {
        Inventory inv; Runnable fill;
        final Map<Integer, BiConsumer<Player, ClickType>> acts = new HashMap<>();
        @Override public Inventory getInventory() { return inv; }
    }

    private final EventCorePlugin pl;

    public AdminGui(EventCorePlugin pl) { this.pl = pl; }

    // ---------- theme helpers ----------
    String th(String key, String def) { return pl.cfg.config().getString("theme." + key, def); }
    private String fmt(String s) {
        return s.replace("%main%", th("main", "#ffffff")).replace("%soft%", th("soft", "#9a9a9a"))
                .replace("%good%", th("good", "#55ff7f")).replace("%bad%", th("bad", "#ff5555"))
                .replace("%warn%", th("warn", "#bdbdbd")).replace("%info%", th("info", "#a8a8a8")).replace("%white%", th("white", "#ffffff"));
    }
    /** Small caps for the fixed text of a line; whatever follows a %white% tag is a value and stays as written. */
    private String caps(String s) {
        int i = s.indexOf("<color:%white%>");
        if (i < 0) return pl.text.scTpl(s);
        return pl.text.scTpl(s.substring(0, i)) + s.substring(i);
    }
    private static final java.util.regex.Pattern LABEL = java.util.regex.Pattern.compile("^([A-Za-z][A-Za-z ]{1,20}):\\s?(.*)$");

    private List<String> gl(String key, List<String> def) {
        List<String> l = pl.cfg.config().getStringList("theme." + key);
        return l.size() < 2 ? def : l;
    }
    List<String> nameGrad() { return gl("name-gradient", List.of("#9babc7", "#E7E7E7", "#E7E7E7")); }
    private String grad(List<String> g) { return "<gradient:" + String.join(":", g) + ">"; }

    /** "Label: value" lore line: gradient label, white value (SMPCore-style status lines). */
    private String label(String s) {
        java.util.regex.Matcher m = LABEL.matcher(s);
        if (!m.matches()) return s;
        String rest = m.group(2);
        return grad(gl("label-gradient", List.of("#ffffff", "#a8a8a8"))) + m.group(1) + ":</gradient> "
                + (rest.isEmpty() || rest.startsWith("<") ? rest : "<color:%white%>" + rest);
    }

    Component mm(String s) { return MM.deserialize("<!italic>" + fmt(caps(s))); }
    private Component raw(String s) { return MM.deserialize("<!italic>" + fmt(s)); }

    ItemStack icon(Material m, String name, String... lore) { return build(m, name, true, nameGrad(), lore); }

    /** Like icon() but the name is shown as written (config keys, player names). */
    ItemStack iconRaw(Material m, String name, String... lore) { return build(m, name, false, nameGrad(), lore); }

    /** Name in its own gradient (events use their bossbar colours). */
    ItemStack iconG(Material m, String name, List<String> g, String... lore) { return build(m, name, true, g.size() < 2 ? nameGrad() : g, lore); }

    private ItemStack build(Material m, String name, boolean sc, List<String> g, String... lore) {
        ItemStack it = new ItemStack(m);
        ItemMeta meta = it.getItemMeta();
        String nm = grad(g) + name + "</gradient>";
        meta.displayName(sc ? mm(nm) : raw(nm));
        List<Component> l = new ArrayList<>();
        for (String s : lore) l.add(mm("<color:%info%>" + label(s)));
        meta.lore(l);
        meta.addItemFlags(ItemFlag.values());
        it.setItemMeta(meta);
        return it;
    }

    void open(Player p, String title, int rows, Consumer<Page> filler) { open(p, title, rows, true, filler); }

    /** fill = false: no border or filler glass at all (the page places only what it wants). */
    void open(Player p, String title, int rows, boolean fill, Consumer<Page> filler) {
        Page pg = new Page();
        String grad = title.equals("EventCore") ? String.join(":", pl.cfg.config().getStringList("eventcore-gradient").isEmpty()
                ? java.util.List.of("#808080", "#C4C4C4", "#808080") : pl.cfg.config().getStringList("eventcore-gradient")) : String.join(":", nameGrad());
        pg.inv = Bukkit.createInventory(pg, rows * 9, mm("<gradient:" + grad + ">" + title + "</gradient>"));
        pg.fill = () -> {
            pg.inv.clear();
            pg.acts.clear();
            if (fill) {
                ItemStack inner = icon(Material.GRAY_STAINED_GLASS_PANE, " "), edge = icon(Material.BLACK_STAINED_GLASS_PANE, " ");
                for (int i = 0; i < pg.inv.getSize(); i++) {
                    int row = i / 9, col = i % 9;
                    pg.inv.setItem(i, row == 0 || row == rows - 1 || col == 0 || col == 8 ? edge : inner);
                }
            }
            filler.accept(pg);
        };
        pg.fill.run();
        p.openInventory(pg.inv);
    }

    void set(Page pg, int slot, ItemStack it, BiConsumer<Player, ClickType> act) {
        pg.inv.setItem(slot, it);
        if (act != null) pg.acts.put(slot, act);
    }

    void back(Page pg, int slot) {
        set(pg, slot, icon(Material.ARROW, "Back", Mouse.left(pl, "go back")), (p, c) -> openConfig(p));
    }

    // ---------- pages ----------
    // Main menu layout: four category rows, each with the category icon in the middle slot and four events around it
    // (columns 2,3 | header | 5,6), so every row has the same spacing and is mirrored left to right.
    private static final String[] CAT_NAME = {"Combat", "World", "Fun", "Utility"};
    private static final Material[] CAT_ICON = {Material.DIAMOND_SWORD, Material.GRASS_BLOCK, Material.FIREWORK_ROCKET, Material.COMPARATOR};
    private static final String[][] CAT_EVENTS = {
            {"ffa", "vulnerable", "shieldless", "random_target"},
            {"natural_disaster", "miners_haven", "golden_trees", "healthy_feeder"},
            {"egg_hunt", "colour_item", "chat_question", "anonymous"},
            {"glow", "elo_buff", "locator_bar", "airdrop"}};
    private static final int[] CAT_COLS = {2, 3, 5, 6};

    /**
     * Main menu (6 rows, black glass border): the mini events grouped by category, the Config button in slot 9 (top-right)
     * and Event display | Close | Reload on the last row. The settings menus moved to the Config menu (openConfig).
     * The quest event is started from the Quests tile. An event that is not listed in CAT_EVENTS still gets a tile in the first free slot.
     */
    public void openMain(Player p) {
        Map<String, GameEvent> byId = new LinkedHashMap<>();
        for (GameEvent ev : pl.events.registry().values()) if (!ev.id().equals("quest")) byId.put(ev.id(), ev);
        open(p, "EventCore", 6, pg -> {
            Set<Integer> used = new HashSet<>();
            Set<String> placed = new HashSet<>();
            for (int r = 0; r < CAT_NAME.length; r++) {
                int row = (r + 1) * 9, count = 0, running = 0;
                for (int i = 0; i < CAT_EVENTS[r].length; i++) {
                    GameEvent ev = byId.get(CAT_EVENTS[r][i]);
                    if (ev == null) continue;
                    placeEvent(pg, row + CAT_COLS[i], ev);
                    used.add(row + CAT_COLS[i]);
                    placed.add(ev.id());
                    count++;
                    if (pl.events.isActive(ev.id())) running++;
                }
                set(pg, row + 4, icon(CAT_ICON[r], CAT_NAME[r], "Events: <color:%white%>" + count, "Running: <color:%white%>" + running), null);
                used.add(row + 4);
            }
            for (GameEvent ev : byId.values()) {                // safety net: never hide an event
                if (placed.contains(ev.id())) continue;
                for (int sl = 10; sl < 44; sl++) {
                    if (sl % 9 == 0 || sl % 9 == 8 || used.contains(sl)) continue;
                    placeEvent(pg, sl, ev);
                    used.add(sl);
                    break;
                }
            }
            set(pg, 7, icon(Material.FIREWORK_ROCKET, "Auto roulette", "Status: " + (pl.roulette.enabled() ? "<color:%good%>On" : "<color:%bad%>Off"),
                    "Next: <color:%white%>" + (pl.roulette.spinning() ? "Rolling" : com.eventcore.event.EventPlaceholders.fmt(pl.roulette.secondsUntilNext())), "", Mouse.left(pl, "open")), (pl2, c) -> pl.rouletteGui.open(pl2));
            set(pg, 8, icon(Material.COMMAND_BLOCK, "Config", "Airdrop, loot tables, altar recipes.", "Ritual creator, hunt, bounty, quests.", "", Mouse.left(pl, "open")), (pl2, c) -> openConfig(pl2));
            placeDisplay(pg, 47);
            set(pg, 49, icon(Material.BARRIER, "Close", "", Mouse.left(pl, "close")), (pl2, c) -> pl2.closeInventory());
            set(pg, 51, icon(Material.LIME_DYE, "Reload config", "Re-reads every config file after manual edits.", "", Mouse.left(pl, "reload")), (pl2, c) -> { pl.reloadAll(pl2); pl2.closeInventory(); });
        });
    }

    /** Config menu (slot 9 of the main menu): crates and crafting on the left, the ritual in the middle, hunting and quests on the right. */
    public void openConfig(Player p) {
        open(p, "Config", 4, pg -> {
            String go = Mouse.left(pl, "open");
            set(pg, 10, icon(Material.SHULKER_BOX, "Airdrop", "Fall time, spawn area, crate health.", "", go), (pl2, c) -> openAirdrop(pl2));
            set(pg, 11, icon(Material.CHEST, "Loot tables", "Edit what the crates drop.", "", go), (pl2, c) -> pl.lootGui.openTiers(pl2));
            set(pg, 12, icon(Material.ENCHANTING_TABLE, "Altar recipes", "Create and edit altar recipes.", "", go), (pl2, c) -> pl.altarGui.openList(pl2, 0));
            set(pg, 13, icon(Material.ENDER_EYE, "Ritual creator", "Open the ritual menu.", "", go), (pl2, c) -> pl.ritualGui.openMain(pl2));
            set(pg, 14, icon(Material.COMPASS, "Player hunt", "Live coordinates in the bossbar.", "Hunted players: <color:%white%>" + pl.hunt.count(), "", go), (pl2, c) -> pl.huntGui.openHunt(pl2));
            set(pg, 15, icon(Material.GOLDEN_SWORD, "Bounty", "Reward, timer, survive or get killed.", "Active bounties: <color:%white%>" + pl.bounty.count(), "", go), (pl2, c) -> pl.huntGui.openBounty(pl2));
            set(pg, 16, icon(Material.WRITABLE_BOOK, "Quests", "Quest event menu.", "Event: <color:%white%>" + (pl.quest.running ? (pl.quest.paused ? "Paused" : "Running " + pl.quest.timeLeft()) : "Off"), "", Mouse.left(pl, "open quests"), Mouse.right(pl, "quest admin")),
                    (pl2, c) -> { if (c.isRightClick()) pl.questAdmin.open(pl2); else pl.questGui.open(pl2); });
            set(pg, 19, icon(Material.FIREWORK_ROCKET, "Auto roulette", "Random event every few hours.", "Interval, pool and weights.", "", go), (pl2, c) -> pl.rouletteGui.open(pl2));
            set(pg, 20, icon(Material.NAME_TAG, "Placeholders", "Formats of %eventcore_event%.", "", go), (pl2, c) -> pl.configGui.open(pl2, "config", "placeholders", 0));
            set(pg, 27, icon(Material.ARROW, "Back", Mouse.left(pl, "go back")), (pl2, c) -> openMain(pl2));
            set(pg, 31, icon(Material.BARRIER, "Close", "", Mouse.left(pl, "close")), (pl2, c) -> pl2.closeInventory());
        });
    }

    Material eventIcon(String id) {
        return switch (id) {
            case "vulnerable" -> Material.REDSTONE;
            case "shieldless" -> Material.SHIELD;
            case "golden_trees" -> Material.OAK_SAPLING;
            case "anonymous" -> Material.PLAYER_HEAD;
            case "glow" -> Material.GLOWSTONE_DUST;
            case "elo_buff" -> Material.EXPERIENCE_BOTTLE;
            case "miners_haven" -> Material.DIAMOND_PICKAXE;
            case "healthy_feeder" -> Material.GOLDEN_APPLE;
            case "stubby_legs" -> Material.LEATHER_BOOTS;
            case "slippery_floors" -> Material.ICE;
            case "speed_run" -> Material.SUGAR;
            case "locator_bar" -> Material.COMPASS;
            case "random_target" -> Material.TARGET;
            case "airdrop" -> Material.BEACON;
            case "egg_hunt" -> Material.TURTLE_EGG;
            case "natural_disaster" -> Material.LIGHTNING_ROD;
            case "ffa" -> Material.IRON_SWORD;
            case "chat_question" -> Material.WRITABLE_BOOK;
            case "quest" -> Material.ENCHANTED_BOOK;
            case "colour_item" -> Material.MAGENTA_DYE;
            default -> Material.PAPER;
        };
    }

    /** One event as a feature tile: description, status, duration and the click actions. */
    private void placeEvent(Page pg, int slot, GameEvent ev) {
        boolean on = ev.sec().getBoolean("enabled", true);
        ActiveEvent ae = pl.events.active(ev.id());
        String state = ae != null ? "<color:%good%>Running " + Util.mmss(ae.secondsLeft()) : on ? "<color:%good%>Enabled" : "<color:%bad%>Disabled";
        int dur = ev.sec().getInt("duration-minutes", 10);
        String id = ev.id();
        String desc = ev.sec().getString("description", "");
        set(pg, slot, iconG(eventIcon(id), Util.title(ev.displayName()), ev.sec().getStringList("bossbar.gradient"),
                desc.isEmpty() ? "" : "<color:%soft%>" + desc.replace("<", "").replace(">", ""),
                "Status: " + state,
                "Duration: <color:%white%>" + dur + " min",
                "",
                Mouse.left(pl, on ? "disable" : "enable"),
                Mouse.right(pl, (ae != null ? "stop" : "start") + " now"),
                Mouse.shiftLeft(pl, "duration +5 min"),
                Mouse.shiftRight(pl, "duration -5 min"),
                Mouse.drop(pl, "edit all settings")), (pl2, c) -> {
            String path = "events." + id + ".";
            if (c == ClickType.DROP || c == ClickType.CONTROL_DROP) {
                pl.configGui.open(pl2, "events", ev.sec().isConfigurationSection("settings") ? "events." + id + ".settings" : "events." + id, 0);
                return;
            }
            if (c.isShiftClick()) {
                int nd = Math.max(1, ev.sec().getInt("duration-minutes", 10) + (c.isLeftClick() ? 5 : -5));
                pl.cfg.set("events", path + "duration-minutes", nd);
            } else if (c.isLeftClick()) {
                pl.cfg.set("events", path + "enabled", !ev.sec().getBoolean("enabled", true));
            } else if (c.isRightClick()) {
                if (pl.events.isActive(id)) pl.events.stop(id, true);
                else {
                    String err = pl.events.start(id, null, false);
                    if (err != null) pl2.sendMessage(pl.msg("errors." + err, "event", ev.displayName()));
                }
            }
            pl.afterConfigChange("events");
            pg.fill.run();
        });
    }

    private void placeDisplay(Page pg, int slot) {
        String dm = pl.cfg.config().getString("event-display", "BOSSBAR").toUpperCase(Locale.ROOT);
        set(pg, slot, icon(Material.OAK_SIGN, "Event display", "BOSSBAR, ACTIONBAR or BOTH", "Now: <color:%white%>" + dm, "", Mouse.left(pl, "switch")), (pl2, c) -> {
            String next = dm.equals("BOSSBAR") ? "ACTIONBAR" : dm.equals("ACTIONBAR") ? "BOTH" : "BOSSBAR";
            pl.cfg.set("config", "event-display", next);
            pg.fill.run();
        });
    }

    /** The events live in the main menu now. */
    public void openEvents(Player p) { openMain(p); }

    public void openAirdrop(Player p) {
        open(p, "Airdrop", 4, pg -> {
            stepper(pg, 10, Material.CLOCK, "Fall time (minutes)", "fall.duration-minutes", 1, 1, 120, true);
            stepper(pg, 11, Material.HOPPER, "Incoming countdown (seconds)", "spawn.incoming-seconds", 10, 1, 3600, false);
            stepper(pg, 12, Material.REPEATER, "Seconds between drops", "spawn.interval-seconds", 10, 5, 3600, false);
            stepper(pg, 13, Material.SHULKER_BOX, "Max crates per event", "spawn.max-crates", 1, 0, 100, false);
            stepper(pg, 14, Material.MAP, "Area: blocks each side", "spawn.area.half-size", 500, 100, 30000000, false);
            stepper(pg, 15, Material.IRON_BARS, "Locked after landing (s)", "land.lock-seconds", 1, 0, 120, false);
            stepper(pg, 16, Material.FEATHER, "Parachute chickens", "parachute.chickens", 1, 0, 16, false);
            int s = 19;
            for (String tier : pl.airdrop.tierIds())
                if (s <= 22) stepper(pg, s++, Material.SHULKER_BOX, Util.title(tier) + " crate health", "tiers." + tier + ".health", 1, 1, 500, false);
            String mode = pl.cfg.events().getString(AIR + "spawn.mode", "AREA");
            set(pg, 24, icon(Material.COMPASS, "Spawn mode", "Now: <color:%white%>" + mode,
                    "AREA = random spot in the square", "AROUND_PLAYER = near a random player", "", Mouse.left(pl, "switch")), (pl2, c) -> {
                pl.cfg.set("events", AIR + "spawn.mode", mode.equalsIgnoreCase("AREA") ? "AROUND_PLAYER" : "AREA");
                pl.afterConfigChange("events");
                pg.fill.run();
            });
            back(pg, 31);
        });
    }

    private void stepper(Page pg, int slot, Material m, String label, String path, double step, double min, double max, boolean dbl) {
        double v = pl.cfg.events().getDouble(AIR + path);
        String shown = dbl ? String.format(Locale.ROOT, "%.1f", v) : String.valueOf((long) v);
        set(pg, slot, icon(m, label, "Value: <color:%white%>" + shown, "", Mouse.left(pl, "+" + (long) step), Mouse.right(pl, "-" + (long) step), Mouse.shiftLeft(pl, "+" + (long) step * 5), Mouse.shiftRight(pl, "-" + (long) step * 5)),
                (p, c) -> {
                    double cur = pl.cfg.events().getDouble(AIR + path);
                    double nv = cur + (c.isLeftClick() ? 1 : -1) * step * (c.isShiftClick() ? 5 : 1);
                    nv = Math.max(min, Math.min(max, nv));
                    pl.cfg.set("events", AIR + path, dbl ? (Object) (Math.round(nv * 10.0) / 10.0) : (Object) (int) Math.round(nv));
                    pl.afterConfigChange("events");
                    pg.fill.run();
                });
    }

    // ---------- events ----------
    @EventHandler
    public void onDrag(InventoryDragEvent e) {
        if (e.getView().getTopInventory().getHolder() instanceof Page) e.setCancelled(true);
    }

    @EventHandler
    public void onClick(InventoryClickEvent e) {
        if (!(e.getView().getTopInventory().getHolder() instanceof Page pg) || !(e.getWhoClicked() instanceof Player p)) return;
        e.setCancelled(true);
        if (e.getClickedInventory() != e.getView().getTopInventory() || !p.hasPermission("eventcore.gui")) return;
        BiConsumer<Player, ClickType> a = pg.acts.get(e.getSlot());
        if (a != null) a.accept(p, e.getClick());
    }
}
