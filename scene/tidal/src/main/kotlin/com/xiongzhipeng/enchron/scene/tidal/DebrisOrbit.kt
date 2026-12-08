package com.xiongzhipeng.enchron.scene.tidal

import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.ecs.TransformComponent
import com.pico.spatial.core.math.Quat
import com.pico.spatial.core.math.Vector3
import kotlin.math.PI
import kotlin.math.floor
import kotlin.math.sqrt

enum class DebrisGroup(val regionName: String, val baseRateDegreesPerSecond: Double) {
    NEAR("Debris_Near", 0.070),
    MID("Debris_Mid", 0.045),
    FAR("Debris_Far", 0.025);

    val axis: Vector3
        get() = when (this) {
            NEAR -> Vector3(0f, 1f, 0f)
            MID -> Vector3(0f, 0.7071068f, 0.7071068f)
            FAR -> Vector3(0f, 0f, 1f)
        }

    val normalizedAxis: Vector3
        get() {
            val axis = axis
            val length = sqrt(axis.x * axis.x + axis.y * axis.y + axis.z * axis.z)
            return if (length > 1e-6f) Vector3(axis.x / length, axis.y / length, axis.z / length) else axis
        }

    fun multiplier(classIndex: Int): Double =
        1.0 + DebrisOrbit.SPREAD *
            (2.0 * classIndex.toDouble() / (DebrisOrbit.CLASS_COUNT - 1).toDouble() - 1.0)

    fun degreesAt(classIndex: Int, seconds: Double): Double =
        (multiplier(classIndex) * baseRateDegreesPerSecond * seconds) % 360.0

    fun radiansAt(classIndex: Int, seconds: Double): Float =
        (degreesAt(classIndex, seconds) * PI / 180.0).toFloat()

    fun quaternionAt(classIndex: Int, seconds: Double): Quat =
        Quat(normalizedAxis, radiansAt(classIndex, seconds))

    companion object {
        fun fromRegionName(name: String): DebrisGroup? =
            entries.firstOrNull { it.regionName == name }

        fun isMember(name: String): Boolean =
            name.startsWith("SM_Debris_") && !name.endsWith("_Mesh")
    }
}

object DebrisClass {
    const val FNV_OFFSET_BASIS: UInt = 0x811C9DC5u
    const val FNV_PRIME: UInt = 0x01000193u

    fun hash(name: String): UInt {
        var value = FNV_OFFSET_BASIS
        for (byte in name.encodeToByteArray()) {
            value = value xor (byte.toUByte().toUInt())
            value *= FNV_PRIME
        }
        return value
    }

    fun indices(names: List<String>): List<Int> {
        val hashes = names.map { hash(it) }
        val ranked = names.indices.sortedWith { left, right ->
            val hashOrder = hashes[left].compareTo(hashes[right])
            if (hashOrder != 0) hashOrder else names[left].compareTo(names[right])
        }
        val result = IntArray(names.size)
        ranked.forEachIndexed { rank, index ->
            result[index] = rank % DebrisOrbit.CLASS_COUNT
        }
        return result.toList()
    }
}

data class DebrisMember(val entity: Entity?, val name: String, val group: DebrisGroup, val classIndex: Int)

class DebrisClock(
    private val clockNanos: () -> Long = { System.nanoTime() },
    var timeScale: Double = 1.0
) {
    private val originNanos: Long = clockNanos()
    private var lastWriteNanos: Long = originNanos

    fun tick(): Double? = tick(clockNanos())

    fun tick(nowNanos: Long): Double? {
        if (nowNanos - lastWriteNanos < INTERVAL_NANOS) return null
        lastWriteNanos = nowNanos
        return ((nowNanos - originNanos).toDouble() / 1_000_000_000.0) * timeScale
    }

    companion object {
        const val INTERVAL_NANOS: Long = 100_000_000L
    }
}

