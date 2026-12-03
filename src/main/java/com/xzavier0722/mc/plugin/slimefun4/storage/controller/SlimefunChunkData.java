package com.xzavier0722.mc.plugin.slimefun4.storage.controller;

import com.xzavier0722.mc.plugin.slimefun4.storage.util.LocationUtils;
import io.github.thebusybiscuit.slimefun4.implementation.Slimefun;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import javax.annotation.Nonnull;
import javax.annotation.Nullable;
import javax.annotation.ParametersAreNonnullByDefault;
import me.mrCookieSlime.Slimefun.api.inventory.BlockMenu;
import me.mrCookieSlime.Slimefun.api.inventory.BlockMenuPreset;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.World;

/**
 * Container used by Slimefun to store all block data within a chunk.
 */
public class SlimefunChunkData extends ADataContainer {
    private static final SlimefunBlockData INVALID_BLOCK_DATA = new SlimefunBlockData(
            new Location(Bukkit.getWorlds().get(0), Double.MAX_VALUE, Double.MAX_VALUE, Double.MAX_VALUE),
            "INVALID_BLOCK_DATA_SF_KEY");
    private volatile Chunk chunk;
    private final Map<String, SlimefunBlockData> sfBlocks;
    private boolean recordLoadAttempted;
    private boolean recordsLoaded;
    private int loading;
    private boolean used;

    @ParametersAreNonnullByDefault
    SlimefunChunkData(Chunk chunk) {
        super(LocationUtils.getChunkKey(chunk));
        this.chunk = chunk;
        sfBlocks = new ConcurrentHashMap<>();
    }

    /**
     * Gets this view's chunk handle.
     *
     * @throws IllegalStateException if this empty view was discarded after its world unloaded
     */
    @Nonnull
    public Chunk getChunk() {
        var chunk = this.chunk;
        if (chunk == null) {
            throw new IllegalStateException("Chunk view was discarded after its world unloaded: " + getKey());
        }
        return chunk;
    }

    boolean belongsTo(World world) {
        var chunk = this.chunk;
        return chunk != null && chunk.getWorld() == world;
    }

    @Nullable World getOwner() {
        var chunk = this.chunk;
        return chunk == null ? null : chunk.getWorld();
    }

    boolean isDiscarded() {
        return chunk == null;
    }

    synchronized boolean beginRecordLoad() {
        if (chunk == null) {
            return false;
        }
        recordLoadAttempted = true;
        loading++;
        return true;
    }

    synchronized void finishRecordLoad() {
        recordsLoaded = true;
    }

    synchronized void endRecordLoad() {
        loading--;
    }

    synchronized boolean discardIfPristine() {
        // isDataLoaded is set before BLOCK_RECORD loading finishes. An unused
        // placeholder can be discarded before any read starts, or after a full read.
        // Keep previously used data even when it is now empty: a write may be queued.
        if (loading != 0 || (recordLoadAttempted && !recordsLoaded)) {
            return false;
        }
        return discardForReplacement();
    }

    // A replacement world can read the durable records itself. Cancel an obsolete
    // read only until the first cached mutation; delayed writes keep their owner.
    synchronized boolean discardForReplacement() {
        if (used) {
            return false;
        }
        chunk = null;
        return true;
    }

    synchronized boolean hasBeenUsed() {
        return used;
    }

    private synchronized void markUsed() {
        if (chunk == null) {
            throw new IllegalStateException("Discarded chunk data cannot be modified: " + getKey());
        }
        used = true;
    }

    @Nonnull
    @ParametersAreNonnullByDefault
    public SlimefunBlockData createBlockData(Location l, String sfId) {
        markUsed();
        var lKey = LocationUtils.getLocKey(l);
        if (getBlockCacheInternal(lKey) != null) {
            throw new IllegalStateException("There already a block in this location: " + lKey);
        }
        var re = new SlimefunBlockData(l, sfId);
        re.setIsDataLoaded(true);
        sfBlocks.put(lKey, re);

        var preset = BlockMenuPreset.getPreset(sfId);
        if (preset != null) {
            re.setBlockMenu(new BlockMenu(preset, l));
        }

        Slimefun.getDatabaseManager().getBlockDataController().saveNewBlock(l, sfId);

        return re;
    }

    @Nullable @ParametersAreNonnullByDefault
    public SlimefunBlockData getBlockData(Location l) {
        checkData();
        return getBlockCacheInternal(LocationUtils.getLocKey(l));
    }

    @Nullable @ParametersAreNonnullByDefault
    public SlimefunBlockData removeBlockData(Location l) {
        var lKey = LocationUtils.getLocKey(l);
        var re = removeBlockDataCacheInternal(lKey);
        if (re == null) {
            if (isDataLoaded()) {
                return null;
            }
            markUsed();
            sfBlocks.put(lKey, INVALID_BLOCK_DATA);
        }
        Slimefun.getDatabaseManager().getBlockDataController().removeBlockDirectly(l);
        return re;
    }

    void addBlockCacheInternal(SlimefunBlockData data, boolean override) {
        markUsed();
        if (override) {
            sfBlocks.put(data.getKey(), data);
        } else {
            sfBlocks.putIfAbsent(data.getKey(), data);
        }
    }

    SlimefunBlockData getBlockCacheInternal(String lKey) {
        var re = sfBlocks.get(lKey);
        return re == INVALID_BLOCK_DATA ? null : re;
    }

    Set<SlimefunBlockData> getAllCacheInternal() {
        var re = new HashSet<>(sfBlocks.values());
        re.removeIf(v -> v == INVALID_BLOCK_DATA);
        return re;
    }

    void removeAllCacheInternal() {
        markUsed();
        sfBlocks.clear();
    }

    boolean hasBlockCache(String lKey) {
        return sfBlocks.containsKey(lKey);
    }

    SlimefunBlockData removeBlockDataCacheInternal(String lKey) {
        SlimefunBlockData re;
        if (isDataLoaded()) {
            re = sfBlocks.remove(lKey);
        } else {
            markUsed();
            re = sfBlocks.put(lKey, INVALID_BLOCK_DATA);
        }
        return re == INVALID_BLOCK_DATA ? null : re;
    }

    @ParametersAreNonnullByDefault
    public void setData(String key, String val) {
        checkData();
        setCacheInternal(key, val, true);
        Slimefun.getDatabaseManager().getBlockDataController().scheduleDelayedChunkDataUpdate(this, key);
    }

    @ParametersAreNonnullByDefault
    public void removeData(String key) {
        if (removeCacheInternal(key) != null) {
            Slimefun.getDatabaseManager().getBlockDataController().scheduleDelayedChunkDataUpdate(this, key);
        }
    }

    public Set<SlimefunBlockData> getAllBlockData() {
        return getAllCacheInternal();
    }

    @Override
    protected void setIsDataLoaded(boolean isDataLoaded) {
        super.setIsDataLoaded(isDataLoaded);
        if (isDataLoaded) {
            sfBlocks.entrySet().removeIf(entry -> entry.getValue() == INVALID_BLOCK_DATA);
        }
    }

    @Override
    protected void setCacheInternal(String key, String val, boolean override) {
        markUsed();
        super.setCacheInternal(key, val, override);
    }
}
