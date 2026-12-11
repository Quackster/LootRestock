package org.oldskooler.lootrestock.handler;

import net.minecraft.core.BlockPos;
import net.minecraft.core.SectionPos;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.entity.decoration.ItemFrame;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.vehicle.ContainerEntity;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.entity.RandomizableContainerBlockEntity;
import net.minecraft.world.level.block.entity.vault.VaultBlockEntity;
import net.minecraft.world.level.block.entity.vault.VaultServerData;
import org.oldskooler.lootrestock.LootRestock;
import org.oldskooler.lootrestock.config.ModConfig;
import org.oldskooler.lootrestock.data.ChestData;
import org.oldskooler.lootrestock.data.ChestDataManager;
import org.oldskooler.lootrestock.mixin.VaultServerDataAccessor;
import org.oldskooler.lootrestock.util.EntitySearchUtil;

import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Handles the periodic checking and resetting of lootable containers.
 */
public class ChestResetHandler {
    private final ChestDataManager dataManager;
    private final ModConfig config;

    public ChestResetHandler(ChestDataManager dataManager, ModConfig config) {
        this.dataManager = dataManager;
        this.config = config;
    }

    /**
     * Iterates through all tracked loot sources and resets those whose cooldown period has elapsed.
     * Supports block-based chests, entity-based chests, and item frames. Only entries that are empty
     * (if configured) and have been inactive longer than the reset interval are reset.
     * Invalid or missing entries are automatically removed from tracking.
     *
     * @param server the MinecraftServer instance
     */
    public void checkAndResetChests(MinecraftServer server) {
        if (server == null) {
            return;
        }

        long currentTime = System.currentTimeMillis();
        AtomicInteger resetCount = new AtomicInteger(0);
        boolean needsSave = false;

        Iterator<Map.Entry<String, ChestData>> iterator = dataManager.getAll().entrySet().iterator();

        while (iterator.hasNext()) {
            Map.Entry<String, ChestData> entry = iterator.next();
            ChestData data = entry.getValue();
            if (data == null) {
                iterator.remove();
                needsSave = true;
                continue;
            }

            BlockPos pos = data.getBlockPos();
            ServerLevel world = data.getWorld(server);

            if (world == null) {
                LootRestock.LOGGER.info("Removing chest from tracking: world '{}' no longer exists",
                        data.getWorldName());
                iterator.remove();
                needsSave = true;
                continue;
            }

            if (!world.hasChunk(
                    SectionPos.blockToSectionCoord(pos.getX()),
                    SectionPos.blockToSectionCoord(pos.getZ()))) {
                LootRestock.LOGGER.debug("Chunk not loaded for tracked loot source at {}. Skipping reset.", pos);
                continue;
            }

            if (data.isEntityChest()) {
                needsSave |= processEntityChest(data, world, currentTime, iterator, resetCount);
            } else if (data.isItemFrame()) {
                needsSave |= processItemFrame(data, world, currentTime, iterator, resetCount);
            } else if (data.isVault()) {
                needsSave |= processVault(data, world, currentTime, iterator, resetCount);
            } else {
                needsSave |= processBlockChest(data, world, currentTime, iterator, resetCount);
            }

            if (data.isDirty()) {
                needsSave = true;
            }
        }

        if (needsSave) {
            dataManager.save();
            for (ChestData data : dataManager.getAll().values()) {
                data.setDirty(false);
            }
        }

        if (resetCount.get() > 0) {
            LootRestock.LOGGER.info("Reset {} tracked loot sources", resetCount.get());
        }
    }

