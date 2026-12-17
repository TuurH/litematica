package fi.dy.masa.litematica.network;

import be.tuur.litematica.provider.*;
import be.tuur.litematica.provider.ProviderProtocol.*;
import io.netty.buffer.Unpooled;
import java.io.IOException;
import java.util.*;
import java.util.concurrent.*;
import fi.dy.masa.litematica.config.Configs;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.networking.v1.*;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.ticks.SavedTick;
import net.minecraft.world.ticks.TickPriority;
import fi.dy.masa.litematica.Litematica;
import fi.dy.masa.litematica.util.EntityUtils;
import fi.dy.masa.litematica.world.*;
import fi.dy.masa.malilib.gui.Message.MessageType;
import fi.dy.masa.malilib.util.InfoUtils;
import fi.dy.masa.malilib.util.data.tag.converter.DataConverterNbt;

/** Small task-owned cache, separate from both rendered worlds; all access is on the client thread. */
public final class RemoteChunkSession implements AutoCloseable {
    private static final Map<Long, RemoteChunkSession> SESSIONS = new HashMap<>();
    private static int serverWindow = 1;
    private static long nextSession = new Random().nextLong();
    private final long id = ++nextSession;
    private final ClientLevel source = Minecraft.getInstance().level;
    private final boolean entities;
    private final LinkedHashMap<ChunkPos, Snapshot> snapshots = new LinkedHashMap<>();
    private final Set<ChunkPos> protectedChunks = new HashSet<>();
    private WorldSchematic world;
    private int sequence;
    private final boolean blocksOnly;
    private final int window = Configs.Generic.CHUNK_PROVIDER_WINDOW.getIntegerValue();
    private final int capacity = window + 16;
    private final Map<Integer, PendingRead> reads = new LinkedHashMap<>();
    private final Set<ChunkPos> requested = new HashSet<>();
    private final ExecutorService inflaters = Executors.newFixedThreadPool(Configs.Generic.CHUNK_PROVIDER_WORKERS.getIntegerValue(),
        Thread.ofPlatform().daemon().name("Litematica chunk decompressor-", 0).factory());
    private final Semaphore inflateSlots = new Semaphore(Configs.Generic.CHUNK_PROVIDER_WORKERS.getIntegerValue());
    private long bufferedBytes;
    private long retryAt;
    private ChunkPos haloFocus;
    private int peakInFlight;
    private long receivedBytes;
    private static class PendingRead {
        final ChunkPos pos; long started = System.nanoTime();
        BoundedTransfer.Assembly assembly = new BoundedTransfer.Assembly();
        CompletableFuture<byte[]> inflated; byte[] compressed; int bytes;
        PendingRead(ChunkPos pos) { this.pos = pos; }
    }
    public int peakInFlight() { return peakInFlight; }
    public long receivedBytes() { return receivedBytes; }
    private boolean closed;
    private boolean failed;
    private String error;

    public record Snapshot(ChunkSchematic chunk, List<SavedTick<net.minecraft.world.level.block.Block>> blocks,
        List<SavedTick<net.minecraft.world.level.material.Fluid>> fluids) {}

