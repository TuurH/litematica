package be.tuur.litematica.provider.test;

import java.nio.file.*;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.Blocks;
import fi.dy.masa.litematica.network.RemoteChunkSession;
import fi.dy.masa.litematica.schematic.LitematicaSchematic;
import fi.dy.masa.litematica.schematic.LitematicaSchematic.SchematicSaveInfo;
import fi.dy.masa.litematica.schematic.placement.SchematicPlacement;
import fi.dy.masa.litematica.schematic.verifier.SchematicVerifier;
import fi.dy.masa.litematica.schematic.verifier.SchematicVerifier.*;
import fi.dy.masa.litematica.selection.AreaSelection;
import fi.dy.masa.litematica.scheduler.TaskScheduler;
import fi.dy.masa.litematica.scheduler.tasks.TaskSaveSchematic;
import fi.dy.masa.litematica.world.SchematicWorldHandler;

/** Real dedicated-server/client assertions; never packaged in the distributable mods. */
public final class ClientChecks implements ClientModInitializer {
    private int state;
    private long started = System.nanoTime();
    private int waitTicks;
    private boolean captured;
    private LitematicaSchematic schematic;
    private SchematicPlacement placement;
    private SchematicVerifier verifier;
    private BlockMismatch selected;
    private int refreshes;
    private Object brokenContainer;
    private RemoteChunkSession throughputSession;
    private final java.util.List<ChunkPos> throughputChunks = new java.util.ArrayList<>();
    private long throughputStart;
    private int loginTicks;
    private boolean connecting;
    private final BlockPos origin = new BlockPos(5000, 80, 5000);
    private final BlockPos mined = new BlockPos(5002, 80, 5000);