    private boolean processEntityChest(ChestData data, ServerLevel world, long currentTime,
                                       Iterator<Map.Entry<String, ChestData>> iterator, AtomicInteger resetCount) {
        Entity entity = EntitySearchUtil.findContainerEntityByUuid(
                world, data.getEntityUuid(), data.getBlockPos()
        );

        if (!(entity instanceof ContainerEntity chest)) {
            LootRestock.LOGGER.info("Removing tracked entity chest: not found {}", data.getEntityUuid());
            iterator.remove();
            return true;
        }

        if (shouldReset(chest.isEmpty(), currentTime, data.getLastLootedTime())) {
            if (resetChestEntity(entity, chest, data)) {
                resetCount.incrementAndGet();
                data.setEmpty(chest.isEmpty());
                data.setLastLootedTime(currentTime);
                data.setDirty(true);
            }
        }

        return false;
    }

    private boolean processVault(ChestData data, ServerLevel world, long currentTime,
                                 Iterator<Map.Entry<String, ChestData>> iterator, AtomicInteger resetCount) {
        if (!config.includeVaults()) {
            return false;
        }

        BlockEntity blockEntity = world.getBlockEntity(data.getBlockPos());

        if (!(blockEntity instanceof VaultBlockEntity vault)) {
            LootRestock.LOGGER.info("Removing vault from tracking: block at {} is no longer a vault",
                    data.getBlockPos());
            iterator.remove();
            return true;
        }

        VaultServerData serverData = vault.getServerData();
        if (serverData == null) {
            return false;
        }

        Set<UUID> rewardedPlayers = ((VaultServerDataAccessor) serverData).getRewardedPlayers();
        Map<String, Long> trackedRewardedPlayers = data.getVaultRewardedPlayerTimes();
        if (rewardedPlayers.isEmpty()) {
            if (!trackedRewardedPlayers.isEmpty()) {
                trackedRewardedPlayers.clear();
                data.setDirty(true);
            }
            return false;
        }

        boolean dataChanged = removeUnrewardedTrackedPlayers(trackedRewardedPlayers, rewardedPlayers);
        for (UUID rewardedPlayer : rewardedPlayers) {
            String playerKey = rewardedPlayer.toString();
            if (!trackedRewardedPlayers.containsKey(playerKey)) {
                trackedRewardedPlayers.put(playerKey, currentTime);
                dataChanged = true;
            }
        }

        int removedPlayerCount = removeExpiredVaultPlayers(trackedRewardedPlayers, rewardedPlayers, currentTime);
        if (removedPlayerCount > 0) {
            ((VaultServerDataAccessor) serverData).invokeMarkChanged();
            vault.setChanged();

            resetCount.incrementAndGet();
            data.setLastLootedTime(currentTime);
            dataChanged = true;

            LootRestock.LOGGER.info("Removed {} expired rewarded player UUIDs from vault at {} in world {}",
                    removedPlayerCount, data.getBlockPos(), data.getWorldName());
        }

        if (dataChanged) {
            data.setDirty(true);
        }

        return false;
    }

    private boolean removeUnrewardedTrackedPlayers(Map<String, Long> trackedRewardedPlayers, Set<UUID> rewardedPlayers) {
        boolean changed = false;
        Iterator<Map.Entry<String, Long>> iterator = trackedRewardedPlayers.entrySet().iterator();

        while (iterator.hasNext()) {
            Map.Entry<String, Long> entry = iterator.next();
            try {
                UUID playerUuid = UUID.fromString(entry.getKey());
                if (!rewardedPlayers.contains(playerUuid)) {
                    iterator.remove();
                    changed = true;
                }
            } catch (IllegalArgumentException e) {
                iterator.remove();
                changed = true;
            }
        }

        return changed;
    }

    private int removeExpiredVaultPlayers(Map<String, Long> trackedRewardedPlayers,
                                          Set<UUID> rewardedPlayers,
                                          long currentTime) {
        int removedPlayerCount = 0;
        Iterator<Map.Entry<String, Long>> iterator = trackedRewardedPlayers.entrySet().iterator();

        while (iterator.hasNext()) {
            Map.Entry<String, Long> entry = iterator.next();
            UUID playerUuid;
            try {
                playerUuid = UUID.fromString(entry.getKey());
            } catch (IllegalArgumentException e) {
                iterator.remove();
                continue;
            }

            if (rewardedPlayers.contains(playerUuid) && shouldResetVault(currentTime, entry.getValue())) {
                rewardedPlayers.remove(playerUuid);
                iterator.remove();
                removedPlayerCount++;
            }
        }

        return removedPlayerCount;
    }

