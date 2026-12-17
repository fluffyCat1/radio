package com.example.radiomod;

import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.world.item.CreativeModeTabs;
import net.minecraft.world.level.block.SoundType;
import net.minecraft.world.level.block.entity.BlockEntityType;
import net.minecraft.world.level.block.state.BlockBehaviour;
import net.minecraft.world.phys.Vec3;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.event.BuildCreativeModeTabContentsEvent;
import net.neoforged.neoforge.network.event.RegisterPayloadHandlersEvent;
import net.neoforged.neoforge.registries.DeferredBlock;
import net.neoforged.neoforge.registries.DeferredHolder;
import net.neoforged.neoforge.registries.DeferredRegister;
import dev.ryanhcode.sable.companion.SableCompanion;

@Mod(RadioMod.ID)
public class RadioMod {
    public static final String ID = "radiomod";

    public static final DeferredRegister.Blocks BLOCKS = DeferredRegister.createBlocks(ID);
    public static final DeferredRegister.Items ITEMS = DeferredRegister.createItems(ID);
    public static final DeferredRegister<BlockEntityType<?>> BLOCK_ENTITIES =
            DeferredRegister.create(Registries.BLOCK_ENTITY_TYPE, ID);

    public static final DeferredBlock<RadioBlock> RADIO = BLOCKS.register("radio",
            () -> new RadioBlock(BlockBehaviour.Properties.of().strength(1.5f).sound(SoundType.WOOD)));

    public static final DeferredHolder<BlockEntityType<?>, BlockEntityType<RadioBlockEntity>> RADIO_BE =
            BLOCK_ENTITIES.register("radio",
                    () -> BlockEntityType.Builder.of(RadioBlockEntity::new, RADIO.get()).build(null));

    public RadioMod(IEventBus bus) {
        ITEMS.registerSimpleBlockItem(RADIO);
        BLOCKS.register(bus);
        ITEMS.register(bus);
        BLOCK_ENTITIES.register(bus);

        bus.addListener((BuildCreativeModeTabContentsEvent e) -> {
            if (e.getTabKey() == CreativeModeTabs.FUNCTIONAL_BLOCKS) e.accept(RADIO.get());
        });

        bus.addListener((RegisterPayloadHandlersEvent e) ->
                e.registrar("1").playToServer(RadioPayload.TYPE, RadioPayload.CODEC, (msg, ctx) -> {
                    var player = ctx.player();
                    var level = player.level();
                    BlockPos pos = msg.pos();
                    if (!level.isLoaded(pos)) return;
                    // учитывает корабли Sable / Aeronautics
                    double dist = SableCompanion.INSTANCE.distanceSquaredWithSubLevels(
                            level, player.position(), Vec3.atCenterOf(pos));
                    if (dist > 100 || !(level.getBlockEntity(pos) instanceof RadioBlockEntity radio)) return;
                    String url = msg.url().trim();
                    if (!url.isEmpty() && !url.startsWith("http://") && !url.startsWith("https://")) return;
                    radio.set(url, msg.play() && !url.isEmpty());
                }));
    }
}
