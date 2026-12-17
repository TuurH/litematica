package fi.dy.masa.litematica.schematic.verifier;

import java.util.*;
import java.util.concurrent.*;
import net.minecraft.world.level.chunk.LevelChunkSection;
import javax.annotation.Nullable;
import com.google.common.collect.HashMultimap;
import com.google.common.collect.Lists;
import it.unimi.dsi.fastutil.objects.Object2IntOpenHashMap;
import it.unimi.dsi.fastutil.longs.Long2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.longs.LongArrayList;
import org.apache.commons.lang3.tuple.MutablePair;
import org.apache.commons.lang3.tuple.Pair;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.util.profiling.ProfilerFiller;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;

import fi.dy.masa.malilib.gui.GuiBase;
import fi.dy.masa.malilib.gui.Message.MessageType;
import fi.dy.masa.malilib.interfaces.ICompletionListener;
import fi.dy.masa.malilib.util.StringUtils;
import fi.dy.masa.malilib.util.data.Color4f;
import fi.dy.masa.malilib.util.position.IntBoundingBox;
import fi.dy.masa.malilib.util.position.LayerRange;
import fi.dy.masa.litematica.config.Configs;
import fi.dy.masa.litematica.data.DataManager;
import fi.dy.masa.litematica.render.infohud.IInfoHudRenderer;
import fi.dy.masa.litematica.render.infohud.InfoHud;
import fi.dy.masa.litematica.render.infohud.RenderPhase;
import fi.dy.masa.litematica.scheduler.TaskScheduler;
import fi.dy.masa.litematica.scheduler.tasks.TaskBase;
import fi.dy.masa.litematica.schematic.placement.SchematicPlacement;
import fi.dy.masa.litematica.schematic.placement.SubRegionPlacement;
import fi.dy.masa.litematica.util.*;
import fi.dy.masa.litematica.world.WorldSchematic;

public class SchematicVerifier extends TaskBase implements IInfoHudRenderer
{
    private static final List<SchematicVerifier> ACTIVE_VERIFIERS = new ArrayList<>();
    /**
     * The expected blocks are built straight from the placement, so verification does not need the placement
     * to be enabled or rendered. Using PLACEMENT_ENABLED here made a disabled placement verify nothing, and made
     * every recheck of a disabled placement's chunk (block update, chunk reload) wipe that chunk's results.
     */
    private static final SubRegionPlacement.RequiredEnabled VERIFY_REGIONS = SubRegionPlacement.RequiredEnabled.REGION_ENABLED;

    private final Map<Pair<BlockState, BlockState>, MismatchGroup> missingBlocksPositions = new HashMap<>();
    private final Map<Pair<BlockState, BlockState>, MismatchGroup> extraBlocksPositions = new HashMap<>();
    private final Map<Pair<BlockState, BlockState>, MismatchGroup> wrongBlocksPositions = new HashMap<>();
    private final Map<Pair<BlockState, BlockState>, MismatchGroup> wrongStatesPositions = new HashMap<>();
    private final Map<Pair<BlockState, BlockState>, MismatchGroup> diffBlocksPositions = new HashMap<>();
    private final Object2IntOpenHashMap<BlockState> correctStateCounts = new Object2IntOpenHashMap<>();
    private final Long2ObjectOpenHashMap<MismatchGroup> blockMismatches = new Long2ObjectOpenHashMap<>();
    private final MutablePair<BlockState, BlockState> statePair = new MutablePair<>();
    private final HashSet<Pair<BlockState, BlockState>> ignoredMismatches = new HashSet<>();
    private static final MismatchType[] RENDER_TYPES = { MismatchType.WRONG_BLOCK, MismatchType.DIFF_BLOCK,
            MismatchType.WRONG_STATE, MismatchType.EXTRA, MismatchType.MISSING };
    /** Rebuild the closest-positions overlay after the player moved this far (squared blocks). */
    private static final int OVERLAY_MOVE_DIST_SQ = 4;
    private static final long OVERLAY_MIN_INTERVAL_NS = 50_000_000L;
    private static final long OVERLAY_MAX_INTERVAL_NS = 2_000_000_000L;
    private boolean overlaysDirty;
    private long nextOverlayUpdateNanos;
    @Nullable private BlockPos lastOverlayCenter;
    private final Set<MismatchType> selectedCategories = new HashSet<>();
    private final HashMultimap<MismatchType, BlockMismatch> selectedEntries = HashMultimap.create();
    private final Set<ChunkPos> requiredChunks = new HashSet<>();
    private final Set<ChunkPos> recheckChunks = new LinkedHashSet<>();
    private final Map<ChunkPos, ChunkTally> chunkTallies = new HashMap<>();
    /** The (layer-clamped) boxes each verified chunk was compared over; block changes outside them are ignored. */
    private final Map<ChunkPos, List<IntBoundingBox>> verifiedBoxes = new HashMap<>();
    /** When each chunk was last rechecked; bursts of block changes in one chunk are merged into one recheck. */
    private final Map<ChunkPos, Long> lastRecheckNanos = new HashMap<>();
    private static final long RECHECK_INTERVAL_NS = 1_000_000_000L;
    private ChunkTally currentTally;
    private ExecutorService scanWorkers;
    private final Map<ChunkPos, CompletableFuture<ChunkComparison>> scanJobs = new LinkedHashMap<>();
    private fi.dy.masa.litematica.network.RemoteChunkSession remote;
    /** Why far chunks cannot be fetched right now (shown in the info HUD), or null while the provider works. */
    @Nullable private String remoteStatus;
    private long remoteRetryAt;
    private int remoteFailures;
    private static final int MAX_REMOTE_RETRIES = 5;

    private static final class MismatchGroup
    {
        final Pair<BlockState, BlockState> states;
        final BlockMismatch display;
        final VerifierMismatchPositions positions;

        MismatchGroup(MismatchType type, Pair<BlockState, BlockState> states)
        {
            this.states = states;
            this.display = new BlockMismatch(type, states.getLeft(), states.getRight(), 1);
            this.positions = new VerifierMismatchPositions(type);
        }
    }

