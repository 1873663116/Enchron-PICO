package com.xiongzhipeng.enchron.playback

import com.pico.spatial.core.ecs.BoundingBox
import com.pico.spatial.core.ecs.resource.MeshIndexSizeType
import com.pico.spatial.core.ecs.resource.MeshResource
import com.pico.spatial.core.ecs.resource.MeshVertexAttribute
import com.pico.spatial.core.ecs.resource.MeshVertexAttributeType
import com.pico.spatial.core.ecs.resource.PrimitiveType
import com.pico.spatial.core.ecs.resource.RawMesh
import com.pico.spatial.core.ecs.resource.RawMeshDescriptorBuilder
import com.pico.spatial.core.ecs.resource.RawMeshStreamAttribute
import com.pico.spatial.core.ecs.resource.RawMeshStreamLayout
import com.pico.spatial.core.math.Vector3
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

object PanoramaMesh {
    private const val STRIDE_BYTES = 32

    private class CachedGeometry(
        val vertices: ByteArray,
        val indices: ByteArray
    )

    private val geometryCache = ConcurrentHashMap<String, CachedGeometry>()

    private fun resolveGeometry(
        safeRadius: Float,
        span: Float,
        segments: Int,
        rings: Int,
        vertexOrder: ByteOrder,
        indexOrder: ByteOrder
    ): CachedGeometry {
        val key = "${(safeRadius * 1000f).toInt()}:${(span * 100f).toInt()}:$segments:$rings:$vertexOrder:$indexOrder"
        geometryCache[key]?.let { return it }
        val cols = segments + 1
        val rows = rings + 1
        val vBuf = ByteBuffer.allocate(cols * rows * STRIDE_BYTES).order(vertexOrder)
        val spanRad = span * PI.toFloat() / 180f
        val lonStart = -spanRad / 2f
        val inv = if (safeRadius > 0f) 1f / safeRadius else 0f
        for (row in 0 until rows) {
            val rowFraction = row.toFloat() / rings.toFloat()
            val lat = (0.5f - rowFraction) * PI.toFloat()
            val cosLat = cos(lat)
            val sinLat = sin(lat)
            for (col in 0 until cols) {
                val u = col.toFloat() / segments.toFloat()
                val lon = lonStart + u * spanRad
                val x = safeRadius * cosLat * sin(lon)
                val y = safeRadius * sinLat
                val z = -safeRadius * cosLat * cos(lon)
                vBuf.putFloat(x)
                vBuf.putFloat(y)
                vBuf.putFloat(z)
                vBuf.putFloat(x * inv)
                vBuf.putFloat(y * inv)
                vBuf.putFloat(z * inv)
                vBuf.putFloat(u)
                vBuf.putFloat(1f - rowFraction)
            }
        }
        val iBuf = ByteBuffer.allocate(segments * rings * 6 * 2).order(indexOrder)
        for (row in 0 until rings) {
            for (col in 0 until segments) {
                val topLeft = row * cols + col
                val topRight = topLeft + 1
                val bottomLeft = topLeft + cols
                val bottomRight = bottomLeft + 1
                iBuf.putShort(topLeft.toShort())
                iBuf.putShort(bottomLeft.toShort())
                iBuf.putShort(topRight.toShort())
                iBuf.putShort(topRight.toShort())
                iBuf.putShort(bottomLeft.toShort())
                iBuf.putShort(bottomRight.toShort())
            }
        }
        val built = CachedGeometry(vBuf.array(), iBuf.array())
        geometryCache.putIfAbsent(key, built)
        return geometryCache[key] ?: built
    }

    fun create(
        radius: Float,
        horizontalSpanDegrees: Float,
        name: String,
        segments: Int = 96,
        rings: Int = 48
    ): MeshResource {
        val safeRadius = radius.coerceAtLeast(0.05f)
        val span = horizontalSpanDegrees.coerceIn(30f, 360f)
        val cols = segments + 1
        val rows = rings + 1
        val vertexCount = cols * rows
        val indexCount = segments * rings * 6

        val descriptor = RawMeshDescriptorBuilder().use { builder ->
            builder
                .streamLayout(RawMeshStreamLayout(bufferSlot = 0, stride = STRIDE_BYTES))
                .streamAttribute(
                    RawMeshStreamAttribute(
                        attribute = MeshVertexAttribute.POSITION,
                        valueType = MeshVertexAttributeType.FLOAT3
                    )
                )
                .streamAttribute(
                    RawMeshStreamAttribute(
                        attribute = MeshVertexAttribute.NORMAL,
                        valueType = MeshVertexAttributeType.FLOAT3,
                        recordByteOffset = 12
                    )
                )
                .streamAttribute(
                    RawMeshStreamAttribute(
                        attribute = MeshVertexAttribute.UV0,
                        valueType = MeshVertexAttributeType.FLOAT2,
                        recordByteOffset = 24
                    )
                )
                .vertexCount(vertexCount)
                .indexCount(indexCount)
                .indexType(MeshIndexSizeType.UNSIGNED_SHORT)
                .boundingBox(
                    BoundingBox(
                        center = Vector3(0f, 0f, 0f),
                        halfExtent = Vector3(safeRadius, safeRadius, safeRadius)
                    )
                )
                .addSubMesh(0, indexCount, 0, name, PrimitiveType.TRIANGLES)
                .build()
        }

        return descriptor.use { desc ->
            RawMesh.create(desc).use { rawMesh ->
                check(
                    rawMesh.populateVertexBuffer(0) { buffer ->
                        val geom = resolveGeometry(safeRadius, span, segments, rings, buffer.order(), buffer.order())
                        val dup = buffer.duplicate()
                        dup.position(0)
                        dup.put(geom.vertices)
                        true
                    }
                )
                check(
                    rawMesh.populateIndicesBuffer { buffer ->
                        val geom = resolveGeometry(safeRadius, span, segments, rings, buffer.order(), buffer.order())
                        val dup = buffer.duplicate()
                        dup.position(0)
                        dup.put(geom.indices)
                        true
                    }
                )
                MeshResource.createWithRawMesh(rawMesh, name)
            }
        }
    }
}
