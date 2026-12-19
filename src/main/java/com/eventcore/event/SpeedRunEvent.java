package com.eventcore.event;

import com.eventcore.EventCorePlugin;
import com.eventcore.event.EventManager.ActiveEvent;
import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.NamespacedKey;
import org.bukkit.attribute.Attribute;
import org.bukkit.attribute.AttributeInstance;
import org.bukkit.attribute.AttributeModifier;
import org.bukkit.entity.Player;
import org.bukkit.inventory.EquipmentSlotGroup;

import java.util.ArrayList;
import java.util.Map;

/** Speed Run: everyone is faster (keyed movement speed modifier) but hunger drains faster (extra exhaustion every second). */
public final class SpeedRunEvent extends GameEvent {
    private final NamespacedKey modKey;

    public SpeedRunEvent(EventCorePlugin pl) {
        super(pl, "speed_run");
        modKey = new NamespacedKey(pl, "speed_run_speed");
    }

    private double bonus() { return Math.max(0.0, settings().getDouble("speed-bonus", 0.3)); }
    private double exhaustion() { return Math.max(0.0, settings().getDouble("exhaustion-per-second", 0.3)); }

    @Override public Map<String, Object> extra(ActiveEvent ae) { return Map.of("percent", String.valueOf(Math.round(bonus() * 100))); }

    @Override protected void doApply(Player p) {
        AttributeInstance a = p.getAttribute(Attribute.MOVEMENT_SPEED);
        if (a == null) return;
        removeMod(a);
        if (bonus() > 0) a.addModifier(new AttributeModifier(modKey, bonus(), AttributeModifier.Operation.ADD_SCALAR, EquipmentSlotGroup.ANY));
    }

    @Override protected void doStrip(Player p) {
        AttributeInstance a = p.getAttribute(Attribute.MOVEMENT_SPEED);
        if (a != null) removeMod(a);
    }

    @Override public void sweep(Player p) {
        if (active()) return;
        doStrip(p);
    }

    private void removeMod(AttributeInstance a) {
        for (AttributeModifier m : new ArrayList<>(a.getModifiers())) if (m.getKey().equals(modKey)) a.removeModifier(m);
    }

    @Override public void onSecond(ActiveEvent ae, int left) {
        double ex = exhaustion();
        if (ex <= 0) return;
        for (Player p : Bukkit.getOnlinePlayers()) pl.sched.entity(p, () -> {
            GameMode gm = p.getGameMode();
            if (gm == GameMode.SURVIVAL || gm == GameMode.ADVENTURE) p.setExhaustion(Math.min(40f, p.getExhaustion() + (float) ex));
        });
    }
}