    private static class ChunkTally
    {
        final Object2IntOpenHashMap<BlockState> correct = new Object2IntOpenHashMap<>();
        final LongArrayList mismatches = new LongArrayList();
        int schematic;
        int client;
        int correctNonAir;
    }
    private final Minecraft mc = Minecraft.getInstance();
    private ClientLevel worldClient;
    private WorldSchematic worldSchematic;
    private SchematicPlacement schematicPlacement;
    private final List<MismatchRenderPos> mismatchPositionsForRender = new ArrayList<>();
    private final List<BlockPos> mismatchBlockPositionsForRender = new ArrayList<>();
    private SortCriteria sortCriteria = SortCriteria.NAME_EXPECTED;
    private boolean sortReverse;
    private boolean verificationStarted;
    private boolean verificationActive;
    private boolean shouldRenderInfoHud = true;
    private int totalRequiredChunks;
    private int schematicBlocks;
    private int clientBlocks;
    private int correctStatesCount;
    private IgnoreBlockRegistry ignoreBlockRegistry;

    public SchematicVerifier()
    {
        this.name = StringUtils.translate("litematica.gui.label.schematic_verifier.verifier");
    }

    public static void clearActiveVerifiers()
    {
        for (SchematicVerifier verifier : List.copyOf(ACTIVE_VERIFIERS)) verifier.reset();
        ACTIVE_VERIFIERS.clear();
    }

    public static void markVerifierBlockChanges(BlockPos pos)
    {
	    for (SchematicVerifier activeVerifier : ACTIVE_VERIFIERS)
	    {
		    activeVerifier.markBlockChanged(pos);
	    }
    }

    public static void markVerifierChunkChanged(int chunkX, int chunkZ)
    {
        ChunkPos pos = new ChunkPos(chunkX, chunkZ);
        for (SchematicVerifier activeVerifier : ACTIVE_VERIFIERS)
        {
            activeVerifier.markChunkChanged(pos);
        }
    }

    @Override
    public boolean getShouldRenderText(RenderPhase phase)
    {
        return this.shouldRenderInfoHud && phase == RenderPhase.POST &&
               Configs.InfoOverlays.VERIFIER_OVERLAY_ENABLED.getBooleanValue();
    }

    public void toggleShouldRenderInfoHUD()
    {
        this.shouldRenderInfoHud = ! this.shouldRenderInfoHud;
    }

    public boolean isActive()
    {
        return this.verificationActive;
    }

    public boolean isPaused()
    {
        return this.verificationStarted && this.verificationActive == false && this.finished == false;
    }

    public boolean isFinished()
    {
        return this.finished;
    }

    public int getTotalChunks()
    {
        return this.totalRequiredChunks;
    }

    public int getUnseenChunks()
    {
        return this.requiredChunks.size();
    }

    public int getSchematicTotalBlocks()
    {
        return this.schematicBlocks;
    }

    public int getRealWorldTotalBlocks()
    {
        return this.clientBlocks;
    }

    public int getMissingBlocks()
    {
        return this.missingBlocksPositions.size();
    }

    public int getExtraBlocks()
    {
        return this.extraBlocksPositions.size();
    }

    public int getMismatchedBlocks()
    {
        return this.wrongBlocksPositions.size();
    }

    public int getMismatchedStates()
    {
        return this.wrongStatesPositions.size();
    }

    public int getDiffBlocks()
    {
        return this.diffBlocksPositions.size();
    }

    public int getCorrectStatesCount()
    {
        return this.correctStatesCount;
    }

    public int getTotalErrors()
    {
        return this.getMismatchedBlocks() +
                this.getMismatchedStates() +
                this.getExtraBlocks() +
                this.getMissingBlocks() +
                this.getDiffBlocks();
    }

    public SortCriteria getSortCriteria()
    {
        return this.sortCriteria;
    }

    public boolean getSortInReverse()
    {
        return this.sortReverse;
    }

    public void setSortCriteria(SortCriteria criteria)
    {
        if (this.sortCriteria == criteria)
        {
            this.sortReverse = ! this.sortReverse;
        }
        else
        {
            this.sortCriteria = criteria;
            this.sortReverse = criteria != SortCriteria.COUNT;
        }
    }

    public void toggleMismatchCategorySelected(MismatchType type)
    {
        if (type == MismatchType.CORRECT_STATE)
        {
            return;
        }

        if (this.selectedCategories.contains(type))
        {
            this.selectedCategories.remove(type);
        }
        else
        {
            this.selectedCategories.add(type);

            // Remove any existing selected individual entries within this category
            this.removeSelectedEntriesOfType(type);
        }

        this.updateMismatchOverlays();
    }

    public void toggleMismatchEntrySelected(BlockMismatch mismatch)
    {
        MismatchType type = mismatch.mismatchType;

        if (this.selectedEntries.containsValue(mismatch))
        {
            this.selectedEntries.remove(type, mismatch);
        }
        else
        {
            this.selectedCategories.remove(type);
            this.selectedEntries.put(type, mismatch);
        }

        this.updateMismatchOverlays();
    }

    private void removeSelectedEntriesOfType(MismatchType type)
    {
        this.selectedEntries.removeAll(type);
    }

    public boolean isMismatchCategorySelected(MismatchType type)
    {
        return this.selectedCategories.contains(type);
    }

    public boolean isMismatchEntrySelected(BlockMismatch mismatch)
    {
        return this.selectedEntries.containsValue(mismatch);
    }

    private void clearActiveMismatchRenderPositions()
    {
        this.mismatchPositionsForRender.clear();
        this.mismatchBlockPositionsForRender.clear();
        this.infoHudLines.clear();
    }

    public List<MismatchRenderPos> getSelectedMismatchPositionsForRender()
    {
        return this.mismatchPositionsForRender;
    }

    public List<BlockPos> getSelectedMismatchBlockPositionsForRender()
    {
        return this.mismatchBlockPositionsForRender;
    }

