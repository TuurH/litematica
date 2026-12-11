package be.tuur.litematica.provider.test;

import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.Blocks;

public final class ServerFixtures implements ModInitializer {
    private static final net.minecraft.server.level.TicketType FIXTURE = net.minecraft.core.Registry.register(
        net.minecraft.core.registries.BuiltInRegistries.TICKET_TYPE,
        net.minecraft.resources.Identifier.fromNamespaceAndPath("litematica_chunk_provider_test", "fixture"),
        new net.minecraft.server.level.TicketType(net.minecraft.server.level.TicketType.NO_TIMEOUT, net.minecraft.server.level.TicketType.FLAG_LOADING));
    @Override public void onInitialize() {
        ServerLifecycleEvents.SERVER_STARTED.register(server -> {
            for (int x = 312; x <= 314; x++) {
                server.overworld().getChunkSource().addTicketWithRadius(FIXTURE, new net.minecraft.world.level.ChunkPos(x, 312), 0);
                server.overworld().getChunk(x, 312);
            }
            var source = server.createCommandSourceStack();
            server.getCommands().performPrefixedCommand(source, "fill 5000 80 5000 5039 83 5000 stone");
            server.getCommands().performPrefixedCommand(source, "setblock 5001 80 5000 chest{CustomName:{text:\"Remote chest\"}}");
            server.getCommands().performPrefixedCommand(source, "summon armor_stand 5002.5 81 5000.5 {CustomName:{text:\"Remote stand\"},NoGravity:1b}");
            server.overworld().scheduleTick(new BlockPos(5004, 80, 5000), Blocks.STONE, 20000);
            System.out.println("CHUNK_PROVIDER_FIXTURES_READY");
        });
        ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> {
            server.getCommands().performPrefixedCommand(server.createCommandSourceStack(), "op ChunkTester");
            server.getCommands().performPrefixedCommand(server.createCommandSourceStack(), "gamemode creative ChunkTester");
        });
    }
}
