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
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

object PanoramaMesh {
    private const val STRIDE_BYTES = 32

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
                        val spanRad = span * PI.toFloat() / 180f
                        val lonStart = -spanRad / 2f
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
                                val base = ((row * cols) + col) * STRIDE_BYTES
                                buffer.putFloat(base, x)
                                buffer.putFloat(base + 4, y)
                                buffer.putFloat(base + 8, z)
                                val inv = if (safeRadius > 0f) 1f / safeRadius else 0f
                                buffer.putFloat(base + 12, x * inv)
                                buffer.putFloat(base + 16, y * inv)
                                buffer.putFloat(base + 20, z * inv)
                                buffer.putFloat(base + 24, u)
                                buffer.putFloat(base + 28, 1f - rowFraction)
                            }
                        }
                        true
                    }
                )
                check(
                    rawMesh.populateIndicesBuffer { buffer ->
                        var index = 0
                        for (row in 0 until rings) {
                            for (col in 0 until segments) {
                                val topLeft = row * cols + col
                                val topRight = topLeft + 1
                                val bottomLeft = topLeft + cols
                                val bottomRight = bottomLeft + 1
                                buffer.putShort(index * 2, topLeft.toShort())
                                buffer.putShort(index * 2 + 2, bottomLeft.toShort())
                                buffer.putShort(index * 2 + 4, topRight.toShort())
                                buffer.putShort(index * 2 + 6, topRight.toShort())
                                buffer.putShort(index * 2 + 8, bottomLeft.toShort())
                                buffer.putShort(index * 2 + 10, bottomRight.toShort())
                                index += 6
                            }
                        }
                        true
                    }
                )
                MeshResource.createWithRawMesh(rawMesh, name)
            }
        }
    }
}
