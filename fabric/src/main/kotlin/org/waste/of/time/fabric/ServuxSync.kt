package org.waste.of.time.fabric

import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry
import net.fabricmc.loader.api.FabricLoader
import net.minecraft.core.BlockPos
import net.minecraft.nbt.CompoundTag
import net.minecraft.nbt.NbtAccounter
import net.minecraft.nbt.NbtIo
import net.minecraft.network.FriendlyByteBuf
import net.minecraft.network.codec.StreamCodec
import net.minecraft.network.protocol.common.custom.CustomPacketPayload
import net.minecraft.resources.Identifier
import net.minecraft.util.ProblemReporter
import net.minecraft.world.entity.vehicle.ContainerEntity
import net.minecraft.world.level.block.entity.BlockEntity
import net.minecraft.world.level.storage.TagValueInput
import org.waste.of.time.WorldTools.LOG
import org.waste.of.time.WorldTools.mc
import org.waste.of.time.manager.CaptureManager
import org.waste.of.time.storage.cache.HotCache
import org.waste.of.time.storage.cache.HotCache.isSupported
import org.waste.of.time.storage.cache.HotCache.markScanned
import java.io.ByteArrayInputStream

/**
 * Pulls block entity and container entity data from a Servux server while capturing,
 * so containers do not have to be opened by hand.
 */
object ServuxSync {
    private const val PROTOCOL_VERSION = 2
    private const val REQUESTS_PER_TICK = 5
    private const val RETRY_TICKS = 200L

    private const val S2C_METADATA = 1
    private const val C2S_METADATA_REQUEST = 2
    private const val C2S_BLOCK_ENTITY_REQUEST = 3
    private const val C2S_ENTITY_REQUEST = 4
    private const val S2C_BLOCK_RESPONSE = 5
    private const val S2C_ENTITY_RESPONSE = 6

    class Payload(
        val packetType: Int,
        val pos: BlockPos = BlockPos.ZERO,
        val entityId: Int = -1,
        val tag: CompoundTag? = null
    ) : CustomPacketPayload {
        override fun type() = TYPE

        private fun write(buf: FriendlyByteBuf) {
            buf.writeVarInt(packetType)
            when (packetType) {
                C2S_METADATA_REQUEST -> buf.writeNbt(tag)
                C2S_BLOCK_ENTITY_REQUEST -> buf.writeBlockPos(pos)
                C2S_ENTITY_REQUEST -> buf.writeVarInt(entityId)
            }
        }

        companion object {
            val TYPE = CustomPacketPayload.Type<Payload>(Identifier.fromNamespaceAndPath("servux", "entity_data"))
            val CODEC: StreamCodec<FriendlyByteBuf, Payload> =
                CustomPacketPayload.codec({ payload, buf -> payload.write(buf) }, ::read)

            private fun read(buf: FriendlyByteBuf): Payload {
                val payload = when (val type = buf.readVarInt()) {
                    S2C_BLOCK_RESPONSE -> Payload(type, pos = buf.readBlockPos(), tag = buf.readGzipNbt())
                    S2C_ENTITY_RESPONSE -> Payload(type, entityId = buf.readVarInt(), tag = buf.readGzipNbt())
                    else -> Payload(type)
                }
                // unread bytes would disconnect the client
                buf.skipBytes(buf.readableBytes())
                return payload
            }

            private fun FriendlyByteBuf.readGzipNbt(): CompoundTag {
                val bytes = ByteArray(readInt())
                readBytes(bytes)
                return NbtIo.readCompressed(ByteArrayInputStream(bytes), NbtAccounter.unlimitedHeap())
            }
        }
    }

    private var litematica = false
    private var disabled = false
    private var handshaken = false
    private var tick = 0L
    private var level: Any? = null
    private val received = HashMap<BlockPos, BlockEntity>()
    private val requested = HashMap<BlockPos, Long>()
    private val receivedEntities = HashSet<Int>()
    private val requestedEntities = HashMap<Int, Long>()

    fun initialize() {
        // Prefer Litematica's connection: its channel has its own server permission
        litematica = FabricLoader.getInstance().isModLoaded("litematica")
        if (litematica) return
        // MiniHUD registers the channel used below, and a second registration throws
        disabled = FabricLoader.getInstance().isModLoaded("minihud")
        if (disabled) return
        PayloadTypeRegistry.serverboundPlay().register(Payload.TYPE, Payload.CODEC)
        PayloadTypeRegistry.clientboundPlay().register(Payload.TYPE, Payload.CODEC)
        ClientPlayNetworking.registerGlobalReceiver(Payload.TYPE) { payload, _ ->
            if (payload.packetType == S2C_METADATA) {
                handshaken = true
                LOG.info("Servux entity data available")
            } else {
                receive(payload)
            }
        }
    }

