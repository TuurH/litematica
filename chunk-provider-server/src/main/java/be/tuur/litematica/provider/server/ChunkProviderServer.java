package be.tuur.litematica.provider.server;

import be.tuur.litematica.provider.*;
import be.tuur.litematica.provider.ProviderProtocol.*;
import io.netty.buffer.Unpooled;
import java.io.*;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.networking.v1.*;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.core.Registry;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.resources.Identifier;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.*;
import net.minecraft.server.permissions.*;
import net.minecraft.util.ProblemReporter;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.chunk.*;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.storage.TagValueOutput;
import net.minecraft.world.phys.AABB;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.world.ticks.SavedTick;
import org.slf4j.LoggerFactory;

public final class ChunkProviderServer implements ModInitializer {
    private static final org.slf4j.Logger LOG = LoggerFactory.getLogger("litematica-chunk-provider");
    // Loading only: these tickets do not run redstone, entity AI or random ticks.
    private static final TicketType SNAPSHOT = Registry.register(BuiltInRegistries.TICKET_TYPE,
        Identifier.fromNamespaceAndPath("litematica_chunks", "snapshot"),
        new TicketType(1200, TicketType.FLAG_LOADING));
    private final Map<Key, Pending> pending = new LinkedHashMap<>();
    private ExecutorService compressors;
    private int perPlayer = 32;
    private int workers = 4;
    private int compressionLevel = 1;
    private int captureBudgetMs = 8;
    /**
     * The server's total upload in Mbit/s (0 = unknown: only each connection's own backpressure limits sends).
     * Chunk replies get whatever part of it normal game traffic is not using at the moment.
     */
    private int uploadLimitMbit = 10;
    /** Share of the upload kept free for bursts of game traffic and TCP/IP overhead. */
    private int uploadHeadroomPercent = 10;
    private long sendTokens;
    private int sendRotation;
    /** Bytes written to all player sockets (game traffic and chunk replies), counted on the netty threads. */
    private final java.util.concurrent.atomic.AtomicLong wireBytes = new java.util.concurrent.atomic.AtomicLong();
    private long providerBytesThisTick;
    /** Smoothed bytes per tick: all traffic, and chunk replies only (time constant about 5 ticks). */
    private double wireRate, providerRate;
    private static final String COUNTER = "litematica_provider_upload_counter";
    /** Smallest reply fragment; a chunk is still sent in at most 16 parts, as every client accepts. */
    private static final int MIN_PART = 16 * 1024;
    private long bufferedBytes;
    private final java.util.concurrent.atomic.AtomicLong compressorBytes = new java.util.concurrent.atomic.AtomicLong();
    private long maxBufferedBytes = 64L * 1024 * 1024;
    private final Map<Lease, Integer> leases = new HashMap<>();
    private int permissionLevel = 2;
    private int maxConcurrent = 128;
    private int chunksPerTick = 16;