    private boolean processItemFrame(ChestData data, ServerLevel world, long currentTime,
                                     Iterator<Map.Entry<String, ChestData>> iterator, AtomicInteger resetCount) {
        ItemFrame itemFrame = EntitySearchUtil.findItemFrameByUuid(
                world, data.getEntityUuid(), data.getBlockPos()
        );

        if (itemFrame == null) {
            LootRestock.LOGGER.info("Removing tracked item frame: not found {}", data.getEntityUuid());
            iterator.remove();
            return true;
        }

        boolean isEmpty = itemFrame.getItem().isEmpty();
        if (shouldReset(isEmpty, currentTime, data.getLastLootedTime())) {
            if (resetItemFrame(itemFrame, data)) {
                resetCount.incrementAndGet();
                data.setEmpty(itemFrame.getItem().isEmpty());
                data.setLastLootedTime(currentTime);
                data.setDirty(true);
            }
        }

        return false;
    }

    private boolean processBlockChest(ChestData data, ServerLevel world, long currentTime,
                                      Iterator<Map.Entry<String, ChestData>> iterator, AtomicInteger resetCount) {
        BlockEntity blockEntity = world.getBlockEntity(data.getBlockPos());

        if (!(blockEntity instanceof RandomizableContainerBlockEntity chest)) {
            LootRestock.LOGGER.info("Removing chest from tracking: block at {} is no longer a lootable container",
                    data.getBlockPos());
            iterator.remove();
            return true;
        }

        if (shouldReset(chest.isEmpty(), currentTime, data.getLastLootedTime())) {
            if (resetChest(data, world)) {
                resetCount.incrementAndGet();
                data.setEmpty(chest.isEmpty());
                data.setLastLootedTime(currentTime);
                data.setDirty(true);
            }
        }

        return false;
    }

    private boolean shouldReset(boolean isEmpty, long currentTime, long lastLootedTime) {
        // Respect the "only reset when empty" rule first
        if (config.onlyResetWhenEmpty() && !isEmpty) {
            return false;
        }

        // If a cron expression is configured, use it instead of fixed time logic
        if (config.isCronUsed() && config.getCronExpression() != null) {
            // If a cron parser exists, use it to determine the next scheduled execution after lastLootedTime
            try {
                var cronParser = config.getCronParser();
                if (cronParser != null) {
                    // Convert epoch millis -> LocalDateTime using system default zone
                    ZoneId zone = ZoneId.systemDefault();
                    LocalDateTime lastLootedLdt = LocalDateTime.ofInstant(Instant.ofEpochMilli(lastLootedTime), zone);

                    // getNextExecution returns the next matching LocalDateTime after the provided time
                    LocalDateTime next = cronParser.getNextExecution(lastLootedLdt);

                    if (next != null) {
                        long nextMillis = next.atZone(zone).toInstant().toEpochMilli();
                        return currentTime >= nextMillis;
                    } else {
                        LootRestock.LOGGER.warn("Cron parser returned null next execution; falling back to interval logic.");
                    }
                }
            } catch (Exception e) {
                // Be defensive: any exception -> log and fall back to time-based logic
                LootRestock.LOGGER.warn("Error while evaluating cron schedule: {}", e.toString());
            }
        }

        // Default: use simple time-based reset logic
        return (currentTime - lastLootedTime) >= config.getResetTimeMs();
    }

