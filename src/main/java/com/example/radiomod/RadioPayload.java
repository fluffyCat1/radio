package com.example.radiomod;

import net.minecraft.core.BlockPos;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.ResourceLocation;

public record RadioPayload(BlockPos pos, String url, boolean play) implements CustomPacketPayload {
    public static final Type<RadioPayload> TYPE =
            new Type<>(ResourceLocation.fromNamespaceAndPath(RadioMod.ID, "set"));
    public static final StreamCodec<RegistryFriendlyByteBuf, RadioPayload> CODEC = StreamCodec.composite(
            BlockPos.STREAM_CODEC, RadioPayload::pos,
            ByteBufCodecs.stringUtf8(500), RadioPayload::url,
            ByteBufCodecs.BOOL, RadioPayload::play,
            RadioPayload::new);

    @Override
    public Type<? extends CustomPacketPayload> type() { return TYPE; }
}
