package com.xzavier0722.mc.plugin.slimefun4.storage.controller;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.mockStatic;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import com.xzavier0722.mc.plugin.slimefun4.storage.callback.IAsyncReadCallback;
import io.github.thebusybiscuit.slimefun4.implementation.Slimefun;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.Location;
import org.bukkit.World;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.mockito.MockedStatic;

class SlimefunChunkDataTest {
    private MockedStatic<Bukkit> bukkit;
    private World world;
    private Chunk chunk;

    @BeforeEach
    void setUp() {
        world = world();
        chunk = chunk(world);
        bukkit = mockStatic(Bukkit.class);
        bukkit.when(Bukkit::getWorlds).thenReturn(List.of(world));
        bukkit.when(Bukkit::isPrimaryThread).thenReturn(true);
        register(world);
    }

    @AfterEach
    void tearDown() {
        bukkit.close();
    }

    @Test
    @DisplayName("An empty chunk cannot be discarded during either overlapping record load")
    void waitsForAllScansBeforeDiscarding() {
        var data = new SlimefunChunkData(chunk);
        assertTrue(data.beginRecordLoad());
        assertTrue(data.beginRecordLoad());
        data.setIsDataLoaded(true);
        assertFalse(data.discardIfPristine());

        data.finishRecordLoad();
        data.endRecordLoad();
        assertFalse(data.discardIfPristine());

        data.endRecordLoad();
        assertTrue(data.discardIfPristine());
        assertThrows(IllegalStateException.class, data::getChunk);
    }

    @Test
    @DisplayName("Removing absent data leaves a loaded empty chunk eligible for discard")
    void ignoresMissingRemovals() {
        var data = loadedChunk();
        assertNull(data.removeBlockData(new Location(world, 2, 70, 2)));
        data.removeData("missing");

        assertTrue(data.discardIfPristine());
        assertThrows(IllegalStateException.class, () -> data.setData("late", "value"));
    }

    @Test
    @DisplayName("A holder that could still own a pending write is retained even after its data is removed")
    void retainsPreviouslyUsedHolder() {
        var data = loadedChunk();
        data.setCacheInternal("saved", "value", false);
        assertEquals("value", data.removeCacheInternal("saved"));

        assertFalse(data.discardIfPristine());
        assertFalse(data.discardForReplacement());
        assertSame(chunk, data.getChunk());
    }

    @Test
    @DisplayName("An empty cache-only chunk is eligible for discard after a non-new chunk load")
    void discardsEmptyCacheOnlyHolder() throws ReflectiveOperationException {
        var controller = controller(ChunkDataLoadMode.LOAD_ON_STARTUP);
        var data = controller.getChunkDataAsync(chunk).join();
        assertTrue(data.isDataLoaded());
        controller.loadChunk(chunk, false);

        assertTrue(data.discardIfPristine());
        assertThrows(IllegalStateException.class, data::getChunk);
    }

    @Test
    @DisplayName("A callback already queued for dispatch is rejected when its world is replaced")
    void checksWorldAgainAtCallbackDelivery() throws ReflectiveOperationException {
        var controller = controller(ChunkDataLoadMode.LOAD_ON_STARTUP);
        var readQueue = new ArrayDeque<Runnable>();
        var callbackQueue = new ArrayDeque<Runnable>();
        controller.readExecutor = queueingExecutor(readQueue);
        controller.callbackExecutor = queueingExecutor(callbackQueue);
        controller.observeWorldLoad(world);
        @SuppressWarnings("unchecked")
        var callback = (IAsyncReadCallback<SlimefunChunkData>) mock(IAsyncReadCallback.class);

        controller.getChunkDataAsync(chunk, callback);
        readQueue.removeFirst().run();
        var replacement = world();
        register(replacement);
        controller.observeWorldLoad(replacement);

        bukkit.when(Bukkit::isPrimaryThread).thenReturn(false);
        callbackQueue.removeFirst().run();
        verify(callback).onResultNotFound();
        verify(callback, never()).onResult(any());
    }

    @Test
    @DisplayName("An unloaded move target leaves the original machine in the cache")
    void doesNotDetachMachineForAnUnloadedTarget() throws ReflectiveOperationException {
        var controller = controller(ChunkDataLoadMode.LOAD_ON_STARTUP);
        var source = new Location(world, 1, 70, 1);
        when(world.getChunkAt(source)).thenReturn(chunk);
        var sourceData = controller.getChunkDataAsync(chunk).join();
        var machine = new SlimefunBlockData(source, "TEST_MACHINE");
        sourceData.addBlockCacheInternal(machine, false);

        var retired = world();
        when(retired.getName()).thenReturn("retired");
        var target = new Location(retired, 32, 70, 32);
        var retiredChunk = chunk(retired);
        when(retired.getChunkAt(target)).thenReturn(retiredChunk);
        controller.move(machine, target);

        assertSame(machine, controller.getBlockDataFromCache(source));
        verify(retired, never()).getChunkAt(target);
    }