    @Override
    public boolean shouldRemove()
    {
        return this.canExecute() == false || (this.worldClient != null && this.mc.level != this.worldClient);
    }

    @Override
    public boolean execute(ProfilerFiller profiler)
    {
        try
        {
            this.verifyChunks(profiler);
            this.checkChangedPositions(profiler);
            this.refreshOverlaysIfNeeded();
        }
        catch (Exception e)
        {
            this.stopVerification();
            this.finished = false;
            this.verificationStarted = true;
            this.recheckChunks.clear();
            if (this.schematicPlacement != null)
                this.requiredChunks.addAll(this.schematicPlacement.getTouchedChunks(VERIFY_REGIONS));
            fi.dy.masa.litematica.Litematica.LOGGER.warn("Verifier scan failed", e);
            fi.dy.masa.malilib.util.InfoUtils.showGuiOrInGameMessage(MessageType.ERROR,
                "litematica.message.chunk_provider_error", "Verifier paused: " + e.getMessage());
            this.notifyListener();
        }
        return false;
    }

    @Override
    public void stop()
    {
        if (this.remote != null) { this.remote.close(); this.remote = null; }
        this.stopScanWorkers();
        // Don't call notifyListeners
    }

    public void startVerification(ClientLevel worldClient, WorldSchematic worldSchematic,
            SchematicPlacement schematicPlacement, ICompletionListener completionListener)
    {
        this.reset();

        this.worldClient = worldClient;
        this.worldSchematic = worldSchematic;
        this.schematicPlacement = schematicPlacement;
        this.ignoreBlockRegistry = new IgnoreBlockRegistry();
        this.startScanWorkers();
        if (fi.dy.masa.litematica.network.RemoteChunkSession.available())
            this.remote = new fi.dy.masa.litematica.network.RemoteChunkSession(false, true);

        this.setCompletionListener(completionListener);
        this.requiredChunks.addAll(schematicPlacement.getTouchedChunks(VERIFY_REGIONS));
        this.totalRequiredChunks = this.requiredChunks.size();
        this.verificationStarted = true;

        TaskScheduler.getInstanceClient().scheduleTask(this, 1);
        InfoHud.getInstance().addInfoHudRenderer(this, true);
        ACTIVE_VERIFIERS.add(this);

        this.verificationActive = true;

        this.updateRequiredChunksStringList();
    }

    public void resume()
    {
        if (this.verificationStarted)
        {
            this.verificationActive = true;
            this.startScanWorkers();
            this.remoteRetryAt = 0; this.remoteFailures = 0;
            if (this.remote == null && fi.dy.masa.litematica.network.RemoteChunkSession.available())
                this.remote = new fi.dy.masa.litematica.network.RemoteChunkSession(false, true);
            this.updateRequiredChunksStringList();
        }
    }

    public void stopVerification()
    {
        this.verificationActive = false;
        this.stopScanWorkers();
        if (this.remote != null) { this.remote.close(); this.remote = null; }
    }

    private void startScanWorkers()
    {
        if (this.scanWorkers == null || this.scanWorkers.isShutdown())
            this.scanWorkers = Executors.newFixedThreadPool(Configs.Generic.CHUNK_PROVIDER_WORKERS.getIntegerValue(),
                Thread.ofPlatform().daemon().name("Litematica verifier-", 0).factory());
    }

    private void stopScanWorkers()
    {
        for (var job : this.scanJobs.values()) job.cancel(true);
        this.scanJobs.clear();
        if (this.scanWorkers != null) { this.scanWorkers.shutdownNow(); this.scanWorkers = null; }
    }

    /** Rescan the full placement without clearing selected rows or categories. */
    public void refreshVerification(ClientLevel client, WorldSchematic schematic, SchematicPlacement placement,
                                    ICompletionListener listener)
    {
        Set<MismatchType> categories = new HashSet<>(this.selectedCategories);
        HashMultimap<MismatchType, BlockMismatch> entries = HashMultimap.create(this.selectedEntries);
        this.startVerification(client, schematic, placement, listener);
        this.selectedCategories.addAll(categories);
        this.selectedEntries.putAll(entries);
        this.updateMismatchOverlays();
    }

    /** Refresh only chunks present in the live client cache. Remote results elsewhere remain intact. */
    public boolean refreshLoadedChunks()
    {
        if (this.worldClient == null || this.worldClient != this.mc.level || this.schematicPlacement == null) return false;
        for (ChunkPos pos : this.schematicPlacement.getTouchedChunks(VERIFY_REGIONS))
            if (WorldUtils.isClientChunkLoaded(this.worldClient, pos.x(), pos.z())) this.recheckChunks.add(pos);
        return true;
    }

    public void reset()
    {
        this.stopVerification();
        this.clearReferences();
        this.clearData();
    }

    private void clearReferences()
    {
        this.worldClient = null;
        this.worldSchematic = null;
        this.schematicPlacement = null;
    }

    private void clearData()
    {
        this.verificationActive = false;
        this.verificationStarted = false;
        this.finished = false;
        this.totalRequiredChunks = 0;
        this.correctStatesCount = 0;
        this.schematicBlocks = 0;
        this.clientBlocks = 0;
        this.requiredChunks.clear();
        this.recheckChunks.clear();
        this.chunkTallies.clear();
        this.verifiedBoxes.clear();
        this.lastRecheckNanos.clear();
        this.remoteStatus = null;
        this.remoteRetryAt = 0;
        this.remoteFailures = 0;

        this.missingBlocksPositions.clear();
        this.diffBlocksPositions.clear();
        this.extraBlocksPositions.clear();
        this.wrongBlocksPositions.clear();
        this.wrongStatesPositions.clear();
        this.blockMismatches.clear();
        this.correctStateCounts.clear();
        this.selectedCategories.clear();
        this.selectedEntries.clear();
        this.mismatchBlockPositionsForRender.clear();
        this.mismatchPositionsForRender.clear();
        this.overlaysDirty = false;
        this.nextOverlayUpdateNanos = 0L;
        this.lastOverlayCenter = null;

        ACTIVE_VERIFIERS.remove(this);
        TaskScheduler.getInstanceClient().removeTask(this);

        InfoHud.getInstance().removeInfoHudRenderer(this, false);
        this.clearActiveMismatchRenderPositions();
    }

