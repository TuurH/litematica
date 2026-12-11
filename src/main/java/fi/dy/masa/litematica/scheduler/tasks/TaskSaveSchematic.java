package fi.dy.masa.litematica.scheduler.tasks;

import java.nio.file.Path;
import java.util.*;
import javax.annotation.Nullable;
import com.google.common.collect.ImmutableMap;
import org.jetbrains.annotations.NotNull;

import net.minecraft.core.BlockPos;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;

import fi.dy.masa.malilib.gui.Message.MessageType;
import fi.dy.masa.malilib.util.InfoUtils;
import fi.dy.masa.malilib.util.position.IntBoundingBox;
import fi.dy.masa.litematica.data.EntityDataManager;
import fi.dy.masa.litematica.data.SchematicHolder;
import fi.dy.masa.litematica.render.infohud.InfoHud;
import fi.dy.masa.litematica.schematic.LitematicaSchematic;
import fi.dy.masa.litematica.selection.AreaSelection;
import fi.dy.masa.litematica.selection.Box;
import fi.dy.masa.litematica.util.PositionUtils;

public class TaskSaveSchematic extends TaskProcessChunkBase
{
    private final fi.dy.masa.litematica.network.RemoteChunkSession remote;
    private final LitematicaSchematic schematic;
    private final BlockPos origin;
    private final ImmutableMap<@NotNull String, @NotNull Box> subRegions;
    private final Set<UUID> existingEntities = new HashSet<>();
    @Nullable private final Path dir;
    @Nullable private final String fileName;
    private final LitematicaSchematic.SchematicSaveInfo info;
    private final boolean overrideFile;
    protected final boolean fromSchematicWorld;

    public TaskSaveSchematic(LitematicaSchematic schematic, AreaSelection area, LitematicaSchematic.SchematicSaveInfo info)
    {
        this(null, null, schematic, area, info, false);
    }

    public TaskSaveSchematic(@Nullable Path dir, @Nullable String fileName, LitematicaSchematic schematic, AreaSelection area, LitematicaSchematic.SchematicSaveInfo info, boolean overrideFile)
    {
        super("litematica.gui.label.task_name.save_schematic");

        this.dir = dir;
        this.fileName = fileName;
        this.schematic = schematic;
        this.origin = area.getEffectiveOrigin();
        this.subRegions = area.getAllSubRegions();
        this.info = info;
        this.overrideFile = overrideFile;
        this.fromSchematicWorld = info.fromSchematicWorld();
        this.remote = !this.fromSchematicWorld && this.isClientWorld &&
            fi.dy.masa.litematica.network.RemoteChunkSession.available()
            ? new fi.dy.masa.litematica.network.RemoteChunkSession(!info.ignoreEntities()) : null;

        this.addPerChunkBoxes(area.getAllSubRegionBoxes());
    }

    @Override
    public boolean execute(net.minecraft.util.profiling.ProfilerFiller profiler)
    {
        if (this.remote != null && !this.info.visibleOnly()) this.remote.prefetch(this.pendingChunks);
        return super.execute(profiler);
    }

    @Override
    public void createTimer(int interval)
    {
        super.createTimer(this.remote != null ? 1 : interval);
    }

    @Override
    public boolean canExecute()
    {
        return super.canExecute() && (this.remote == null || !this.remote.failed());
    }

    @Override
    protected boolean canProcessChunk(ChunkPos pos)
    {
        if (this.fromSchematicWorld)
        {
            return this.schematicWorld != null && this.schematicWorld.getChunkSource().hasChunk(pos.x(), pos.z());
        }

        if (this.remote != null)
        {
            return this.remote.ensure(pos, this.info.visibleOnly() ? 1 : 0);
        }

        // Request entity data from Servux, if the ClientWorld matches, and treat it as not yet loaded
        if ((EntityDataManager.getInstance().hasServuxServer() ||
            EntityDataManager.getInstance().getIfReceivedBackupPackets()) &&
            Objects.equals(EntityDataManager.getInstance().getBestWorld(), this.clientWorld))
        {
            if (EntityDataManager.getInstance().hasCompletedChunk(pos))
            {
                return this.areSurroundingChunksLoaded(pos, this.clientWorld, 0);
            }
            else if (EntityDataManager.getInstance().hasPendingChunk(pos) == false)
            {
                ImmutableMap<@NotNull String, @NotNull IntBoundingBox> volumes = PositionUtils.getBoxesWithinChunk(pos.x(), pos.z(), this.subRegions);
                int minY = 319;         // Invert Values
                int maxY = -60;

                for (Map.Entry<String, IntBoundingBox> volumeEntry : volumes.entrySet())
                {
                    IntBoundingBox bb = volumeEntry.getValue();

                    minY = Math.min(bb.minY(), minY);
                    maxY = Math.max(bb.maxY(), maxY);
                }

                if (this.areSurroundingChunksLoaded(pos, this.clientWorld, 0))
                {
                    if (EntityDataManager.getInstance().hasServuxServer())
                    {
                        EntityDataManager.getInstance().requestServuxBulkEntityData(pos, minY, maxY);
                    }
                    else if (EntityDataManager.getInstance().getIfReceivedBackupPackets())
                    {
                        EntityDataManager.getInstance().requestBackupBulkEntityData(pos, minY, maxY);
                    }
                }
                else
                {
                    return false;
                }
            }

            return false;
        }

        return this.areSurroundingChunksLoaded(pos, this.clientWorld, 0);
    }

