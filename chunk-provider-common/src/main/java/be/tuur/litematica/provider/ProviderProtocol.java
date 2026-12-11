package be.tuur.litematica.provider;

import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;

/** Versioned, request/reply protocol. Snapshots never enter the player's chunk cache. */
public final class ProviderProtocol {
    private static boolean registered;
    public static synchronized void register() {
        if (registered) return;
        net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry.serverboundPlay().register(Request.TYPE, Request.CODEC);
        net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry.clientboundPlay().register(Reply.TYPE, Reply.CODEC);
        net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry.clientboundPlay().register(Limits.TYPE, Limits.CODEC);
        registered = true;
    }
    public static final int VERSION = 2;
    public static final int MAX_PART = 512 * 1024;
    public static final int MAX_SNAPSHOT = 8 * 1024 * 1024;
    public static final int MAX_INFLATED = 32 * 1024 * 1024;

    public record Request(long session, int sequence, String dimension, int x, int z,
                          boolean entities, boolean blocksOnly, boolean cancel) implements CustomPacketPayload {
        public static final Type<Request> TYPE = new Type<>(Identifier.fromNamespaceAndPath("litematica_chunks", "request_v2"));
        public static final StreamCodec<FriendlyByteBuf, Request> CODEC = StreamCodec.of(
            (b, p) -> { b.writeLong(p.session); b.writeVarInt(p.sequence); b.writeUtf(p.dimension, 256);
                b.writeInt(p.x); b.writeInt(p.z); b.writeBoolean(p.entities); b.writeBoolean(p.blocksOnly); b.writeBoolean(p.cancel); },
            b -> new Request(b.readLong(), b.readVarInt(), b.readUtf(256), b.readInt(), b.readInt(), b.readBoolean(), b.readBoolean(), b.readBoolean()));
        @Override public Type<Request> type() { return TYPE; }
    }

    public record Reply(long session, int sequence, int x, int z, int part, int total,
                        String error, byte[] bytes) implements CustomPacketPayload {
        public static final Type<Reply> TYPE = new Type<>(Identifier.fromNamespaceAndPath("litematica_chunks", "reply_v2"));
        public static final StreamCodec<FriendlyByteBuf, Reply> CODEC = StreamCodec.of(
            (b, p) -> { b.writeLong(p.session); b.writeVarInt(p.sequence); b.writeInt(p.x); b.writeInt(p.z);
                b.writeVarInt(p.part); b.writeVarInt(p.total); b.writeUtf(p.error, 512); b.writeByteArray(p.bytes); },
            b -> new Reply(b.readLong(), b.readVarInt(), b.readInt(), b.readInt(), b.readVarInt(),
                b.readVarInt(), b.readUtf(512), b.readByteArray(MAX_PART)));
        @Override public Type<Reply> type() { return TYPE; }
    }

    public record Limits(int perPlayer) implements CustomPacketPayload {
        public static final Type<Limits> TYPE = new Type<>(Identifier.fromNamespaceAndPath("litematica_chunks", "limits_v2"));
        public static final StreamCodec<FriendlyByteBuf, Limits> CODEC = StreamCodec.of(
            (b, p) -> b.writeVarInt(p.perPlayer), b -> new Limits(Math.clamp(b.readVarInt(), 1, 128)));
        @Override public Type<Limits> type() { return TYPE; }
    }
    private ProviderProtocol() {}
}
