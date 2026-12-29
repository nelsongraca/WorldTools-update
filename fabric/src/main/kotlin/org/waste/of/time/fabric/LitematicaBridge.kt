package org.waste.of.time.fabric

import net.minecraft.core.BlockPos
import net.minecraft.nbt.CompoundTag

/** Reflection access to Litematica, to avoid a build dependency on it and MaLiLib. */
object LitematicaBridge {
    private val manager by lazy { Class.forName("fi.dy.masa.litematica.data.EntityDataManager") }
    private val handler by lazy { Class.forName("fi.dy.masa.litematica.network.ServuxLitematicaHandler") }
    private val packet by lazy { Class.forName("fi.dy.masa.litematica.network.ServuxLitematicaPacket") }
    private val converter by lazy { Class.forName("fi.dy.masa.malilib.util.data.tag.converter.DataConverterNbt") }

    /** True once Litematica has completed its Servux handshake with entityDataSync on. */
    fun isConnected(): Boolean {
        val instance = manager.getMethod("getInstance").invoke(null)
        return manager.getMethod("isEnabled").invoke(instance) as Boolean &&
            manager.getMethod("hasServuxServer").invoke(instance) as Boolean
    }

    fun requestBlockEntity(pos: BlockPos) =
        send(packet.getMethod("BlockEntityRequest", BlockPos::class.java).invoke(null, pos))

    fun requestEntity(entityId: Int) =
        send(packet.getMethod("EntityRequest", Int::class.javaPrimitiveType).invoke(null, entityId))

    private fun send(request: Any) {
        val instance = handler.getMethod("getInstance").invoke(null)
        handler.methods.first { it.name == "encodeClientData" }.invoke(instance, request)
    }

    fun type(data: Any) = (packet.getMethod("getType").apply { isAccessible = true }.invoke(data) as Enum<*>).name

    fun pos(data: Any) = packet.getMethod("getPos").invoke(data) as BlockPos

    fun entityId(data: Any) = packet.getMethod("getEntityId").invoke(data) as Int

    fun tag(data: Any): CompoundTag {
        val compound = packet.getMethod("getCompound").invoke(data)
        val convert = converter.methods.first { it.name == "toVanillaCompound" && it.parameterCount == 1 }
        return convert.invoke(null, compound) as CompoundTag
    }
}