    @Test
    @DisplayName("Only a confirmed world unload discards completed empty chunks of that world")
    void cleansOnlyConfirmedPristineEntries() throws ReflectiveOperationException {
        var controller = controller(ChunkDataLoadMode.LOAD_ON_STARTUP);
        var readQueue = new ArrayDeque<Runnable>();
        var nextTick = new ArrayDeque<Runnable>();
        controller.readExecutor = queueingExecutor(readQueue);
        controller.observeWorldLoad(world);

        var empty = controller.getChunkDataAsync(chunk).join();
        var machineChunk = chunk(world);
        when(machineChunk.getX()).thenReturn(1);
        var machine = controller.getChunkDataAsync(machineChunk).join();
        machine.setCacheInternal("saved", "value", false);

        var other = world();
        when(other.getName()).thenReturn("persistent");
        bukkit.when(() -> Bukkit.getWorld("persistent")).thenReturn(other);
        controller.observeWorldLoad(other);
        var active = controller.getChunkDataAsync(chunk(other)).join();

        try (var slimefun = mockStatic(Slimefun.class)) {
            slimefun.when(() -> Slimefun.runSync(any(Runnable.class))).thenAnswer(call -> {
                nextTick.add(call.getArgument(0));
                return null;
            });

            controller.observeWorldUnload(world);
            nextTick.removeFirst().run();
            assertTrue(readQueue.isEmpty());
            assertEquals(Set.of(empty, machine, active), controller.getAllLoadedChunkData());

            controller.observeWorldUnload(world);
            register(null);
            nextTick.removeFirst().run();
            assertEquals(Set.of(empty, machine, active), controller.getAllLoadedChunkData());
            bukkit.when(Bukkit::isPrimaryThread).thenReturn(false);
            readQueue.removeFirst().run();
        }

        assertEquals(Set.of(machine, active), controller.getAllLoadedChunkData());
        assertEquals("value", machine.getData("saved"));
        assertSame(other, active.getChunk().getWorld());
        assertThrows(IllegalStateException.class, empty::getChunk);
    }

    @Test
    @DisplayName("A queued read from an unloaded world cannot displace the new world with the same name")
    void rejectsLateReadFromReplacedWorld() throws ReflectiveOperationException {
        var controller = controller(ChunkDataLoadMode.LOAD_WITH_CHUNK);
        var readQueue = new ArrayDeque<Runnable>();
        controller.readExecutor = mock(ExecutorService.class);
        doAnswer(call -> {
                    readQueue.add(call.getArgument(0));
                    return null;
                })
                .when(controller.readExecutor)
                .execute(any(Runnable.class));

        var oldRead = controller.getChunkDataAsync(chunk);
        var oldData = controller.getChunkDataFromCache(chunk);
        assertTrue(oldData.beginRecordLoad());

        var replacement = world();
        register(replacement);
        var newChunk = chunk(replacement);
        controller.getChunkDataAsync(newChunk);
        var newData = controller.getChunkDataFromCache(newChunk);

        oldData.endRecordLoad();
        readQueue.removeFirst().run();
        assertNull(oldRead.join());
        assertNull(controller.getChunkDataAsync(chunk).join());
        assertNull(controller.getChunkDataFromCache(chunk));
        assertThrows(IllegalStateException.class, oldData::getChunk);
        assertNotSame(oldData, newData);
        assertSame(replacement, newData.getChunk().getWorld());
        assertEquals(Set.of(newData), controller.getAllLoadedChunkData());
    }

    private static BlockDataController controller(ChunkDataLoadMode mode) throws ReflectiveOperationException {
        var controller = new BlockDataController();
        var loadMode = BlockDataController.class.getDeclaredField("chunkDataLoadMode");
        loadMode.setAccessible(true);
        loadMode.set(controller, mode);
        return controller;
    }

    private static ExecutorService queueingExecutor(ArrayDeque<Runnable> queue) {
        var executor = mock(ExecutorService.class);
        doAnswer(call -> {
                    queue.add(call.getArgument(0));
                    return null;
                })
                .when(executor)
                .submit(any(Runnable.class));
        return executor;
    }

    private SlimefunChunkData loadedChunk() {
        var data = new SlimefunChunkData(chunk);
        assertTrue(data.beginRecordLoad());
        data.setIsDataLoaded(true);
        data.finishRecordLoad();
        data.endRecordLoad();
        return data;
    }

    private void register(World registered) {
        bukkit.when(() -> Bukkit.getWorld("instance")).thenReturn(registered);
    }

    private static World world() {
        var world = mock(World.class);
        when(world.getName()).thenReturn("instance");
        when(world.getUID()).thenReturn(UUID.randomUUID());
        return world;
    }

    private static Chunk chunk(World world) {
        var chunk = mock(Chunk.class);
        when(chunk.getWorld()).thenReturn(world);
        return chunk;
    }
}
