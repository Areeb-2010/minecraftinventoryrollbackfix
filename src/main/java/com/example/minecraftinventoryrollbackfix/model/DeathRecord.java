package com.example.minecraftinventoryrollbackfix.model;

import java.util.Collections;
import java.util.List;
import org.bukkit.Location;
import org.bukkit.inventory.ItemStack;

public class DeathRecord {

    private final long deathId;
    private final long createdAtMillis;
    private final String worldName;
    private final Location deathLocation;
    private final List<ItemStack> droppedItems;
    private boolean restored;

    public DeathRecord(
            long deathId,
            long createdAtMillis,
            String worldName,
            Location deathLocation,
            List<ItemStack> droppedItems,
            boolean restored) {
        this.deathId = deathId;
        this.createdAtMillis = createdAtMillis;
        this.worldName = worldName;
        this.deathLocation = deathLocation;
        this.droppedItems = droppedItems;
        this.restored = restored;
    }

    public long getDeathId() {
        return deathId;
    }

    public long getCreatedAtMillis() {
        return createdAtMillis;
    }

    public String getWorldName() {
        return worldName;
    }

    public Location getDeathLocation() {
        return deathLocation;
    }

    public List<ItemStack> getDroppedItems() {
        return Collections.unmodifiableList(droppedItems);
    }

    public boolean isRestored() {
        return restored;
    }

    public void setRestored(boolean restored) {
        this.restored = restored;
    }
}