    public void markBlockChanged(BlockPos pos)
    {
        if (this.verificationStarted && !this.verificationActive && !this.finished) return;
        ChunkPos chunk = ChunkPos.containing(pos);
        List<IntBoundingBox> boxes = this.verifiedBoxes.get(chunk);
        if (boxes != null)
        {
            boolean inside = false;
            for (IntBoundingBox box : boxes)
            {
                if (box.contains(pos)) { inside = true; break; }
            }
            // A change outside the compared volume (e.g. a farm next to the build) can't change the result.
            if (!inside) return;
        }
        this.markChunkChanged(chunk);
    }

    public void markChunkChanged(ChunkPos chunk)
    {
        if (this.verificationStarted && !this.verificationActive && !this.finished) return;
        if (this.chunkTallies.containsKey(chunk) || this.scanJobs.containsKey(chunk)) this.recheckChunks.add(chunk);
    }

    private void checkChangedPositions(ProfilerFiller profiler)
    {
        if (this.worldClient == null || this.worldClient != this.mc.level) return;
        profiler.push("verify_refresh_loaded");
        try {
        Iterator<ChunkPos> iterator = this.recheckChunks.iterator();
        int processed = 0;
        long start = System.nanoTime();
        while (iterator.hasNext() && System.nanoTime() - start < Configs.Generic.SCAN_BUDGET_MS.getIntegerValue() * 1_000_000L)
        {
            ChunkPos pos = iterator.next();
            if (this.scanJobs.containsKey(pos)) continue;
            Long last = this.lastRecheckNanos.get(pos);
            if (last != null && start - last < RECHECK_INTERVAL_NS) continue;
            iterator.remove();
            if (WorldUtils.isClientChunkLoaded(this.worldClient, pos.x(), pos.z()))
            {
                this.lastRecheckNanos.put(pos, System.nanoTime());
                this.scanChunk(pos, this.worldClient.getChunk(pos.x(), pos.z()));
                this.requiredChunks.remove(pos);
                ++processed;
            }
        }
        if (processed > 0)
        {
            this.overlaysDirty = true;
            if (this.recheckChunks.isEmpty()) this.notifyListener();
        }
        } finally { profiler.pop(); }
    }

    private void removeChunkResults(ChunkPos pos)
    {
        ChunkTally previous = this.chunkTallies.remove(pos);
        if (previous == null) return;
        this.schematicBlocks -= previous.schematic;
        this.clientBlocks -= previous.client;
        this.correctStatesCount -= previous.correctNonAir;
        for (var entry : previous.correct.object2IntEntrySet())
        {
            int value = this.correctStateCounts.getInt(entry.getKey()) - entry.getIntValue();
            if (value <= 0) this.correctStateCounts.removeInt(entry.getKey());
            else this.correctStateCounts.put(entry.getKey(), value);
        }
        long chunkKey = pos.pack();
        var positions = previous.mismatches.iterator();
        while (positions.hasNext())
        {
            long block = positions.nextLong();
            MismatchGroup group = this.blockMismatches.remove(block);
            if (group != null && group.positions.removeChunk(chunkKey))
            {
                this.getMapForMismatchType(group.display.mismatchType).remove(group.states);
            }
        }
    }

    private java.util.function.Supplier<ChunkComparison> prepareComparison(ChunkPos pos, ChunkAccess actual, boolean copyActual)
    {
        Map<String, IntBoundingBox> enabledBoxes = this.schematicPlacement.getBoxesWithinChunk(pos.x(), pos.z(), VERIFY_REGIONS);
        if (enabledBoxes.isEmpty())
        {
            this.verifiedBoxes.put(pos, List.of());
            return () -> new ChunkComparison(Map.of(), Map.of(), List.of(), 0, 0, 0);
        }
        List<IntBoundingBox> boxes = new ArrayList<>();
        LayerRange range = DataManager.getRenderLayerRange();
        boolean ranged = this.schematicPlacement.getSchematicVerifierType() == BlockInfoListType.RENDER_LAYERS;
        for (IntBoundingBox box : enabledBoxes.values())
        {
            int x1 = box.minX(), y1 = box.minY(), z1 = box.minZ();
            int x2 = box.maxX(), y2 = box.maxY(), z2 = box.maxZ();
            if (ranged) switch (range.getAxis())
            {
                case X -> { x1 = Math.max(x1, range.getMinLayerBoundary()); x2 = Math.min(x2, range.getMaxLayerBoundary()); }
                case Y -> { y1 = Math.max(y1, range.getMinLayerBoundary()); y2 = Math.min(y2, range.getMaxLayerBoundary()); }
                case Z -> { z1 = Math.max(z1, range.getMinLayerBoundary()); z2 = Math.min(z2, range.getMaxLayerBoundary()); }
            }
            if (x1 <= x2 && y1 <= y2 && z1 <= z2) boxes.add(new IntBoundingBox(x1, y1, z1, x2, y2, z2));
        }
        int minY = this.worldClient.getMinY(), maxY = this.worldClient.getMaxY() + 1;
        boxes.removeIf(box -> box.maxY() < minY || box.minY() >= maxY);
        this.verifiedBoxes.put(pos, List.copyOf(boxes));
        if (boxes.isEmpty())
            return () -> new ChunkComparison(Map.of(), Map.of(), List.of(), 0, 0, 0);

        // Look up the regions here; the expected chunk itself is built on the scan worker. For a large schematic
        // that build is most of the cost, and doing it on the client thread capped remote verification at a few
        // chunks per tick.
        List<RegionSource> regions = new ArrayList<>();
        for (String name : enabledBoxes.keySet())
        {
            var sub = this.schematicPlacement.getRelativeSubRegionPlacement(name);
            var container = this.schematicPlacement.getSchematic().getSubRegionContainer(name);
            if (sub == null || container == null)
                throw new IllegalStateException("Cannot rebuild region '" + name + "' in chunk " + pos + "; re-enable or reload the placement and refresh");
            regions.add(new RegionSource(name, sub, container));
        }
        SchematicPlacement placement = this.schematicPlacement;
        WorldSchematic schematicWorld = this.worldSchematic;
        BlockPos origin = placement.getOrigin();
        LevelChunkSection[] actualSections = actual.getSections();
        LevelChunkSection[] found = copyActual ? new LevelChunkSection[actualSections.length] : actualSections;
        if (copyActual)
        {
            for (IntBoundingBox box : boxes)
            {
                int first = (Math.max(box.minY(), minY) - minY) >> 4;
                int last = (Math.min(box.maxY(), maxY - 1) - minY) >> 4;
                for (int section = first; section <= last; section++)
                {
                    if (found[section] == null) found[section] = actualSections[section].copy();
                }
            }
        }
        return () ->
        {
            var blockChunk = new fi.dy.masa.litematica.world.ChunkSchematic(schematicWorld, pos)
            {
                @Override
                public BlockState setBlockState(BlockPos bp, BlockState state, int flags)
                {
                    int section = this.getSectionIndex(bp.getY());
                    if (section < 0 || section >= this.getSections().length) return null;
                    return this.getSections()[section].setBlockState(bp.getX() & 15, bp.getY() & 15, bp.getZ() & 15, state);
                }
            };
            var expected = new fi.dy.masa.litematica.world.ProtoChunkSchematic(blockChunk);
            for (RegionSource region : regions)
            {
                if (WorldPlacingUtils.placeBlocksToProtoChunk(expected, pos, region.name(), region.container(), Map.of(),
                        origin, placement, region.placement(), VERIFY_REGIONS) == null)
                    throw new IllegalStateException("Cannot rebuild region '" + region.name() + "' in chunk " + pos + "; re-enable or reload the placement and refresh");
            }
            return ChunkComparison.compare(found, blockChunk.getSections(), boxes, minY, maxY);
        };
    }

