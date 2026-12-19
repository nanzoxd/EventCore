package com.eventcore.event;

import com.eventcore.EventCorePlugin;
import com.eventcore.event.EventManager.ActiveEvent;
import org.bukkit.NamespacedKey;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.attribute.AttributeModifier;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.inventory.EquipmentSlotGroup;

import java.util.ArrayList;
import java.util.Locale;
import java.util.Map;

/**
 * Stubby Legs: falls hurt more. Two parts, both configurable:
 *  - settings.safe-fall-reduction: blocks taken off the safe fall distance (vanilla 3), through a keyed attribute modifier
 *    (so it is always removable and survives nothing it should not),
 *  - settings.fall-damage-multiplier: fall damage is multiplied before armour and enchantments are applied.
 */
public final class StubbyLegsEvent extends GameEvent {
    private final NamespacedKey modKey;

    public StubbyLegsEvent(EventCorePlugin pl) {
        super(pl, "stubby_legs");
        modKey = new NamespacedKey(pl, "stubby_legs_fall");
    }

    private double multiplier() { return Math.max(1.0, settings().getDouble("fall-damage-multiplier", 2.0)); }
    private double reduction() { return Math.max(0.0, settings().getDouble("safe-fall-reduction", 1.0)); }

    private static String num(double d) { return d == Math.rint(d) ? String.valueOf((long) d) : String.format(Locale.ROOT, "%.1f", d); }

    @Override public Map<String, Object> extra(ActiveEvent ae) {
        return Map.of("multiplier", num(multiplier()), "reduction", num(reduction()));
    }

    @Override protected void doApply(Player p) {
        AttributeInstance a = p.getAttribute(Attribute.SAFE_FALL_DISTANCE);
        if (a == null) return;
        removeMod(a);
        double cut = Math.min(reduction(), Math.max(0.0, a.getBaseValue()));
        if (cut > 0) a.addModifier(new AttributeModifier(modKey, -cut, AttributeModifier.Operation.ADD_NUMBER, EquipmentSlotGroup.ANY));
    }

    @Override protected void doStrip(Player p) {
        AttributeInstance a = p.getAttribute(Attribute.SAFE_FALL_DISTANCE);
        if (a != null) removeMod(a);
    }

    @Override public void sweep(Player p) {
        if (active()) return;
        AttributeInstance a = p.getAttribute(Attribute.SAFE_FALL_DISTANCE);
        if (a != null) removeMod(a);
    }

    private void removeMod(AttributeInstance a) {
        for (AttributeModifier m : new ArrayList<>(a.getModifiers())) if (m.getKey().equals(modKey)) a.removeModifier(m);
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onFall(EntityDamageEvent e) {
        if (!active() || e.getCause() != EntityDamageEvent.DamageCause.FALL || !(e.getEntity() instanceof Player)) return;
        e.setDamage(e.getDamage() * multiplier());
    }
}