class DebrisOrbit private constructor(
    val members: List<DebrisMember>,
    private val classRoots: Map<DebrisGroup, List<Entity>>
) {
    fun quaternions(seconds: Double): Map<DebrisGroup, List<Quat>> =
        DebrisGroup.entries.associateWith { group ->
            (0 until CLASS_COUNT).map { group.quaternionAt(it, seconds) }
        }

    fun write(seconds: Double) {
        val table = quaternions(seconds)
        for (group in DebrisGroup.entries) {
            val roots = classRoots[group] ?: continue
            val rotations = table[group] ?: continue
            roots.forEachIndexed { index, root ->
                val rotation = rotations.getOrNull(index) ?: return@forEachIndexed
                val transform = root.components.get(TransformComponent::class.java) ?: return@forEachIndexed
                runCatching { transform.setQuaternion(rotation) }
            }
        }
    }

    val classRootCount: Int
        get() = classRoots.values.sumOf { it.size }

    companion object {
        const val CLASS_COUNT = 8
        const val SPREAD = 0.05

        fun classRootName(group: DebrisGroup, index: Int): String =
            "TidalDebrisClass_${group.name.lowercase()}_$index"

        fun collectGroups(root: Entity): Map<DebrisGroup, List<Entity>> {
            val result = mutableMapOf<DebrisGroup, MutableList<Entity>>()
            fun visit(entity: Entity) {
                val name = runCatching { entity.getName() }.getOrNull().orEmpty()
                if (DebrisGroup.isMember(name)) {
                    regionOf(entity)?.let { group ->
                        result.getOrPut(group) { mutableListOf() }.add(entity)
                    }
                }
                for (child in runCatching { entity.getChildren() }.getOrNull().orEmpty()) {
                    visit(child)
                }
            }
            visit(root)
            return result
        }

        private fun regionOf(entity: Entity): DebrisGroup? {
            var node = runCatching { entity.getParent() }.getOrNull()
            var guard = 0
            while (node != null && guard < 512) {
                val name = runCatching { node.getName() }.getOrNull().orEmpty()
                DebrisGroup.fromRegionName(name)?.let { return it }
                node = runCatching { node.getParent() }.getOrNull()
                guard++
            }
            return null
        }

        fun make(groups: Map<DebrisGroup, List<Entity>>): DebrisOrbit {
            val members = mutableListOf<DebrisMember>()
            val roots = mutableMapOf<DebrisGroup, List<Entity>>()
            for (group in DebrisGroup.entries) {
                val entities = groups[group] ?: emptyList()
                val region = entities.firstOrNull()?.let { regionRootOf(it) }
                if (region == null) {
                    roots[group] = emptyList()
                    continue
                }
                val existing = runCatching { region.getChildren() }.getOrNull().orEmpty()
                val classRoots = (0 until CLASS_COUNT).map { index ->
                    val name = classRootName(group, index)
                    val reuse = existing.firstOrNull {
                        runCatching { it.getName() }.getOrNull() == name
                    }
                    val root = reuse ?: Entity().also { created ->
                        runCatching { created.setName(name) }
                        runCatching { region.addChild(created) }
                    }
                    root.components.get(TransformComponent::class.java)?.let { transform ->
                        runCatching {
                            transform.setPosition(Vector3(0f, 0f, 0f))
                            transform.setQuaternion(Quat(0f, 0f, 0f, 1f))
                            transform.setScaleVector(Vector3(1f, 1f, 1f))
                        }
                    }
                    root
                }
                val names = entities.map { runCatching { it.getName() }.getOrNull().orEmpty() }
                val indices = DebrisClass.indices(names)
                entities.forEachIndexed { position, entity ->
                    val classIndex = indices[position]
                    reparentPreservingWorldTransform(entity, classRoots[classIndex])
                    members.add(DebrisMember(entity, names[position], group, classIndex))
                }
                roots[group] = classRoots
            }
            return DebrisOrbit(members, roots)
        }

        private fun regionRootOf(entity: Entity): Entity? {
            var node = runCatching { entity.getParent() }.getOrNull()
            var guard = 0
            while (node != null && guard < 512) {
                val name = runCatching { node.getName() }.getOrNull().orEmpty()
                if (DebrisGroup.fromRegionName(name) != null) return node
                node = runCatching { node.getParent() }.getOrNull()
                guard++
            }
            return null
        }

        private fun reparentPreservingWorldTransform(entity: Entity, newParent: Entity) {
            val transform = entity.components.get(TransformComponent::class.java)
            if (transform == null) {
                runCatching { newParent.addChild(entity) }
                return
            }
            val worldPosition = runCatching { entity.convertPositionTo(transform.position, null) }.getOrNull()
            val worldRotation = runCatching { entity.convertRotationTo(transform.quaternion, null) }.getOrNull()
            val worldScale = transform.scaleVector
            val moved = runCatching { newParent.addChild(entity) }.getOrDefault(false)
            if (!moved) return
            runCatching {
                if (worldPosition != null) {
                    transform.setPosition(newParent.convertPositionFrom(worldPosition, null))
                }
                if (worldRotation != null) {
                    transform.setQuaternion(newParent.convertRotationFrom(worldRotation, null))
                }
                transform.setScaleVector(worldScale)
            }
        }

        internal fun safeFloor(value: Double): Double = floor(value)
    }
}