    private record RegionSource(String name, SubRegionPlacement placement,
                                fi.dy.masa.litematica.schematic.container.LitematicaBlockStateContainer container) {}

    private void applyComparison(ChunkPos pos, ChunkComparison result)
    {
        this.removeChunkResults(pos);
        this.currentTally = new ChunkTally();
        this.currentTally.schematic = result.schematicBlocks();
        this.currentTally.client = result.clientBlocks();
        this.currentTally.correctNonAir = result.correctNonAir();
        this.schematicBlocks += result.schematicBlocks();
        this.clientBlocks += result.clientBlocks();
        this.correctStatesCount += result.correctNonAir();
        for (var entry : result.correct().entrySet())
        {
            this.currentTally.correct.put(entry.getKey(), entry.getValue().intValue());
            this.correctStateCounts.addTo(entry.getKey(), entry.getValue());
            ItemUtils.setItemForBlock(this.worldClient, result.samples().get(entry.getKey()), entry.getKey());
        }
        // Register the tally first: if a later block throws, the partial results stay removable on the next rescan.
        this.chunkTallies.put(pos, this.currentTally);
        try
        {
            long chunkKey = pos.pack();
            BlockPos.MutableBlockPos posForItem = new BlockPos.MutableBlockPos();
            for (var difference : result.differences())
            {
                long packed = difference.pos();
                posForItem.set(BlockPos.getX(packed), BlockPos.getY(packed), BlockPos.getZ(packed));
                this.recordDifference(chunkKey, posForItem, difference.expected(), difference.found());
            }
        }
        finally { this.currentTally = null; }
    }

    private void scanChunk(ChunkPos pos, ChunkAccess actual)
    {
        this.applyComparison(pos, this.prepareComparison(pos, actual, false).get());
    }

    private Map<Pair<BlockState, BlockState>, MismatchGroup> getMapForMismatchType(MismatchType mismatchType)
    {
        return switch (mismatchType)
        {
            case MISSING -> this.missingBlocksPositions;
            case EXTRA -> this.extraBlocksPositions;
            case WRONG_BLOCK -> this.wrongBlocksPositions;
            case WRONG_STATE -> this.wrongStatesPositions;
            case DIFF_BLOCK -> this.diffBlocksPositions;
            default -> null;
        };
    }

    /**
     * Keeps a chunk provider session open while chunks remain. A provider error used to stop the whole
     * verification (also for chunks the player loads later); now the session is reopened with a backoff, and
     * the reason is shown in the info HUD while far chunks can only be verified by loading them.
     */
    private void updateRemote()
    {
        String before = this.remoteStatus;
        if (this.remote != null && this.remote.failed())
        {
            String error = this.remote.error();
            this.remote.close();
            this.remote = null;
            if (this.worldClient != this.mc.level) return;
            this.remoteFailures++;
            boolean permanent = error != null && error.contains("permission denied");
            this.remoteStatus = error != null ? error : "session closed";
            this.remoteRetryAt = permanent || this.remoteFailures >= MAX_REMOTE_RETRIES ? Long.MAX_VALUE :
                                 System.nanoTime() + this.remoteFailures * 5_000_000_000L;
        }
        if (this.remote == null && this.worldClient == this.mc.level && this.remoteRetryAt != Long.MAX_VALUE &&
            System.nanoTime() >= this.remoteRetryAt)
        {
            if (fi.dy.masa.litematica.network.RemoteChunkSession.available())
            {
                this.remote = new fi.dy.masa.litematica.network.RemoteChunkSession(false, true);
                this.remoteStatus = null;
            }
            else this.remoteStatus = StringUtils.translate("litematica.message.verifier.provider_missing");
        }
        if (!Objects.equals(before, this.remoteStatus)) this.updateRequiredChunksStringList();
    }