    @JvmStatic
    fun onLitematicaPacket(data: Any) {
        if (!CaptureManager.capturing) return
        try {
            when (LitematicaBridge.type(data)) {
                "PACKET_S2C_BLOCK_NBT_RESPONSE_SIMPLE" -> receive(
                    Payload(S2C_BLOCK_RESPONSE, pos = LitematicaBridge.pos(data), tag = LitematicaBridge.tag(data))
                )
                "PACKET_S2C_ENTITY_NBT_RESPONSE_SIMPLE" -> receive(
                    Payload(S2C_ENTITY_RESPONSE, entityId = LitematicaBridge.entityId(data), tag = LitematicaBridge.tag(data))
                )
            }
        } catch (e: Exception) {
            LOG.error("Failed to read Litematica Servux packet", e)
        }
    }

    private fun connected(): Boolean {
        if (litematica) return LitematicaBridge.isConnected()
        if (!ClientPlayNetworking.canSend(Payload.TYPE)) return false
        if (!handshaken && tick % 100 == 1L) {
            val tag = CompoundTag().apply { putInt("version", PROTOCOL_VERSION) }
            ClientPlayNetworking.send(Payload(C2S_METADATA_REQUEST, tag = tag))
        }
        return handshaken
    }

    private fun requestBlockEntity(pos: BlockPos) {
        if (litematica) LitematicaBridge.requestBlockEntity(pos)
        else ClientPlayNetworking.send(Payload(C2S_BLOCK_ENTITY_REQUEST, pos = pos))
    }

    private fun requestEntity(entityId: Int) {
        if (litematica) LitematicaBridge.requestEntity(entityId)
        else ClientPlayNetworking.send(Payload(C2S_ENTITY_REQUEST, entityId = entityId))
    }

    fun reset() {
        handshaken = false
        level = null
        clearRequests()
    }

    private fun clearRequests() {
        received.clear()
        requested.clear()
        receivedEntities.clear()
        requestedEntities.clear()
    }

    fun tick() {
        if (disabled) return
        if (!CaptureManager.capturing) {
            reset()
            return
        }
        val world = mc.level ?: return
        tick++
        if (level !== world) {
            level = world
            clearRequests()
        }
        try {
            if (connected()) requestPending()
        } catch (e: Exception) {
            LOG.error("Servux sync failed", e)
        }
    }

    private fun requestPending() {
        val world = mc.level ?: return
        // scanning every loaded chunk is not needed each tick
        if (tick % 2 != 0L) return

        var budget = REQUESTS_PER_TICK * 2
        for (chunk in HotCache.chunks.values) {
            for ((pos, blockEntity) in chunk.cachedBlockEntities) {
                if (budget == 0) return
                if (received[pos] === blockEntity || world.getBlockEntity(pos) !== blockEntity) continue
                if (!due(requested[pos])) continue
                requested[pos] = tick
                requestBlockEntity(pos)
                budget--
            }
        }
        for (cacheable in HotCache.entities.values.flatten()) {
            if (budget == 0) return
            val entity = cacheable.entity
            if (entity !is ContainerEntity || entity.id in receivedEntities) continue
            if (world.getEntity(entity.id) !== entity || !due(requestedEntities[entity.id])) continue
            requestedEntities[entity.id] = tick
            requestEntity(entity.id)
            budget--
        }
    }

    private fun due(requestedAt: Long?) = requestedAt == null || tick - requestedAt >= RETRY_TICKS

    private fun receive(payload: Payload) {
        if (!CaptureManager.capturing) return
        val world = mc.level ?: return
        val tag = payload.tag ?: return
        try {
            val input = TagValueInput.create(ProblemReporter.DISCARDING, world.registryAccess(), tag)
            when (payload.packetType) {
                S2C_BLOCK_RESPONSE -> world.getBlockEntity(payload.pos)?.let {
                    it.loadWithComponents(input)
                    received[it.blockPos] = it
                    if (it.isSupported) it.markScanned()
                }
                S2C_ENTITY_RESPONSE -> world.getEntity(payload.entityId)?.let {
                    if (it is ContainerEntity) {
                        it.readChestVehicleSaveData(input)
                        receivedEntities.add(it.id)
                        it.markScanned()
                    }
                }
            }
        } catch (e: Exception) {
            LOG.error("Failed to apply Servux data", e)
        }
    }
}
