package com.example.minecraftinventoryrollbackfix.listener;

import com.example.minecraftinventoryrollbackfix.InventoryRollbackAntiDupePlugin;
import com.example.minecraftinventoryrollbackfix.model.DeathRecord;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Logger;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Item;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.inventory.ItemStack;

public class DeathRestoreListener implements Listener {

    private static final List<String> RESTORE_COMMAND_PREFIXES = List.of(
            "/ir restore",
            "/inventoryrollback restore",
            "/inventoryrollbackplus restore");

    private final InventoryRollbackAntiDupePlugin plugin;
    private final Logger logger;
    private final AtomicLong deathIdGenerator = new AtomicLong();
    private final Map<UUID, DeathRecord> deathRecords = new HashMap<>();

    private final int maxRestorePerDeath;
    private final double dropScanRadius;
    private final long expiryMillis;

    public DeathRestoreListener(InventoryRollbackAntiDupePlugin plugin) {
        this.plugin = plugin;
        this.logger = plugin.getLogger();

        this.maxRestorePerDeath = plugin.getConfig().getInt("anti_dupe.max_restore_per_death", 1);
        this.dropScanRadius = plugin.getConfig().getDouble("anti_dupe.drop_scan_radius", 8.0);
        long expiryMinutes = plugin.getConfig().getLong("anti_dupe.record_expiry_minutes", 20L);
        this.expiryMillis = Math.max(1L, expiryMinutes) * 60_000L;

        long cleanupIntervalTicks = Math.max(20L, plugin.getConfig().getLong("anti_dupe.cleanup_interval_seconds", 60L) * 20L);
        Bukkit.getScheduler().runTaskTimer(plugin, this::cleanupExpiredRecords, cleanupIntervalTicks, cleanupIntervalTicks);
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onPlayerDeath(PlayerDeathEvent event) {
        Player player = event.getEntity();
        UUID playerId = player.getUniqueId();

        List<ItemStack> snapshot = event.getDrops().stream()
                .filter(item -> item != null && item.getType().isItem())
                .map(ItemStack::clone)
                .toList();

        long deathId = deathIdGenerator.incrementAndGet();
        DeathRecord record = new DeathRecord(
                deathId,
                System.currentTimeMillis(),
                player.getWorld().getName(),
                player.getLocation().clone(),
                snapshot,
                false);
        deathRecords.put(playerId, record);

        logger.info(String.format(
                "[anti-dupe] captured death record: uuid=%s deathId=%d drops=%d location=%s",
                playerId,
                deathId,
                snapshot.size(),
                formatLocation(record.getDeathLocation())));
    }

    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onCommandPreprocess(PlayerCommandPreprocessEvent event) {
        String message = event.getMessage().toLowerCase(Locale.ROOT);
        Optional<String> matchedPrefix = RESTORE_COMMAND_PREFIXES.stream()
                .filter(message::startsWith)
                .findFirst();
        if (matchedPrefix.isEmpty()) {
            return;
        }

        UUID targetUuid = resolveTargetUuid(event.getPlayer(), event.getMessage());
        if (targetUuid == null) {
            return;
        }

        DeathRecord record = deathRecords.get(targetUuid);
        if (record == null) {
            return;
        }

        if (record.isRestored() && maxRestorePerDeath <= 1) {
            event.setCancelled(true);
            event.getPlayer().sendMessage("§cYou already restored this death.");
            logger.info(String.format(
                    "[anti-dupe] blocked duplicate restore: actor=%s target=%s deathId=%d",
                    event.getPlayer().getUniqueId(),
                    targetUuid,
                    record.getDeathId()));
            return;
        }

        // Fallback hook when plugin API/event is unavailable: handle immediately after command dispatch.
        Bukkit.getScheduler().runTask(plugin, () -> handleRestoreSuccess(targetUuid, event.getPlayer()));
    }

    public void handleRestoreSuccess(UUID targetUuid, Player actor) {
        DeathRecord record = deathRecords.get(targetUuid);
        if (record == null) {
            return;
        }

        if (record.isRestored() && maxRestorePerDeath <= 1) {
            actor.sendMessage("§cYou already restored this death.");
            logger.info(String.format(
                    "[anti-dupe] blocked duplicate restore post-dispatch: actor=%s target=%s deathId=%d",
                    actor.getUniqueId(),
                    targetUuid,
                    record.getDeathId()));
            return;
        }

        record.setRestored(true);
        int removed = removeMatchedDrops(record);

        actor.sendMessage("§aRestore cleanup complete. Removed " + removed + " tracked drop entities.");
        logger.info(String.format(
                "[anti-dupe] restore decision: uuid=%s deathId=%d restored=%s removed=%d",
                targetUuid,
                record.getDeathId(),
                true,
                removed));
    }

    private int removeMatchedDrops(DeathRecord record) {
        World world = Bukkit.getWorld(record.getWorldName());
        if (world == null) {
            return 0;
        }

        Location center = record.getDeathLocation();
        List<ItemStack> remaining = new ArrayList<>(record.getDroppedItems());
        int removed = 0;

        for (Entity entity : world.getNearbyEntities(center, dropScanRadius, dropScanRadius, dropScanRadius)) {
            if (!(entity instanceof Item itemEntity)) {
                continue;
            }

            ItemStack entityStack = itemEntity.getItemStack();
            int matchIndex = findMatchIndex(remaining, entityStack);
            if (matchIndex < 0) {
                continue;
            }

            itemEntity.remove();
            remaining.remove(matchIndex);
            removed++;

            if (remaining.isEmpty()) {
                break;
            }
        }

        return removed;
    }

    private int findMatchIndex(List<ItemStack> candidates, ItemStack target) {
        for (int i = 0; i < candidates.size(); i++) {
            ItemStack candidate = candidates.get(i);
            if (isSimilarDrop(candidate, target)) {
                return i;
            }
        }
        return -1;
    }

    private boolean isSimilarDrop(ItemStack expected, ItemStack actual) {
        if (expected == null || actual == null) {
            return false;
        }
        if (expected.getType() != actual.getType()) {
            return false;
        }
        if (expected.getAmount() != actual.getAmount()) {
            return false;
        }
        if (expected.hasItemMeta() != actual.hasItemMeta()) {
            return false;
        }
        return !expected.hasItemMeta() || Bukkit.getItemFactory().equals(expected.getItemMeta(), actual.getItemMeta());
    }

    private UUID resolveTargetUuid(Player actor, String commandMessage) {
        String[] split = commandMessage.trim().split("\\s+");
        if (split.length < 3) {
            return actor.getUniqueId();
        }

        String targetToken = split[2];
        try {
            return UUID.fromString(targetToken);
        } catch (IllegalArgumentException ignored) {
            Player target = Bukkit.getPlayerExact(targetToken);
            return target != null ? target.getUniqueId() : actor.getUniqueId();
        }
    }

    private void cleanupExpiredRecords() {
        long now = System.currentTimeMillis();
        int removed = 0;

        Iterator<Map.Entry<UUID, DeathRecord>> iterator = deathRecords.entrySet().iterator();
        while (iterator.hasNext()) {
            Map.Entry<UUID, DeathRecord> entry = iterator.next();
            DeathRecord record = entry.getValue();
            if (now - record.getCreatedAtMillis() > expiryMillis) {
                iterator.remove();
                removed++;
            }
        }

        if (removed > 0) {
            logger.info(String.format("[anti-dupe] expired %d stale death records.", removed));
        }
    }

    private String formatLocation(Location location) {
        return String.format(
                "%s@%.1f,%.1f,%.1f",
                location.getWorld() != null ? location.getWorld().getName() : "unknown",
                location.getX(),
                location.getY(),
                location.getZ());
    }
}