    private boolean verifyChunks(ProfilerFiller profiler)
    {
        profiler.push("verify_chunks");
        try {
        long start = System.nanoTime();
        long budget = Configs.Generic.SCAN_BUDGET_MS.getIntegerValue() * 1_000_000L;
        if (this.verificationActive)
        {
            this.updateRemote();
            boolean checked = false;
            for (var entry : List.copyOf(this.scanJobs.entrySet()))
            {
                if (!entry.getValue().isDone()) continue;
                this.applyComparison(entry.getKey(), entry.getValue().join());
                this.scanJobs.remove(entry.getKey());
                this.requiredChunks.remove(entry.getKey()); checked = true;
                if (System.nanoTime() - start > budget) break;
            }
            if (this.remote != null) this.remote.prefetch(this.requiredChunks, this.scanJobs.keySet());
            for (ChunkPos pos : this.requiredChunks)
            {
                if (this.scanJobs.size() >= Configs.Generic.CHUNK_PROVIDER_WORKERS.getIntegerValue() * 2 ||
                    System.nanoTime() - start > budget) break;
                if (this.scanJobs.containsKey(pos)) continue;
                ChunkAccess actual = null;
                if (WorldUtils.isClientChunkLoaded(this.worldClient, pos.x(), pos.z()))
                    actual = this.worldClient.getChunk(pos.x(), pos.z());
                else if (this.remote != null && this.remote.ensure(pos, 0)) { actual = this.remote.snapshot(pos).chunk(); this.remoteFailures = 0; }
                if (actual != null)
                {
                    var compare = this.prepareComparison(pos, actual, true);
                    this.scanJobs.put(pos, CompletableFuture.supplyAsync(compare, this.scanWorkers));
                    if (this.remote != null) this.remote.release(pos);
                }
            }
            if (checked) { this.updateRequiredChunksStringList(); this.overlaysDirty = true; }
            if (this.requiredChunks.isEmpty() && this.scanJobs.isEmpty())
            {
                this.verificationActive = false; this.verificationStarted = false; this.finished = true;
                if (this.remote != null) { this.remote.close(); this.remote = null; }
                this.stopScanWorkers(); this.updateMismatchOverlays(); this.notifyListener();
            }
        }
        return !this.verificationActive;
        } finally { profiler.pop(); }
    }

    public void ignoreStateMismatch(BlockMismatch mismatch)
    {
        this.ignoreStateMismatch(mismatch, true);
    }

    private void ignoreStateMismatch(BlockMismatch mismatch, boolean updateOverlay)
    {
        Pair<BlockState, BlockState> ignore = Pair.of(mismatch.stateExpected, mismatch.stateFound);

        if (this.ignoredMismatches.contains(ignore) == false)
        {
            this.ignoredMismatches.add(ignore);
            MismatchGroup group = this.getMapForMismatchType(mismatch.mismatchType).remove(ignore);
            if (group != null)
            {
                group.positions.forEach(packed -> this.blockMismatches.remove(packed));
            }
        }

        if (updateOverlay)
        {
            this.updateMismatchOverlays();
        }
    }

    public void addIgnoredStateMismatches(Collection<BlockMismatch> ignore)
    {
        for (BlockMismatch mismatch : ignore)
        {
            this.ignoreStateMismatch(mismatch, false);
        }

        this.updateMismatchOverlays();
    }

    public void resetIgnoredStateMismatches()
    {
        this.ignoredMismatches.clear();
    }

    public Set<Pair<BlockState, BlockState>> getIgnoredMismatches()
    {
        return this.ignoredMismatches;
    }

    public Object2IntOpenHashMap<BlockState> getCorrectStates()
    {
        return this.correctStateCounts;
    }

    @Nullable
    public BlockMismatch getMismatchForPosition(BlockPos pos)
    {
        MismatchGroup group = this.blockMismatches.get(pos.asLong());
        return group == null ? null : group.display;
    }

    public List<BlockMismatch> getMismatchOverviewFor(MismatchType type)
    {
        List<BlockMismatch> list = new ArrayList<>();

        if (type == MismatchType.ALL)
        {
            return this.getMismatchOverviewCombined();
        }
        else
        {
            this.addCountFor(type, this.getMapForMismatchType(type), list);
        }

        return list;
    }

    public List<BlockMismatch> getMismatchOverviewCombined()
    {
        List<BlockMismatch> list = new ArrayList<>();

        this.addCountFor(MismatchType.MISSING, this.missingBlocksPositions, list);
        this.addCountFor(MismatchType.EXTRA, this.extraBlocksPositions, list);
        this.addCountFor(MismatchType.WRONG_BLOCK, this.wrongBlocksPositions, list);
        this.addCountFor(MismatchType.WRONG_STATE, this.wrongStatesPositions, list);
        this.addCountFor(MismatchType.DIFF_BLOCK, this.diffBlocksPositions, list);

        Collections.sort(list);

        return list;
    }

    private void addCountFor(MismatchType mismatchType, Map<Pair<BlockState, BlockState>, MismatchGroup> map, List<BlockMismatch> list)
    {
        for (MismatchGroup group : map.values())
        {
            list.add(new BlockMismatch(mismatchType, group.states.getLeft(), group.states.getRight(), group.positions.size()));
        }
    }

    public List<Pair<BlockState, BlockState>> getIgnoredStateMismatchPairs(GuiBase gui)
    {
        List<Pair<BlockState, BlockState>> list = Lists.newArrayList(this.ignoredMismatches);

        try
        {
            list.sort((o1, o2) -> {
                String name1 = BuiltInRegistries.BLOCK.getKey(o1.getLeft().getBlock()).toString();
                String name2 = BuiltInRegistries.BLOCK.getKey(o2.getLeft().getBlock()).toString();

                int val = name1.compareTo(name2);

                if (val < 0)
                {
                    return -1;
                }
                else if (val > 0)
                {
                    return 1;
                }
                else
                {
                    name1 = BuiltInRegistries.BLOCK.getKey(o1.getRight().getBlock()).toString();
                    name2 = BuiltInRegistries.BLOCK.getKey(o2.getRight().getBlock()).toString();

                    return name1.compareTo(name2);
                }
            });
        }
        catch (Exception e)
        {
            gui.addMessage(MessageType.ERROR, "litematica.error.generic.failed_to_sort_list_of_ignored_states");
        }

        return list;
    }

