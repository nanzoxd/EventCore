package com.eventcore.gui;

import com.eventcore.EventCorePlugin;
import com.eventcore.util.Mouse;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.Sound;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.InventoryHolder;
import org.bukkit.inventory.ItemFlag;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * "Do you want to join the FFA?" menu: identical layout and flow to the Natural Disaster menu.
 * Opening it records the exact spot the player stands on: that is where they return to when they die or leave.
 * Yes: the original inventory is saved, the kit is given and the player is teleported into the arena.
 */
public final class FfaInviteGui implements Listener {
    private static final int YES = 11, INFO = 13, NO = 15;
    private static final String NAME = "<gradient:#9babc7:#E7E7E7:#E7E7E7>";
    private static final String NAME_END = "</gradient>";

    static final class Holder implements InventoryHolder {
        Inventory inv;
        @Override public Inventory getInventory() { return inv; }
    }

    private final EventCorePlugin pl;

    public FfaInviteGui(EventCorePlugin pl) { this.pl = pl; }

    private ItemStack button(Material m, String name, List<String> lore, Map<String, Object> ph) {
        ItemStack it = new ItemStack(m);
        ItemMeta meta = it.getItemMeta();
        meta.displayName(pl.text.item(name, ph));
        if (lore != null && !lore.isEmpty()) {
            List<net.kyori.adventure.text.Component> l = new ArrayList<>();
            for (String line : lore) l.add(pl.text.item(line, ph));
            meta.lore(l);
        }
        meta.addItemFlags(ItemFlag.values());
        it.setItemMeta(meta);
        return it;
    }

    /** Must be called on the player's own thread. */
    public void open(Player p) {
        pl.ffa.noteMenuSpot(p);                       // the "come back here" location
        Holder h = new Holder();
        h.inv = Bukkit.createInventory(h, 27, pl.text.render(NAME + "ffa" + NAME_END, Map.of()));
        ItemStack pane = button(Material.GRAY_STAINED_GLASS_PANE, " ", null, Map.of());
        for (int i = 0; i < 27; i++) h.inv.setItem(i, pane);

        Map<String, Object> ph = pl.ffa.statusPlaceholders();
        h.inv.setItem(YES, button(Material.LIME_CONCRETE, NAME + "yes, take me to the arena" + NAME_END, List.of(
                "<color:#a8a8a8>last player standing wins</color>",
                "<color:#a8a8a8>you get the event kit, your items are kept safe</color>",
                "<color:#7a7a7a>if you die or leave you return here with your items</color>",
                "", Mouse.left(pl, "join the ffa")), ph));
        h.inv.setItem(INFO, button(Material.IRON_SWORD, NAME + "ffa" + NAME_END, List.of(
                "<color:#a8a8a8>Time left: {time}</color>",
                "<color:#a8a8a8>Alive: {alive} of {total}</color>",
                "<color:#a8a8a8>Border: {radius} blocks</color>",
                "<color:#a8a8a8>Kit: {kit}</color>"), ph));
        h.inv.setItem(NO, button(Material.RED_CONCRETE, NAME + "no, stay here" + NAME_END, List.of(
                "<color:#a8a8a8>you are not teleported</color>",
                "<color:#7a7a7a>/tpffa opens this menu again</color>",
                "", Mouse.left(pl, "stay out")), ph));
        p.openInventory(h.inv);
        p.playSound(p.getLocation(), Sound.BLOCK_NOTE_BLOCK_CHIME, 0.7f, 1.2f);
    }

    @EventHandler
    public void onClick(InventoryClickEvent e) {
        if (!(e.getView().getTopInventory().getHolder() instanceof Holder h)) return;
        e.setCancelled(true);
        if (!(e.getWhoClicked() instanceof Player p) || e.getClickedInventory() != h.inv) return;
        int slot = e.getSlot();
        if (slot == YES) {
            p.closeInventory();
            pl.ffa.accept(p);
        } else if (slot == NO) {
            p.closeInventory();
            p.sendMessage(pl.msg("ffa.invite-declined"));
        }
    }

    @EventHandler
    public void onDrag(InventoryDragEvent e) {
        if (e.getView().getTopInventory().getHolder() instanceof Holder) e.setCancelled(true);
    }
}