    @Override public void onInitialize() {
        loadConfig();
        ProviderProtocol.register();
        ServerLifecycleEvents.SERVER_STARTING.register(server -> compressors = Executors.newFixedThreadPool(workers,
            Thread.ofPlatform().daemon().name("Litematica chunk compressor-", 0).factory()));
        ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> {
            countUpload(handler.player);
            if (ServerPlayNetworking.canSend(handler.player, Limits.TYPE)) ServerPlayNetworking.send(handler.player, new Limits(Math.min(perPlayer, maxConcurrent)));
        });
        ServerPlayNetworking.registerGlobalReceiver(Request.TYPE, (request, context) -> receive(context.player(), request));
        ServerTickEvents.END_SERVER_TICK.register(this::tick);
        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) -> cancel(handler.player.getUUID()));
        ServerLifecycleEvents.SERVER_STOPPING.register(server -> {
            for (Key key : List.copyOf(pending.keySet())) remove(key);
            if (compressors != null) compressors.shutdown();
        });
    }

    private void loadConfig() {
        Path path = FabricLoader.getInstance().getConfigDir().resolve("litematica-chunk-provider.properties");
        Properties config = new Properties();
        try {
            if (Files.exists(path)) try (Reader r = Files.newBufferedReader(path)) { config.load(r); }
            if (!config.containsKey("configVersion") && !config.containsKey("compressionThreads") &&
                config.getProperty("maxConcurrentChunks", "4").equals("4") && config.getProperty("snapshotsPerTick", "1").equals("1")) {
                config.setProperty("maxConcurrentChunks", "128"); config.setProperty("snapshotsPerTick", "16");
            }
            int version = integer(config, "configVersion", 1, 1, 99);
            if (version < 3) {
                // v2 had sendMiBPerTick=8 (160 MiB/s, effectively unlimited) and fast-but-large compression.
                config.remove("sendMiBPerTick");
                config.remove("sendKiBPerSecond");
                if (config.getProperty("compressionLevel", "1").equals("1")) config.setProperty("compressionLevel", "6");
            }
            config.setProperty("configVersion", "3");
            permissionLevel = integer(config, "permissionLevel", 2, 0, 4);
            maxConcurrent = integer(config, "maxConcurrentChunks", 128, 1, 512);
            perPlayer = integer(config, "maxChunksPerPlayer", 32, 1, 128);
            workers = integer(config, "compressionThreads", 4, 1, 16);
            compressionLevel = integer(config, "compressionLevel", 6, 0, 9);
            captureBudgetMs = integer(config, "captureBudgetMs", 8, 1, 45);
            uploadLimitMbit = integer(config, "uploadLimitMbit", 10, 0, 100000);
            uploadHeadroomPercent = integer(config, "uploadHeadroomPercent", 10, 0, 90);
            maxBufferedBytes = integer(config, "maxBufferedMiB", 64, 32, 512) * 1024L * 1024;
            chunksPerTick = integer(config, "snapshotsPerTick", 16, 1, 128);
            config.setProperty("permissionLevel", "" + permissionLevel);
            config.setProperty("maxConcurrentChunks", "" + maxConcurrent);
            config.setProperty("snapshotsPerTick", "" + chunksPerTick);
            config.setProperty("maxChunksPerPlayer", "" + perPlayer);
            config.setProperty("compressionThreads", "" + workers);
            config.setProperty("compressionLevel", "" + compressionLevel);
            config.setProperty("captureBudgetMs", "" + captureBudgetMs);
            config.setProperty("uploadLimitMbit", "" + uploadLimitMbit);
            config.setProperty("uploadHeadroomPercent", "" + uploadHeadroomPercent);
            config.setProperty("maxBufferedMiB", "" + (maxBufferedBytes / (1024 * 1024)));
            try (Writer w = Files.newBufferedWriter(path)) {
                config.store(w, "Restart to apply. permissionLevel=0 permits all players; default 2 requires game-master permission.\n" +
                    "uploadLimitMbit is the server's whole upload (0 = unknown). Chunk replies use what game traffic leaves free,\n" +
                    "minus uploadHeadroomPercent.");
            }
        } catch (IOException | IllegalArgumentException e) { LOG.warn("Cannot read chunk provider config; using defaults", e); }
    }

    private static int integer(Properties p, String key, int fallback, int min, int max) {
        return Math.clamp(Integer.parseInt(p.getProperty(key, "" + fallback)), min, max);
    }

    private void receive(ServerPlayer player, Request request) {
        Key key = new Key(player.getUUID(), request.session(), request.sequence());
        if (request.cancel()) {
            for (Key k : List.copyOf(pending.keySet()))
                if (k.player.equals(player.getUUID()) && k.session == request.session()) remove(k);
            return;
        }
        if (pending.containsKey(key)) return;
        if (request.sequence() == 1 && ServerPlayNetworking.canSend(player, Limits.TYPE))
            ServerPlayNetworking.send(player, new Limits(Math.min(perPlayer, maxConcurrent)));
        if (!player.permissions().hasPermission(new Permission.HasCommandLevel(PermissionLevel.byId(permissionLevel)))) {
            error(player, request, "Chunk provider permission denied (server permissionLevel=" + permissionLevel + ")");
            return;
        }
        if (!player.level().dimension().identifier().toString().equals(request.dimension())) {
            error(player, request, "Dimension changed; restart this operation");
            return;
        }
        if (Math.abs((long) request.x()) > 1_875_000 || Math.abs((long) request.z()) > 1_875_000 ||
            !player.level().getWorldBorder().isWithinBounds(new ChunkPos(request.x(), request.z()))) {
            error(player, request, "Chunk is outside the world border");
            return;
        }
        if (pending.size() >= maxConcurrent || pending.keySet().stream().filter(k -> k.player.equals(player.getUUID())).count() >= perPlayer) {
            error(player, request, "BUSY");
            return;
        }
        ServerLevel level = player.level();
        ChunkPos pos = new ChunkPos(request.x(), request.z());
        Lease lease = new Lease(level, pos);
        leases.merge(lease, 1, Integer::sum);
        level.getChunkSource().addTicketWithRadius(SNAPSHOT, pos, 0);
        try {
            CompletableFuture<ChunkResult<ChunkAccess>> future = level.getChunkSource().getChunkFuture(pos.x(), pos.z(), ChunkStatus.FULL, true);
            pending.put(key, new Pending(player, request, lease, future, System.nanoTime()));
        } catch (Exception e) {
            release(lease);
            error(player, request, "Could not load chunk");
            LOG.warn("Chunk request failed", e);
        }
    }

    private void tick(MinecraftServer server) {
        int captured = 0;
        long start = System.nanoTime();
        List<Map.Entry<Key, Pending>> ready = new ArrayList<>();
        for (Key key : List.copyOf(pending.keySet())) {
            Pending p = pending.get(key);
            if (p == null) continue;
            // The timeout covers loading and capture only: a captured chunk waiting for its share of the upload
            // limit is still progressing, and the client restarts its own timeout with every fragment.
            if (p.player.level() != p.lease.level || (p.encoded == null && System.nanoTime() - p.started > 55_000_000_000L)) {
                error(p.player, p.request, "Chunk request timed out or dimension changed"); remove(key); continue;
            }
            try {
                if (p.encoded == null) {
                    if (captured >= chunksPerTick || System.nanoTime() - start > captureBudgetMs * 1_000_000L ||
                        bufferedBytes + compressorBytes.get() >= maxBufferedBytes || !p.future.isDone()) continue;
                    ChunkAccess chunk = p.future.join().orElse(null);
                    if (chunk == null) throw new IOException("Chunk could not reach FULL status");
                    if (p.request.entities() && !p.lease.level.areEntitiesLoaded(p.lease.pos.pack())) continue;
                    // Read live world state exclusively on the server thread. Workers receive only owned byte arrays.
                    byte[] raw = encode(p.lease.level, chunk, p.request.entities(), p.request.blocksOnly());
                    if (bufferedBytes + compressorBytes.get() + raw.length * 2L > maxBufferedBytes) continue;
                    p.buffered = raw.length; bufferedBytes += raw.length;
                    compressorBytes.addAndGet(raw.length);
                    p.encoded = CompletableFuture.supplyAsync(() -> {
                        try { return BoundedTransfer.compress(raw, compressionLevel); }
                        catch (IOException e) { throw new CompletionException(e); }
                        finally { compressorBytes.addAndGet(-raw.length); }
                    }, compressors);
                    ++captured;
                    release(p.lease); p.leased = false;
                }
                if (!p.encoded.isDone()) continue;
                byte[] compressed = p.encoded.join();
                if (!p.accountedCompressed) {
                    bufferedBytes += compressed.length - p.buffered;
                    p.buffered = compressed.length; p.accountedCompressed = true;
                    p.compressed = compressed;
                }
                ready.add(Map.entry(key, p));
            } catch (Exception e) {
                error(p.player, p.request, "Chunk snapshot failed: " + e.getMessage());
                LOG.warn("Snapshot failed for {}", p.lease.pos, e); remove(key);
            }
        }
        send(ready);
    }

    /**
     * Sends reply fragments round-robin over all ready chunks (so players share the upload fairly), and only
     * while a player's connection is writable. With {@code uploadLimitMbit} set, replies get the part of the
     * upload that game traffic is not using: all bytes written to player sockets are measured, and the chunk
     * replies' own share is subtracted, so game packets keep priority while spare upload goes to chunks.
     * Sending without a limit filled the uplink and lagged every player.
     */
    private void send(List<Map.Entry<Key, Pending>> ready) {
        long wire = wireBytes.getAndSet(0);
        wireRate += (wire - wireRate) * 0.2;
        providerRate += (providerBytesThisTick - providerRate) * 0.2;
        providerBytesThisTick = 0;
        long perTick;
        if (uploadLimitMbit == 0) perTick = Integer.MAX_VALUE;
        else {
            double link = uploadLimitMbit * 1_000_000.0 / 8 / 20;
            double game = Math.max(0, wireRate - providerRate);
            // Never fully starve replies: a twentieth of the link is always available to them.
            perTick = (long) Math.max(link / 20, link * (100 - uploadHeadroomPercent) / 100 - game);
        }
        sendTokens = Math.min(sendTokens + perTick, perTick * 2);
        if (ready.isEmpty()) { sendTokens = Math.min(sendTokens, perTick); return; }
        int rotation = Math.floorMod(sendRotation++, ready.size());
        Collections.rotate(ready, -rotation);
        boolean progress = true;
        while (progress && sendTokens > 0) {
            progress = false;
            for (var entry : ready) {
                Pending p = entry.getValue();
                if (p.compressed == null || sendTokens <= 0) continue;
                if (!writable(p.player)) continue;
                byte[] compressed = p.compressed;
                int partSize = Math.min(ProviderProtocol.MAX_PART, Math.max(MIN_PART, (compressed.length + 15) / 16));
                int total = Math.max(1, (compressed.length + partSize - 1) / partSize);
                int from = p.part * partSize;
                int to = Math.min(from + partSize, compressed.length);
                ServerPlayNetworking.send(p.player, new Reply(p.request.session(), p.request.sequence(), p.request.x(), p.request.z(),
                    p.part++, total, "", Arrays.copyOfRange(compressed, from, to)));
                sendTokens -= to - from;
                providerBytesThisTick += to - from;
                progress = true;
                if (p.part >= total) { p.compressed = null; remove(entry.getKey()); }
            }
        }
    }

    /** Counts the bytes this player's socket sends, closest to the wire (after compression and encryption). */
    private void countUpload(ServerPlayer player) {
        var channel = player.connection.connection.channel;
        if (channel == null) return;
        channel.eventLoop().execute(() -> {
            if (channel.pipeline().get(COUNTER) != null) return;
            channel.pipeline().addFirst(COUNTER, new io.netty.channel.ChannelOutboundHandlerAdapter() {
                @Override public void write(io.netty.channel.ChannelHandlerContext ctx, Object msg, io.netty.channel.ChannelPromise promise) {
                    if (msg instanceof io.netty.buffer.ByteBuf buf) wireBytes.addAndGet(buf.readableBytes());
                    ctx.write(msg, promise);
                }
            });
        });
    }

    private static boolean writable(ServerPlayer player) {
        var channel = player.connection.connection.channel;
        return channel == null || channel.isWritable();
    }

    private static byte[] encode(ServerLevel level, ChunkAccess chunk, boolean includeEntities, boolean blocksOnly) throws IOException {
        FriendlyByteBuf b = new FriendlyByteBuf(Unpooled.buffer(16384, ProviderProtocol.MAX_INFLATED));
        try {
            b.writeVarInt(ProviderProtocol.VERSION);
            b.writeInt(level.getMinY());
            b.writeVarInt(chunk.getSections().length);
            for (LevelChunkSection section : chunk.getSections()) section.write(b);
            List<CompoundTag> blockEntities = new ArrayList<>();
            for (var pos : blocksOnly ? java.util.Set.<net.minecraft.core.BlockPos>of() : chunk.getBlockEntitiesPos()) {
                CompoundTag tag = chunk.getBlockEntityNbtForSaving(pos, level.registryAccess());
                if (tag != null) blockEntities.add(tag);
            }
            b.writeVarInt(blockEntities.size());
            for (CompoundTag tag : blockEntities) b.writeNbt(tag);
            List<CompoundTag> entities = new ArrayList<>();
            if (includeEntities) {
                ChunkPos pos = chunk.getPos();
                AABB box = new AABB(pos.getMinBlockX(), level.getMinY(), pos.getMinBlockZ(),
                    pos.getMaxBlockX() + 1, level.getMaxY(), pos.getMaxBlockZ() + 1);
                for (Entity entity : level.getEntities((Entity) null, box, e -> !(e instanceof Player))) {
                    if (!entity.chunkPosition().equals(pos) || entity.isPassenger()) continue;
                    TagValueOutput out = TagValueOutput.createWithContext(ProblemReporter.DISCARDING, level.registryAccess());
                    if (entity.save(out)) entities.add(out.buildResult());
                    if (entities.size() > 16384) throw new IOException("Too many entities in chunk");
                }
            }
            b.writeVarInt(entities.size());
            for (CompoundTag tag : entities) b.writeNbt(tag);
            ChunkAccess.PackedTicks ticks = blocksOnly ? new ChunkAccess.PackedTicks(List.of(), List.of()) : chunk.getTicksForSerialization(level.getGameTime());
            b.writeVarInt(ticks.blocks().size());
            for (var tick : ticks.blocks()) writeTick(b, tick, BuiltInRegistries.BLOCK.getKey(tick.type()).toString());
            b.writeVarInt(ticks.fluids().size());
            for (var tick : ticks.fluids()) writeTick(b, tick, BuiltInRegistries.FLUID.getKey(tick.type()).toString());
            byte[] raw = new byte[b.readableBytes()];
            b.readBytes(raw);
            return raw;
        } finally { b.release(); }
    }

    private static void writeTick(FriendlyByteBuf b, SavedTick<?> tick, String type) {
        b.writeUtf(type, 256); b.writeBlockPos(tick.pos()); b.writeInt(tick.delay()); b.writeVarInt(tick.priority().getValue());
    }

    private static void error(ServerPlayer player, Request r, String message) {
        if (ServerPlayNetworking.canSend(player, Reply.TYPE))
            ServerPlayNetworking.send(player, new Reply(r.session(), r.sequence(), r.x(), r.z(), 0, 1,
                message.substring(0, Math.min(256, message.length())), new byte[0]));
    }
    private void cancel(UUID player) {
        for (Key key : List.copyOf(pending.keySet())) if (key.player.equals(player)) remove(key);
    }
    private void remove(Key key) {
        Pending p = pending.remove(key);
        if (p == null) return;
        if (p.leased) release(p.lease);
        // Let already-owned raw buffers finish compressing; their memory reservation remains until the worker exits.
        bufferedBytes -= p.buffered;
    }
    private void release(Lease lease) {
        Integer remaining = leases.computeIfPresent(lease, (key, n) -> n <= 1 ? null : n - 1);
        if (remaining == null) lease.level.getChunkSource().removeTicketWithRadius(SNAPSHOT, lease.pos, 0);
    }
    private record Key(UUID player, long session, int sequence) {}
    private record Lease(ServerLevel level, ChunkPos pos) {}
    private static class Pending {
        final ServerPlayer player; final Request request; final Lease lease;
        final CompletableFuture<ChunkResult<ChunkAccess>> future; final long started;
        CompletableFuture<byte[]> encoded;
        boolean leased = true; boolean accountedCompressed; byte[] compressed;
        int buffered; int part;
        Pending(ServerPlayer player, Request request, Lease lease, CompletableFuture<ChunkResult<ChunkAccess>> future, long started) {
            this.player = player; this.request = request; this.lease = lease; this.future = future; this.started = started;
        }
    }
}