    private void recordDifference(long chunkKey, BlockPos pos, BlockState expected, BlockState found)
    {
        if (Configs.Visuals.IGNORE_CROP_AGE.getBooleanValue() && BlockUtils.areStatesEqualIgnoringAge(expected, found))
        {
            ItemUtils.setItemForBlock(this.worldClient, pos, found);
            this.correctStateCounts.addTo(found, 1);
            this.currentTally.correct.addTo(found, 1);
            if (!expected.isAir())
            {
                ++this.correctStatesCount;
                ++this.currentTally.correctNonAir;
            }
            return;
        }

        this.statePair.setLeft(expected);
        this.statePair.setRight(found);
        if (this.ignoredMismatches.contains(this.statePair))
        {
            return;
        }

        MismatchType type = this.classifyDifference(expected, found);
        if (type == null)
        {
            return;
        }

        Map<Pair<BlockState, BlockState>, MismatchGroup> groups = this.getMapForMismatchType(type);
        MismatchGroup group = groups.get(this.statePair);
        if (group == null)
        {
            Pair<BlockState, BlockState> states = Pair.of(expected, found);
            group = new MismatchGroup(type, states);
            groups.put(states, group);
        }

        long packedPos = pos.asLong();
        group.positions.add(chunkKey, packedPos);
        this.blockMismatches.put(packedPos, group);
        this.currentTally.mismatches.add(packedPos);

        ItemUtils.setItemForBlock(this.worldClient, pos, found);
        ItemUtils.setItemForBlock(this.worldSchematic, pos, expected);
    }

    @Nullable
    private MismatchType classifyDifference(BlockState expected, BlockState found)
    {
        if (expected.isAir())
        {
            return (Configs.Visuals.IGNORE_EXISTING_FLUIDS.getBooleanValue() && found.liquid()) ||
                   this.ignoreBlockRegistry.hasBlock(found.getBlock()) ? null : MismatchType.EXTRA;
        }
        if (found.isAir())
        {
            return MismatchType.MISSING;
        }
        if (expected.getBlock() == found.getBlock())
        {
            return MismatchType.WRONG_STATE;
        }
        if (Configs.Generic.ENABLE_DIFFERENT_BLOCKS.getBooleanValue() &&
            fi.dy.masa.malilib.util.game.BlockUtils.isInSameGroup(expected, found))
        {
            return fi.dy.masa.malilib.util.game.BlockUtils.matchPropertiesOnly(expected, found) ?
                   MismatchType.DIFF_BLOCK : MismatchType.WRONG_STATE;
        }
        return MismatchType.WRONG_BLOCK;
    }

    /**
     * The highlight list only holds the closest {@code verifierErrorHilightMaxPositions} mismatches, relative to
     * the player position at the time it is built. Rebuild it after rechecks (dirty) and when the player has moved,
     * otherwise mismatches right next to the player can be missing from the overlay. Large selections are
     * rebuilt less often, so the rebuild cost stays a small fraction of the frame time.
     */
    private void refreshOverlaysIfNeeded()
    {
        if (this.mc.player == null || System.nanoTime() < this.nextOverlayUpdateNanos) return;
        boolean hasSelection = !this.selectedCategories.isEmpty() || !this.selectedEntries.isEmpty();
        boolean moved = this.lastOverlayCenter == null ||
                this.lastOverlayCenter.distSqr(BlockPos.containing(this.mc.player.position())) >= OVERLAY_MOVE_DIST_SQ;
        if (this.overlaysDirty || (hasSelection && moved)) this.updateMismatchOverlays();
    }

    private void updateMismatchOverlays()
    {
        if (this.mc.player != null)
        {
            long start = System.nanoTime();
            int maxEntries = Configs.InfoOverlays.VERIFIER_ERROR_HIGHLIGHT_MAX_POSITIONS.getIntegerValue();

            BlockPos centerPos = BlockPos.containing(this.mc.player.position());
            this.combineClosestPositions(centerPos, maxEntries);
            this.overlaysDirty = false;
            this.lastOverlayCenter = centerPos;

            // Only one category selected, show the title
            if (this.verificationActive && this.selectedCategories.isEmpty() && this.selectedEntries.isEmpty())
            {
                this.updateRequiredChunksStringList();
            }
            else if (this.selectedCategories.size() == 1 && this.selectedEntries.size() == 0)
            {
                MismatchType type = this.mismatchPositionsForRender.size() > 0 ? this.mismatchPositionsForRender.get(0).type : null;
                this.updateMismatchPositionStringList(type, this.mismatchPositionsForRender);
            }
            else
            {
                this.updateMismatchPositionStringList(null, this.mismatchPositionsForRender);
            }

            long elapsed = System.nanoTime() - start;
            this.nextOverlayUpdateNanos = System.nanoTime() +
                    Math.clamp(elapsed * 10, OVERLAY_MIN_INTERVAL_NS, OVERLAY_MAX_INTERVAL_NS);
        }
    }

    private void combineClosestPositions(BlockPos centerPos, int maxEntries)
    {
        this.mismatchPositionsForRender.clear();
        this.mismatchBlockPositionsForRender.clear();

        List<VerifierMismatchPositions> selected = new ArrayList<>();
        for (MismatchType type : RENDER_TYPES)
        {
            Map<Pair<BlockState, BlockState>, MismatchGroup> sourceMap = this.getMapForMismatchType(type);
            if (this.selectedCategories.contains(type))
            {
                for (MismatchGroup group : sourceMap.values())
                {
                    selected.add(group.positions);
                }
            }
            else
            {
                for (BlockMismatch mismatch : this.selectedEntries.get(type))
                {
                    MismatchGroup group = sourceMap.get(Pair.of(mismatch.stateExpected, mismatch.stateFound));
                    if (group != null)
                    {
                        selected.add(group.positions);
                    }
                }
            }
        }

        this.mismatchPositionsForRender.addAll(VerifierMismatchPositions.closest(selected, centerPos, maxEntries));
        for (MismatchRenderPos marker : this.mismatchPositionsForRender)
        {
            this.mismatchBlockPositionsForRender.add(marker.pos);
        }
    }