    private boolean shouldResetVault(long currentTime, long lastLootedTime) {
        if (config.isVaultCronUsed() && config.getVaultCronExpression() != null) {
            try {
                var cronParser = config.getVaultCronParser();
                if (cronParser != null) {
                    ZoneId zone = ZoneId.systemDefault();
                    LocalDateTime lastLootedLdt = LocalDateTime.ofInstant(Instant.ofEpochMilli(lastLootedTime), zone);
                    LocalDateTime next = cronParser.getNextExecution(lastLootedLdt);

                    if (next != null) {
                        long nextMillis = next.atZone(zone).toInstant().toEpochMilli();
                        return currentTime >= nextMillis;
                    } else {
                        LootRestock.LOGGER.warn("Vault cron parser returned null next execution; falling back to interval logic.");
                    }
                }
            } catch (Exception e) {
                LootRestock.LOGGER.warn("Error while evaluating vault cron schedule: {}", e.toString());
            }
        }

        return (currentTime - lastLootedTime) >= config.getVaultResetTimeMs();
    }

    /**
     * Resets the contents of a chest minecart or chest boat using its stored loot table.
     * This clears its inventory and regenerates loot with a new random seed.
     *
     * @param entity the chest minecart or chest boat to reset
     * @param chest  the same entity viewed as a container
     * @param data   the stored chest data, including loot table info
     * @return true if the chest was successfully reset, false otherwise
     */
    private boolean resetChestEntity(Entity entity, ContainerEntity chest, ChestData data) {
        try {
            chest.clearContent();
            chest.setContainerLootTable(ResourceKey.create(Registries.LOOT_TABLE, data.getLootTableIdentifier()));
            chest.setContainerLootTableSeed(entity.level().getRandom().nextLong());
            chest.unpackChestVehicleLootTable(null);
            chest.setChanged();

            LootRestock.LOGGER.info("Reset chest vehicle at {} in world {}",
                    entity.blockPosition(), data.getWorldName());
            return true;
        } catch (Exception e) {
            LootRestock.LOGGER.error("Failed to reset chest vehicle: {}", e.getMessage());
            return false;
        }
    }

    /**
     * Attempts to reset the contents of a chest using its stored loot table,
     * but only if the chest is located in a currently loaded chunk.
     * This method checks the chest's world and chunk status before accessing
     * the block entity. If the chunk is not loaded, the reset is skipped to avoid
     * unnecessary chunk loading and potential performance issues.
     *
     * @param data  The tracked chest data containing world, position, and loot info.
     * @param world The ServerWorld where the chest is located
     * @return true if the chest was successfully reset; false otherwise.
     */
    private boolean resetChest(ChestData data, ServerLevel world) {
        try {
            BlockPos pos = data.getBlockPos();
            BlockEntity blockEntity = world.getBlockEntity(pos);

            if (blockEntity instanceof RandomizableContainerBlockEntity chest) {
                chest.clearContent();
                chest.setLootTable(
                        ResourceKey.create(Registries.LOOT_TABLE, data.getLootTableIdentifier()),
                        world.getRandom().nextLong()
                );
                chest.unpackLootTable(null);
                chest.setChanged();

                LootRestock.LOGGER.info("Reset chest at {} in world {}", pos, data.getWorldName());
                return true;
            }
        } catch (Exception e) {
            LootRestock.LOGGER.error("Failed to reset chest: {}", e.getMessage());
        }
        return false;
    }

    /**
     * Restores the original tracked item to an item frame.
     *
     * @param itemFrame the ItemFrameEntity to reset
     * @param data the stored item frame data
     * @return true if the item frame was successfully reset, false otherwise
     */
    private boolean resetItemFrame(ItemFrame itemFrame, ChestData data) {
        try {
            Item item = BuiltInRegistries.ITEM.getOptional(data.getItemIdentifier())
                    .orElseThrow(() -> new IllegalArgumentException("Unknown item id " + data.getItemId()));
            ItemStack stack = new ItemStack(item, Math.max(1, data.getItemCount()));
            itemFrame.setItem(stack);

            LootRestock.LOGGER.info("Reset item frame at {} in world {}",
                    itemFrame.blockPosition(), data.getWorldName());
            return true;
        } catch (Exception e) {
            LootRestock.LOGGER.error("Failed to reset item frame: {}", e.getMessage());
            return false;
        }
    }
}