    @Override public void onInitializeClient() { ClientTickEvents.END_CLIENT_TICK.register(this::tick); }
    private void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
    private void setRegionEnabled(boolean enabled) throws ReflectiveOperationException {
        var sub = placement.getRelativeSubRegionPlacement("remote");
        var method = sub.getClass().getDeclaredMethod("setEnabled", boolean.class);
        method.setAccessible(true); method.invoke(sub, enabled);
    }
    private void next() { state++; waitTicks = 0; System.out.println("CHUNK_PROVIDER_TEST_STAGE " + state); }
    private void command(Minecraft mc, String command) { mc.player.connection.sendCommand(command); }
    private void refresh(Minecraft mc) {
        verifier.refreshVerification(mc.level, SchematicWorldHandler.getSchematicWorld(), placement, () -> {});
    }
    private void tick(Minecraft mc) {
        if (state < 0) return;
        try {
            if (System.nanoTime() - started > 240_000_000_000L) throw new AssertionError("Integration test timed out at stage " + state);
            if (mc.level == null)
            {
                if (!connecting && ++loginTicks > 40)
                {
                    connecting = true;
                    net.minecraft.client.gui.screens.ConnectScreen.startConnecting(new net.minecraft.client.gui.screens.TitleScreen(), mc,
                        net.minecraft.client.multiplayer.resolver.ServerAddress.parseString("localhost:25575"),
                        new net.minecraft.client.multiplayer.ServerData("Integration test", "localhost:25575",
                            net.minecraft.client.multiplayer.ServerData.Type.OTHER), false, null);
                }
                return;
            }
            if (mc.player == null || !RemoteChunkSession.available()) return;
            waitTicks++;
            switch (state) {
                case 0 -> {
                    if (waitTicks == 1)
                    {
                        command(mc, "gamemode creative");
                        command(mc, "tp ChunkTester 0 80 0");
                    }
                    if (waitTicks < 40) return;
                    check(!mc.level.getChunkSource().hasChunk(312, 312), "Remote test chunk unexpectedly loaded in client");
                    AreaSelection area = new AreaSelection();
                    String region = area.createNewSubRegionBox(origin, "remote");
                    area.getSubRegionBox(region).setPos2(new BlockPos(5039, 83, 5000));
                    schematic = LitematicaSchematic.createEmptySchematic(area, "integration-test");
                    TaskSaveSchematic save = new TaskSaveSchematic(schematic, area, new SchematicSaveInfo(false, false));
                    save.setCompletionListener(() -> captured = true);
                    TaskScheduler.getInstanceClient().scheduleTask(save, 1);
                    next();
                }
                case 1 -> {
                    if (!captured) return;
                    check(schematic.getMetadata().getTotalBlocks() == 160, "Remote capture block count");
                    check(schematic.getSubRegionContainer("remote").get(1, 0, 0).is(Blocks.CHEST), "Remote chest block missing");
                    check(!schematic.getBlockEntityMapForRegion("remote").isEmpty(), "Remote chest NBT missing");
                    check(!schematic.getEntityListForRegion("remote").isEmpty(), "Remote entities missing");
                    check(!schematic.getScheduledBlockTicksForRegion("remote").isEmpty(), "Scheduled ticks missing");
                    check(!mc.level.getChunkSource().hasChunk(312, 312), "Capture polluted live client cache");
                    Files.createDirectories(Path.of("self-test"));
                    check(schematic.writeToFile(Path.of("self-test"), "remote-capture", true), "Cannot write captured schematic");
                    schematic.getSubRegionContainer("remote").set(2, 0, 0, Blocks.DIAMOND_BLOCK.defaultBlockState());
                    placement = SchematicPlacement.createFor(schematic, origin, "integration-test", true, false);
                    verifier = placement.getSchematicVerifier();
                    verifier.startVerification(mc.level, SchematicWorldHandler.getSchematicWorld(), placement, () -> {});
                    next();
                }
                case 2 -> {
                    if (!verifier.isFinished()) return;
                    check(verifier.getTotalErrors() == 1 && verifier.getMismatchedBlocks() == 1, "Remote verification did not find one mismatch");
                    check(verifier.getSchematicTotalBlocks() == 160 && verifier.getRealWorldTotalBlocks() == 160, "Wrong verification totals");
                    selected = verifier.getMismatchOverviewFor(MismatchType.WRONG_BLOCK).getFirst();
                    verifier.toggleMismatchEntrySelected(selected);
                    check(verifier.getSelectedMismatchBlockPositionsForRender().contains(mined), "Selected remote marker missing");
                    refresh(mc);
                    next();
                }
                case 3 -> {
                    if (!verifier.isFinished()) return;
                    check(verifier.isMismatchEntrySelected(selected), "Full refresh cleared selected row");
                    check(verifier.getSelectedMismatchBlockPositionsForRender().contains(mined), "Full refresh lost selected marker");
                    command(mc, "setblock 5002 80 5000 air");
                    next();
                }
                case 4 -> {
                    if (waitTicks < 20) return;
                    refresh(mc); next();
                }
                case 5 -> {
                    if (!verifier.isFinished()) return;
                    check(verifier.isMismatchEntrySelected(selected), "Empty row selection not retained");
                    check(verifier.getMismatchedBlocks() == 0 && verifier.getMissingBlocks() == 1, "Removed remote block still wrong-block mismatch");
                    check(verifier.getSelectedMismatchBlockPositionsForRender().isEmpty(), "Mined remote block still highlighted");
                    check(verifier.getRealWorldTotalBlocks() == 159, "Remote refresh block count drift");
                    command(mc, "setblock 5002 80 5000 stone");
                    command(mc, "tp ChunkTester 5002 90 5000");
                    next();
                }
                case 6 -> {
                    if (waitTicks < 60 || !mc.level.getChunkSource().hasChunk(312, 312)) return;
                    check(verifier.refreshLoadedChunks(), "Loaded refresh rejected");
                    next();
                }
                case 7 -> {
                    if (waitTicks < 30) return;
                    check(verifier.getMismatchedBlocks() == 1 && verifier.getMissingBlocks() == 0, "Loaded refresh failed to restore mismatch");
                    check(verifier.isMismatchEntrySelected(selected), "Loaded refresh cleared row");
                    command(mc, "setblock 5002 80 5000 air");
                    next();
                }
                case 8 -> {
                    if (waitTicks < 20) return;
                    verifier.refreshLoadedChunks(); next();
                }
                case 9 -> {
                    if (waitTicks < 30) return;
                    check(verifier.getMismatchedBlocks() == 0 && verifier.getMissingBlocks() == 1, "Loaded mined block did not update");
                    check(verifier.getSelectedMismatchBlockPositionsForRender().isEmpty(), "Loaded mined block marker remained");
                    check(verifier.getSchematicTotalBlocks() == 160 && verifier.getRealWorldTotalBlocks() == 159 &&
                          verifier.getCorrectStatesCount() == 159, "Repeated refresh count drift");
                    if (++refreshes < 3) { verifier.refreshLoadedChunks(); waitTicks = 0; return; }
                    verifier.toggleMismatchCategorySelected(MismatchType.MISSING);
                    refresh(mc); next();
                }
                case 10 -> {
                    if (!verifier.isFinished()) return;
                    check(verifier.isMismatchCategorySelected(MismatchType.MISSING), "Full refresh cleared category");
                    check(verifier.isMismatchEntrySelected(selected), "Full refresh cleared other row");
                    check(verifier.getSelectedMismatchBlockPositionsForRender().contains(mined), "Missing category marker lost");
                    // Closing an outstanding request must free the wire and the server's per-player slot.
                    RemoteChunkSession cancelled = new RemoteChunkSession(false);
                    cancelled.ensure(new ChunkPos(2300, 2300), 0);
                    cancelled.close();
                    AreaSelection visible = new AreaSelection();
                    String region = visible.createNewSubRegionBox(origin, "visible");
                    visible.getSubRegionBox(region).setPos2(new BlockPos(5159, 83, 5000));
                    schematic = LitematicaSchematic.createEmptySchematic(visible, "integration-test");
                    captured = false;
                    TaskSaveSchematic task = new TaskSaveSchematic(schematic, visible, new SchematicSaveInfo(true, true));
                    task.setCompletionListener(() -> captured = true);
                    TaskScheduler.getInstanceClient().scheduleTask(task, 1);
                    next();
                }
                case 11 -> {
                    if (!captured) return;
                    check(schematic.getMetadata().getTotalBlocks() == 159, "Visible-only capture lost blocks during halo eviction");
                    check(!mc.level.getChunkSource().hasChunk(322, 312), "Visible capture polluted live cache");
                    throughputSession = new RemoteChunkSession(false, true);
                    for (int x = 340; x < 352; x++) for (int z = 340; z < 348; z++) throughputChunks.add(new ChunkPos(x, z));
                    throughputStart = System.nanoTime(); next();
                }
                case 12 -> {
                    throughputSession.prefetch(throughputChunks);
                    for (var it = throughputChunks.iterator(); it.hasNext();) {
                        ChunkPos pos = it.next();
                        if (throughputSession.ensure(pos, 0)) { throughputSession.release(pos); it.remove(); }
                    }
                    check(!throughputSession.failed(), "Pipelined transfer failed");
                    if (!throughputChunks.isEmpty()) return;
                    check(throughputSession.peakInFlight() > 1, "Chunk requests remained serial");
                    double seconds = (System.nanoTime() - throughputStart) / 1e9;
                    String throughput = "96 chunk requests in " + seconds + " s; peak in flight=" + throughputSession.peakInFlight() +
                        "; compressed snapshot bytes=" + throughputSession.receivedBytes();
                    Files.writeString(Path.of("self-test/throughput.txt"), throughput + "\n");
                    System.out.println("CHUNK_PROVIDER_THROUGHPUT " + throughput);
                    throughputSession.close();
                    setRegionEnabled(false);
                    verifier.markBlockChanged(mined);
                    next();
                }
                case 13 -> {
                    if (waitTicks < 20) return;
                    check(verifier.getSchematicTotalBlocks() < 160 && verifier.getMismatchForPosition(mined) == null,
                        "The rechecked chunk retained stale results after its subregion was disabled");
                    setRegionEnabled(true);
                    // Invalid schematic data must pause the verifier instead of terminating Minecraft.
                    var field = LitematicaSchematic.class.getDeclaredField("blockContainers");
                    field.setAccessible(true);
                    @SuppressWarnings("unchecked") var containers = (java.util.Map<String, Object>) field.get(placement.getSchematic());
                    Object original = containers.put("remote", null);
                    verifier.markBlockChanged(mined);
                    // The automatic recheck runs after this tick; retain data for restoration.
                    brokenContainer = original;
                    next();
                }
                case 14 -> {
                    if (waitTicks < 20) return;
                    check(verifier.isPaused() && !verifier.isActive(), "Invalid schematic did not pause safely");
                    var field = LitematicaSchematic.class.getDeclaredField("blockContainers"); field.setAccessible(true);
                    @SuppressWarnings("unchecked") var containers = (java.util.Map<String, Object>) field.get(placement.getSchematic());
                    containers.put("remote", brokenContainer);
                    verifier.resume(); next();
                }
                case 15 -> {
                    if (!verifier.isFinished()) return;
                    check(verifier.getMissingBlocks() == 1, "Verifier did not resume after restoring valid data");
                    Files.writeString(Path.of("self-test/result.txt"), "PASS: remote capture (blocks, block entities, entities, scheduled ticks); remote verification; full refresh retains rows/categories; mined marker removal; loaded refresh repeated three times without count drift; live cache isolation; cancellation followed by another request; visible-only capture; pipelined 96-chunk transfer; disabled-subregion auto-recheck; invalid-data pause and resume without crashing.\n");
                    System.out.println("CHUNK_PROVIDER_INTEGRATION_PASS");
                    state = -1; mc.stop();
                }
            }
        } catch (Throwable e) {
            e.printStackTrace();
            try { Files.createDirectories(Path.of("self-test")); Files.writeString(Path.of("self-test/result.txt"), "FAIL stage " + state + ": " + e); } catch (Exception ignored) {}
            state = -1; mc.stop();
        }
    }
}