    @Override
    protected boolean processChunk(ChunkPos pos)
    {
        Level world = this.remote != null ? this.remote.world() : (this.fromSchematicWorld ? this.schematicWorld : this.world);
        ImmutableMap<@NotNull String, @NotNull IntBoundingBox> volumes = PositionUtils.getBoxesWithinChunk(pos.x(), pos.z(), this.subRegions);
        this.schematic.takeBlocksFromWorldWithinChunk(world, volumes, this.subRegions, this.info);

        if (this.info.ignoreEntities() == false)
        {
            this.schematic.takeEntitiesFromWorldWithinChunk(world, pos.x(), pos.z(), volumes, this.subRegions, this.existingEntities, this.origin);
        }

        if (this.remote != null)
        {
            var snapshot = this.remote.snapshot(pos);
            for (var entry : volumes.entrySet())
            {
                Box box = this.subRegions.get(entry.getKey());
                BlockPos min = PositionUtils.getMinCorner(box.getPos1(), box.getPos2());
                copyRemoteTicks(snapshot.blocks(), this.schematic.getScheduledBlockTicksForRegion(entry.getKey()), entry.getValue(), min);
                copyRemoteTicks(snapshot.fluids(), this.schematic.getScheduledFluidTicksForRegion(entry.getKey()), entry.getValue(), min);
            }
            // Visible-only capture retains a bounded halo for adjacent-block checks.
            if (!this.info.visibleOnly()) this.remote.release(pos);
        }

        if (this.remote == null && (EntityDataManager.getInstance().hasServuxServer() ||
            EntityDataManager.getInstance().getIfReceivedBackupPackets()) &&
            EntityDataManager.getInstance().hasCompletedChunk(pos) &&
            Objects.equals(EntityDataManager.getInstance().getBestWorld(), this.clientWorld))
        {
            EntityDataManager.getInstance().markCompletedChunkDirty(pos);
            // Mark Dirty for refresh
        }

        return true;
    }

    private static <T> void copyRemoteTicks(java.util.List<net.minecraft.world.ticks.SavedTick<T>> ticks,
            java.util.Map<BlockPos, net.minecraft.world.ticks.ScheduledTick<T>> target, IntBoundingBox box, BlockPos origin)
    {
        for (var tick : ticks)
        {
            BlockPos p = tick.pos();
            if (p.getX() >= box.minX() && p.getX() <= box.maxX() && p.getY() >= box.minY() &&
                p.getY() <= box.maxY() && p.getZ() >= box.minZ() && p.getZ() <= box.maxZ())
            {
                BlockPos relative = p.subtract(origin);
                target.put(relative, new net.minecraft.world.ticks.ScheduledTick<>(tick.type(), relative, tick.delay(), tick.priority(), 0));
            }
        }
    }

    @Override
    protected void onStop()
    {
        if (this.remote != null) this.remote.close();
        if (this.finished)
        {
            long time = System.currentTimeMillis();
            this.schematic.getMetadata().setTimeCreated(time);
            this.schematic.getMetadata().setTimeModified(time);
            this.schematic.getMetadata().setTotalBlocks(this.schematic.getTotalBlocksReadFromWorld());

            if (this.dir != null)
            {
                if (this.schematic.writeToFile(this.dir, this.fileName, this.overrideFile))
                {
                    if (this.printCompletionMessage)
                    {
                        InfoUtils.showGuiOrInGameMessage(MessageType.SUCCESS, "litematica.message.schematic_saved_as", this.fileName);
                    }
                }
                else
                {
                    InfoUtils.showGuiOrInGameMessage(MessageType.ERROR, "litematica.message.error.schematic_save_failed", this.fileName);
                }
            }
            // In-memory only
            else
            {
                String name = this.schematic.getMetadata().getName();
                SchematicHolder.getInstance().addSchematic(this.schematic, true);

                if (this.printCompletionMessage)
                {
                    InfoUtils.showGuiOrInGameMessage(MessageType.SUCCESS, "litematica.message.in_memory_schematic_created", name);
                }
            }
        }
        else
        {
            InfoUtils.showGuiOrInGameMessage(MessageType.WARNING, "litematica.message.error.schematic_save_interrupted");
        }

        InfoHud.getInstance().removeInfoHudRenderer(this, false);

        this.notifyListener();
    }
}
