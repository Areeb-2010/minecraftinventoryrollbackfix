package com.example.minecraftinventoryrollbackfix.listener;

import com.example.minecraftinventoryrollbackfix.InventoryRollbackAntiDupePlugin;
import com.example.minecraftinventoryrollbackfix.model.DeathRecord;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Level;
import java.util.logging.Logger;
import org.bukkit.Bukkit;
import org.bukkit.Location;
import org.bukkit.World;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Item;
import org.bukkit.entity.Player;
import org.bukkit.event.Event;
import org.bukkit.event.EventException;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerCommandPreprocessEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.EventExecutor;
import org.bukkit.plugin.Plugin;

public class DeathRestoreListener implements Listener {

    private static final List<String> RESTORE_COMMAND_PREFIXES = List.of(
            "/ir restore",
            "/irp restore",
            "/inventoryrollback restore",
            "/inventoryrollbackplus restore");

    private static final List<String> IRP_RESTORE_EVENT_CANDIDATES = List.of(
            "com.nuclyon.technicallycoded.inventoryrollback.api.events.PlayerInventoryRestoreEvent",
            "com.nuclyon.technicallycoded.inventoryrollback.api.events.InventoryRestoreEvent",
            "com.nuclyon.technicallycoded.inventoryrollback.events.PlayerInventoryRestoreEvent",
            "com.nuclyon.technicallycoded.inventoryrollback.events.InventoryRestoreEvent");

    private final InventoryRollbackAntiDupePlugin plugin;
    private final Logger logger;
    private final AtomicLong deathIdGenerator = new AtomicLong();
    private final Map<UUID, DeathRecord> deathRecords = new HashMap<>();

    private final int maxRestorePerDeath;
    private final double dropScanRadius;
    private final long expiryMillis;
    private final String blockedMessage;
    private final String cleanupMessage;
    private final boolean hasDirectRestoreHook;

    public DeathRestoreListener(InventoryRollbackAntiDupePlugin plugin) {
        this.plugin = plugin;
        this.logger = plugin.getLogger();

        this.maxRestorePerDeath = plugin.getConfig().getInt("anti_dupe.max_restore_per_death", 1);
        this.dropScanRadius = plugin.getConfig().getDouble("anti_dupe.drop_scan_radius", 8.0);
        long expiryMinutes = plugin.getConfig().getLong("anti_dupe.record_expiry_minutes", 20L);
        this.expiryMillis = Math.max(1L, expiryMinutes) * 60_000L;
        this.blockedMessage = colorize(plugin.getConfig().getString(
                "anti_dupe.messages.blocked_second_restore",
                "&cYou already restored this death."));
        this.cleanupMessage = colorize(plugin.getConfig().getString(
                "anti_dupe.messages.cleanup_success",
                "&aRestore cleanup complete. Removed %count% tracked drop entities."));

        long cleanupIntervalTicks = Math.max(20L, plugin.getConfig().getLong("anti_dupe.cleanup_interval_seconds", 60L) * 20L);
        Bukkit.getScheduler().runTaskTimer(plugin, this::cleanupExpiredRecords, cleanupIntervalTicks, cleanupIntervalTicks);

        this.hasDirectRestoreHook = registerInventoryRollbackRestoreEventHook();
        if (!hasDirectRestoreHook) {
            logger.info("[anti-dupe] InventoryRollbackPlus restore event hook not found; using command fallback interception.");
        }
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
        DeathRecord record = deathRecords.get(targetUuid);
        if (record == null) {
            return;
        }

        if (record.isRestored() && maxRestorePerDeath <= 1) {
            event.setCancelled(true);
            event.getPlayer().sendMessage(blockedMessage);
            logger.info(String.format(
                    "[anti-dupe] blocked duplicate restore: actor=%s target=%s deathId=%d",
                    event.getPlayer().getUniqueId(),
                    targetUuid,
                    record.getDeathId()));
            return;
        }

        if (!hasDirectRestoreHook) {
            // Fallback path when no direct InventoryRollbackPlus restore event is available.
            Bukkit.getScheduler().runTask(plugin, () -> handleRestoreSuccess(targetUuid, event.getPlayer()));
        }
    }