    private void updateMismatchPositionStringList(@Nullable MismatchType mismatchType, List<MismatchRenderPos> positionList)
    {
        this.infoHudLines.clear();

        if (positionList.isEmpty() == false)
        {
            String rst = GuiBase.TXT_RST;

            if (mismatchType != null)
            {
                this.infoHudLines.add(String.format("%s%s%s", mismatchType.getFormattingCode(), mismatchType.getDisplayname(), rst));
            }
            else
            {
                String title = StringUtils.translate("litematica.gui.title.schematic_verifier_errors");
                this.infoHudLines.add(String.format("%s%s%s", GuiBase.TXT_BOLD, title, rst));
            }

            final int count = Math.min(positionList.size(), Configs.InfoOverlays.INFO_HUD_MAX_LINES.getIntegerValue());

            for (int i = 0; i < count; ++i)
            {
                MismatchRenderPos entry = positionList.get(i);
                BlockPos pos = entry.pos;
                String pre = entry.type.getColorCode();

                if (Configs.Generic.OBFUSCATE_COORDINATES.getBooleanValue())
                {
                    this.infoHudLines.add(String.format("%sx: ???, y: ???, z: ???%s", pre, rst));
                }
                else
                {
                    this.infoHudLines.add(String.format("%sx: %5d, y: %3d, z: %5d%s", pre, pos.getX(), pos.getY(), pos.getZ(), rst));
                }
            }
        }
    }

    public void updateRequiredChunksStringList()
    {
        this.updateInfoHudLinesPendingChunks(this.requiredChunks);
        if (this.remoteStatus != null && !this.infoHudLines.isEmpty())
            this.infoHudLines.add(1, GuiBase.TXT_GOLD + StringUtils.translate("litematica.message.verifier.provider_unavailable",
                                  this.remoteStatus) + GuiBase.TXT_RST);
    }

    /**
     * Prepares/caches the strings, and returns a provider for the data.<br>
     * <b>NOTE:</b> This is actually the instance of this class, there are no separate providers for different data types atm!
     */
    /*
    public IInfoHudRenderer getClosestMismatchedPositionListProviderFor(MismatchType type)
    {
        return this;
    }
    */

    public record BlockMismatch(MismatchType mismatchType, BlockState stateExpected, BlockState stateFound, int count)
        implements Comparable<BlockMismatch>
    {
        @Override
        public int compareTo(BlockMismatch other)
        {
            return this.count > other.count ? -1 : (this.count < other.count ? 1 : 0);
        }

        @Override
        public int hashCode()
        {
            final int prime = 31;
            int result = 1;
            result = prime * result + ((this.mismatchType == null) ? 0 : this.mismatchType.hashCode());
            result = prime * result + ((this.stateExpected == null) ? 0 : this.stateExpected.hashCode());
            result = prime * result + ((this.stateFound == null) ? 0 : this.stateFound.hashCode());
            return result;
        }

        @Override
        public boolean equals(Object obj)
        {
            if (this == obj) { return true; }
            if (obj == null) { return false; }
            if (getClass() != obj.getClass()) { return false; }

            BlockMismatch other = (BlockMismatch) obj;

            if (this.mismatchType != other.mismatchType) { return false; }
            if (this.stateExpected == null)
            {
                if (other.stateExpected != null) { return false; }
            }
            else if (this.stateExpected != other.stateExpected) { return false; }
            if (this.stateFound == null)
            {
	            return other.stateFound == null;
            }
            else
            {
                return this.stateFound == other.stateFound;
            }
        }
    }

    public record MismatchRenderPos(MismatchType type, BlockPos pos)
    { }

    public enum MismatchType
    {
        ALL             (0xFF0000, "litematica.gui.label.schematic_verifier_display_type.all", GuiBase.TXT_WHITE),
        MISSING         (0x00FFFF, "litematica.gui.label.schematic_verifier_display_type.missing", GuiBase.TXT_AQUA),
        EXTRA           (0xFF00CF, "litematica.gui.label.schematic_verifier_display_type.extra", GuiBase.TXT_LIGHT_PURPLE),
        WRONG_BLOCK     (0xFF0000, "litematica.gui.label.schematic_verifier_display_type.wrong_blocks", GuiBase.TXT_RED),
        WRONG_STATE     (0xFFAF00, "litematica.gui.label.schematic_verifier_display_type.wrong_state", GuiBase.TXT_GOLD),
        CORRECT_STATE   (0x11FF11, "litematica.gui.label.schematic_verifier_display_type.correct_state", GuiBase.TXT_GREEN),
        DIFF_BLOCK      (0xFAF000, "litematica.gui.label.schematic_verifier_display_type.diff_blocks", GuiBase.TXT_YELLOW);

        private final String unlocName;
        private final String colorCode;
        private final Color4f color;

        MismatchType(int color, String unlocName, String colorCode)
        {
            this.color = Color4f.fromColor(color, 1f);
            this.unlocName = unlocName;
            this.colorCode = colorCode;
        }

        public Color4f getColor()
        {
            return this.color;
        }

        public String getDisplayname()
        {
            return StringUtils.translate(this.unlocName);
        }

        public String getColorCode()
        {
            return this.colorCode;
        }

        public String getFormattingCode()
        {
            return this.colorCode + GuiBase.TXT_BOLD;
        }
    }

    public enum SortCriteria
    {
        NAME_EXPECTED,
        NAME_FOUND,
        COUNT;
    }
}