    public static void initialize() {
        // The companion may also be installed in an integrated server. Register the same codecs only once.
        ProviderProtocol.register();
        ClientPlayNetworking.registerGlobalReceiver(Limits.TYPE, (limits, context) -> serverWindow = limits.perPlayer());
        ClientPlayNetworking.registerGlobalReceiver(Reply.TYPE, (reply, context) -> {
            RemoteChunkSession owner = SESSIONS.get(reply.session());
            if (owner != null) owner.receive(reply);
        });
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> { closeAll(); serverWindow = 1; });
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            for (RemoteChunkSession session : List.copyOf(SESSIONS.values())) {
                if (client.level != session.source) session.close();
                else session.pump();
            }
        });
    }

    public static boolean available() {
        return Minecraft.getInstance().getConnection() != null && ClientPlayNetworking.canSend(Request.TYPE);
    }
    public static boolean isSnapshotWorld(net.minecraft.world.level.Level world) {
        return SESSIONS.values().stream().anyMatch(session -> session.world == world);
    }
    private static void closeAll() { for (var session : List.copyOf(SESSIONS.values())) session.close(); }
    public RemoteChunkSession(boolean entities) { this(entities, false); }
    public RemoteChunkSession(boolean entities, boolean blocksOnly) {
        this.entities = entities; this.blocksOnly = blocksOnly; SESSIONS.put(id, this);
    }
    /** The provider error that ended this session, or null. */
    public String error() { return error; }
    public boolean failed() { return failed || closed || source != Minecraft.getInstance().level; }
    public WorldSchematic world() { return world; }
    public Snapshot snapshot(ChunkPos pos) { return snapshots.get(pos); }

    /** Fill the request window before waiting for any individual reply. */
    public void prefetch(Collection<ChunkPos> positions) { prefetch(positions, Set.of()); }
    public void prefetch(Collection<ChunkPos> positions, Set<ChunkPos> excluded) {
        if (failed() || !available() || System.nanoTime() < retryAt) return;
        for (ChunkPos pos : positions) {
            if (reads.size() >= Math.min(window, serverWindow) || snapshots.size() + reads.size() >= capacity) break;
            if (excluded.contains(pos) || (blocksOnly && fi.dy.masa.litematica.util.WorldUtils.isClientChunkLoaded(source, pos.x(), pos.z()))) continue;
            request(pos);
        }
    }

    private void request(ChunkPos pos) {
        if (snapshots.containsKey(pos) || requested.contains(pos) || reads.size() >= Math.min(window, serverWindow) ||
            snapshots.size() + reads.size() >= capacity || System.nanoTime() < retryAt) return;
        int seq = ++sequence;
        reads.put(seq, new PendingRead(pos)); requested.add(pos);
        peakInFlight = Math.max(peakInFlight, reads.size());
        ClientPlayNetworking.send(new Request(id, seq, source.dimension().identifier().toString(), pos.x(), pos.z(), entities, blocksOnly, false));
    }

    public boolean ensure(ChunkPos pos, int radius) {
        if (failed() || !available()) return false;
        if (radius == 0) { request(pos); return snapshots.containsKey(pos); }
        // A visible-only capture focuses one halo at a time; speculative halos must not evict each other.
        if (haloFocus != null && !haloFocus.equals(pos) && !haloReady()) return false;
        haloFocus = pos;
        protectedChunks.clear();
        for (int x = pos.x() - radius; x <= pos.x() + radius; x++)
            for (int z = pos.z() - radius; z <= pos.z() + radius; z++) protectedChunks.add(new ChunkPos(x, z));
        while (snapshots.size() + reads.size() + protectedChunks.stream().filter(p -> !snapshots.containsKey(p) && !requested.contains(p)).count() > capacity) {
            ChunkPos evict = snapshots.keySet().stream().filter(p -> !protectedChunks.contains(p)).findFirst().orElse(null);
            if (evict == null) break;
            release(evict);
        }
        for (ChunkPos target : protectedChunks) request(target);
        return haloReady();
    }
    private boolean haloReady() { return snapshots.keySet().containsAll(protectedChunks); }

    public void release(ChunkPos pos) {
        snapshots.remove(pos);
        if (world != null) world.getChunkSource().unloadChunk(pos.x(), pos.z());
    }

    private void receive(Reply r) {
        PendingRead p = reads.get(r.sequence());
        if (closed || source != Minecraft.getInstance().level || r.session() != id || p == null ||
            r.x() != p.pos.x() || r.z() != p.pos.z()) return;
        if (r.error().equals("BUSY")) {
            reads.remove(r.sequence()); requested.remove(p.pos); bufferedBytes -= p.bytes;
            retryAt = System.nanoTime() + 100_000_000L; return;
        }
        if (!r.error().isEmpty()) { fail(r.error()); return; }
        try {
            if (p.inflated != null) throw new IOException("Duplicate snapshot after completion");
            bufferedBytes += r.bytes().length; p.bytes += r.bytes().length; receivedBytes += r.bytes().length;
            p.started = System.nanoTime();
            if (bufferedBytes > 64L * 1024 * 1024) throw new IOException("Chunk receive buffer exceeded 64 MiB; lower the request window");
            byte[] compressed = p.assembly.add(r.part(), r.total(), r.bytes());
            if (compressed == null) return;
            p.assembly = null;
            p.compressed = compressed;
            startInflation(p);
        } catch (Exception e) { fail("Cannot receive remote chunk: " + e.getMessage()); }
    }

    private void startInflation(PendingRead p) {
        if (p.compressed == null || p.inflated != null || !inflateSlots.tryAcquire()) return;
        byte[] compressed = p.compressed; p.compressed = null;
        p.inflated = CompletableFuture.supplyAsync(() -> {
            try { return BoundedTransfer.inflate(compressed); }
            catch (IOException e) { throw new CompletionException(e); }
        }, inflaters);
    }

    private void pump() {
        long start = System.nanoTime();
        for (var entry : List.copyOf(reads.entrySet())) {
            PendingRead p = entry.getValue();
            if (p.inflated == null && System.nanoTime() - p.started > 60_000_000_000L) { fail("Chunk provider timed out; retry the operation"); return; }
            startInflation(p);
            if (p.inflated == null || !p.inflated.isDone()) continue;
            try {
                byte[] raw = p.inflated.join();
                if (world == null) world = SchematicWorldHandler.createSchematicWorld(null);
                if (world == null) throw new IOException("No world available");
                decode(p.pos, raw);
                reads.remove(entry.getKey()); requested.remove(p.pos); bufferedBytes -= p.bytes;
                inflateSlots.release();
            } catch (Exception e) { Litematica.LOGGER.warn("Invalid remote chunk snapshot", e); fail("Cannot decode remote chunk: " + e.getMessage()); return; }
            if (System.nanoTime() - start > Configs.Generic.SCAN_BUDGET_MS.getIntegerValue() * 1_000_000L) break;
        }
    }

    private void decode(ChunkPos pos, byte[] raw) throws IOException {
        FriendlyByteBuf b = new FriendlyByteBuf(Unpooled.wrappedBuffer(raw));
        try {
            if (b.readVarInt() != ProviderProtocol.VERSION || b.readInt() != source.getMinY()) throw new IOException("Snapshot version or height mismatch");
            ChunkSchematic chunk = new ChunkSchematic(world, pos) {
                @Override public boolean isEmpty() {
                    for (var section : getSections()) if (!section.hasOnlyAir()) return false;
                    return true;
                }
            };
            int count = b.readVarInt();
            if (count != chunk.getSections().length) throw new IOException("Invalid section count");
            for (var section : chunk.getSections()) section.read(b);
            for (int i = boundedCount(b, 262144); i > 0; i--) {
                CompoundTag tag = b.readNbt();
                if (tag == null) throw new IOException("Missing block entity tag");
                BlockPos bp = new BlockPos(tag.getIntOr("x", 0), tag.getIntOr("y", 0), tag.getIntOr("z", 0));
                if (!ChunkPos.containing(bp).equals(pos) || bp.getY() < source.getMinY() || bp.getY() >= source.getMaxY())
                    throw new IOException("Block entity outside requested chunk");
                BlockEntity entity = BlockEntity.loadStatic(bp, chunk.getBlockState(bp), tag, source.registryAccess());
                if (entity != null) { entity.setLevel(world); chunk.setBlockEntity(entity); }
            }
            world.getChunkSource().replaceChunk(pos.x(), pos.z(), chunk);
            for (int i = boundedCount(b, 16384); i > 0; i--) {
                CompoundTag tag = b.readNbt();
                if (tag == null) throw new IOException("Missing entity tag");
                var entity = EntityUtils.createEntityAndPassengersFromData(DataConverterNbt.fromVanillaCompound(tag), world);
                if (entity != null) EntityUtils.spawnEntityAndPassengersInWorld(entity, world);
            }
            var blocks = readTicks(b, BuiltInRegistries.BLOCK, pos);
            var fluids = readTicks(b, BuiltInRegistries.FLUID, pos);
            if (b.isReadable()) throw new IOException("Trailing snapshot data");
            snapshots.put(pos, new Snapshot(chunk, blocks, fluids));
        } finally { b.release(); }
    }

    private static int boundedCount(FriendlyByteBuf b, int max) throws IOException {
        int n = b.readVarInt();
        if (n < 0 || n > max) throw new IOException("Invalid snapshot list size");
        return n;
    }
    private static <T> List<SavedTick<T>> readTicks(FriendlyByteBuf b, Registry<T> registry, ChunkPos chunk) throws IOException {
        List<SavedTick<T>> ticks = new ArrayList<>();
        for (int i = boundedCount(b, 262144); i > 0; i--) {
            T type = registry.getValue(Identifier.parse(b.readUtf(256)));
            BlockPos pos = b.readBlockPos();
            int delay = b.readInt();
            TickPriority priority = TickPriority.byValue(b.readVarInt());
            if (type == null || !ChunkPos.containing(pos).equals(chunk)) throw new IOException("Invalid scheduled tick");
            ticks.add(new SavedTick<>(type, pos, delay, priority));
        }
        return ticks;
    }
    private void fail(String error) {
        failed = true; this.error = error;
        InfoUtils.showGuiOrInGameMessage(MessageType.ERROR, "litematica.message.chunk_provider_error", error);
        close();
    }
    @Override public void close() {
        if (closed) return;
        closed = true;
        if (available()) ClientPlayNetworking.send(new Request(id, sequence, source.dimension().identifier().toString(), 0, 0, entities, blocksOnly, true));
        SESSIONS.remove(id);
        reads.clear(); requested.clear(); bufferedBytes = 0;
        inflaters.shutdownNow();
        snapshots.clear();
        if (world != null) { world.clearEntities(); world = null; }
    }
}