    public void handleRestoreSuccess(UUID targetUuid, Player actor) {
        DeathRecord record = deathRecords.get(targetUuid);
        if (record == null) {
            return;
        }

        if (record.isRestored() && maxRestorePerDeath <= 1) {
            actor.sendMessage(blockedMessage);
            logger.info(String.format(
                    "[anti-dupe] blocked duplicate restore post-dispatch: actor=%s target=%s deathId=%d",
                    actor.getUniqueId(),
                    targetUuid,
                    record.getDeathId()));
            return;
        }

        record.setRestored(true);
        int removed = removeMatchedDrops(record);

        actor.sendMessage(cleanupMessage.replace("%count%", Integer.toString(removed)));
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
        List<ItemStack> remaining = new ArrayList<>(record.getDroppedItems().stream().map(ItemStack::clone).toList());
        int removedEntities = 0;

        for (Entity entity : world.getNearbyEntities(center, dropScanRadius, dropScanRadius, dropScanRadius)) {
            if (!(entity instanceof Item itemEntity)) {
                continue;
            }

            ItemStack entityStack = itemEntity.getItemStack();
            int matchIndex = findCompatibleMatchIndex(remaining, entityStack);
            if (matchIndex < 0) {
                continue;
            }

            ItemStack matched = remaining.get(matchIndex);
            if (entityStack.getAmount() > matched.getAmount()) {
                // Probably a merged stack; skip to avoid deleting unrelated items.
                continue;
            }

            matched.setAmount(matched.getAmount() - entityStack.getAmount());
            if (matched.getAmount() <= 0) {
                remaining.remove(matchIndex);
            }

            itemEntity.remove();
            removedEntities++;

            if (remaining.isEmpty()) {
                break;
            }
        }

        return removedEntities;
    }

    private int findCompatibleMatchIndex(List<ItemStack> candidates, ItemStack target) {
        for (int i = 0; i < candidates.size(); i++) {
            ItemStack candidate = candidates.get(i);
            if (isSimilarWithoutAmount(candidate, target)) {
                return i;
            }
        }
        return -1;
    }

    private boolean isSimilarWithoutAmount(ItemStack expected, ItemStack actual) {
        if (expected == null || actual == null) {
            return false;
        }
        if (expected.getType() != actual.getType()) {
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

    private boolean registerInventoryRollbackRestoreEventHook() {
        Plugin irp = Bukkit.getPluginManager().getPlugin("InventoryRollbackPlus");
        if (irp == null || !irp.isEnabled()) {
            return false;
        }

        for (String candidateClassName : IRP_RESTORE_EVENT_CANDIDATES) {
            try {
                Class<?> clazz = Class.forName(candidateClassName);
                if (!Event.class.isAssignableFrom(clazz)) {
                    continue;
                }
                @SuppressWarnings("unchecked")
                Class<? extends Event> eventClass = (Class<? extends Event>) clazz;

                Bukkit.getPluginManager().registerEvent(
                        eventClass,
                        this,
                        EventPriority.MONITOR,
                        new RestoreEventExecutor(),
                        plugin,
                        true);
                logger.info("[anti-dupe] hooked restore event class: " + candidateClassName);
                return true;
            } catch (ClassNotFoundException ignored) {
                // Continue through candidate list.
            }
        }

        return false;
    }

    private class RestoreEventExecutor implements EventExecutor {
        @Override
        public void execute(Listener listener, Event event) throws EventException {
            try {
                UUID targetUuid = extractUuid(event, "getPlayerUUID", "getTargetUUID");
                if (targetUuid == null) {
                    Player target = extractPlayer(event, "getPlayer", "getTarget", "getRestoredPlayer");
                    if (target != null) {
                        targetUuid = target.getUniqueId();
                    }
                }

                if (targetUuid == null) {
                    return;
                }

                Player actor = extractPlayer(event, "getActor", "getRestorer", "getCommandSender", "getStaff");
                if (actor == null) {
                    actor = Bukkit.getPlayer(targetUuid);
                }
                if (actor == null) {
                    return;
                }

                handleRestoreSuccess(targetUuid, actor);
            } catch (Exception ex) {
                logger.log(Level.FINE, "[anti-dupe] failed to process InventoryRollbackPlus restore event", ex);
            }
        }
    }

    private UUID extractUuid(Object source, String... methodNames) {
        for (String methodName : methodNames) {
            try {
                Method method = source.getClass().getMethod(methodName);
                Object value = method.invoke(source);
                if (value instanceof UUID uuid) {
                    return uuid;
                }
                if (value instanceof String stringValue) {
                    return UUID.fromString(stringValue);
                }
            } catch (Exception ignored) {
                // Try next method candidate.
            }
        }
        return null;
    }

    private Player extractPlayer(Object source, String... methodNames) {
        for (String methodName : methodNames) {
            try {
                Method method = source.getClass().getMethod(methodName);
                Object value = method.invoke(source);
                if (value instanceof Player player) {
                    return player;
                }
            } catch (Exception ignored) {
                // Try next method candidate.
            }
        }
        return null;
    }

    private String colorize(String input) {
        return input.replace('&', '§');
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
