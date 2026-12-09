package com.xibihe.pinchdrop.pico.content

import android.graphics.Bitmap
import com.pico.spatial.core.ecs.BoundingBox
import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.ecs.ModelComponent
import com.pico.spatial.core.ecs.resource.BlendingMode
import com.pico.spatial.core.ecs.resource.MaterialCullingMode
import com.pico.spatial.core.ecs.resource.MeshIndexSizeType
import com.pico.spatial.core.ecs.resource.MeshResource
import com.pico.spatial.core.ecs.resource.MeshVertexAttribute
import com.pico.spatial.core.ecs.resource.MeshVertexAttributeType
import com.pico.spatial.core.ecs.resource.PrimitiveType
import com.pico.spatial.core.ecs.resource.RawMesh
import com.pico.spatial.core.ecs.resource.RawMeshBufferWriter
import com.pico.spatial.core.ecs.resource.RawMeshDescriptorBuilder
import com.pico.spatial.core.ecs.resource.RawMeshStreamAttribute
import com.pico.spatial.core.ecs.resource.RawMeshStreamLayout
import com.pico.spatial.core.ecs.resource.TextureResource
import com.pico.spatial.core.ecs.resource.UnlitMaterial
import com.pico.spatial.core.math.Color4
import com.pico.spatial.core.math.Quat
import com.pico.spatial.core.math.Vector3
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.exp
import kotlin.math.min
import kotlin.math.sqrt

private const val VERTEX_STRIDE = 24 // FLOAT3 pos (12) + FLOAT2 uv (8) + UBYTE4 rgba (4)
private const val SURFACE_GRID = 16
private const val SURFACE_VERTS = (SURFACE_GRID + 1) * (SURFACE_GRID + 1)
private const val SURFACE_INDICES = SURFACE_GRID * SURFACE_GRID * 6

/**
 * Renders the phone dark peel mask, high-density solid photo particles, and soft palm glow
 * particles in just 3 draw calls using dynamic [RawMesh] vertex buffers.
 */
internal class DynamicParticleRenderer(
    private val root: Entity,
    private val maxSolid: Int,
    private val maxGlow: Int,
) : AutoCloseable {
    private val solidTexture: TextureResource = createSolidDotTexture()
    private val glowTexture: TextureResource = createSoftGlowTexture()

    private val surfaceMaterial: UnlitMaterial = UnlitMaterial.create(BlendingMode.FADE).apply {
        setBaseColor(Color4(1f, 1f, 1f, 1f))
        setCullingMode(MaterialCullingMode.NONE)
        setDepthWrite(false)
        setApplyToneMapping(false)
    }
    private val solidMaterial: UnlitMaterial = UnlitMaterial.create(BlendingMode.FADE).apply {
        setBaseColor(Color4(1f, 1f, 1f, 1f))
        setBaseColorTexture(solidTexture)
        setCullingMode(MaterialCullingMode.NONE)
        setDepthWrite(false)
        setApplyToneMapping(false)
    }
    private val glowMaterial: UnlitMaterial = UnlitMaterial.create(BlendingMode.ADD).apply {
        setBaseColor(Color4(1f, 1f, 1f, 1f))
        setBaseColorTexture(glowTexture)
        setCullingMode(MaterialCullingMode.NONE)
        setDepthWrite(false)
        setApplyToneMapping(false)
    }

    private val surfaceMesh: MeshResource = createDynamicGridMesh("pinchdrop-surface")
    private val solidMesh: MeshResource = createDynamicQuadMesh("pinchdrop-solid", maxSolid)
    private val glowMesh: MeshResource = createDynamicQuadMesh("pinchdrop-glow", maxGlow)

    // Attach in back-to-front order: surface mask first, solid photo dots second, additive glow last.
    private val surfaceEntity: Entity = Entity().apply {
        components.set(ModelComponent(surfaceMesh, surfaceMaterial))
        enabled = false
        root.addChild(this)
    }
    private val solidEntity: Entity = Entity().apply {
        components.set(ModelComponent(solidMesh, solidMaterial))
        enabled = false
        root.addChild(this)
    }
    private val glowEntity: Entity = Entity().apply {
        components.set(ModelComponent(glowMesh, glowMaterial))
        enabled = false
        root.addChild(this)
    }

    // Each upload describes all indexed quads, including the unused (degenerate) tail.
    private val solidVertices = IntArray(maxSolid * 24)
    private val glowVertices = IntArray(maxGlow * 24)

    fun hide() {
        for (entity in listOf(surfaceEntity, solidEntity, glowEntity)) {
            if (entity.enabled) entity.enabled = false
        }
    }

    fun render(frame: ParticleFrame, headRotation: Quat) {
        // Compute world -> root local affine transform once per frame (zero allocations inside loops).
        val o = root.convertPositionFrom(Vector3(0f, 0f, 0f), null)
        val bx = root.convertPositionFrom(Vector3(1f, 0f, 0f), null) - o
        val by = root.convertPositionFrom(Vector3(0f, 1f, 0f), null) - o
        val bz = root.convertPositionFrom(Vector3(0f, 0f, 1f), null) - o

        val localHeadRot = root.convertRotationFrom(headRotation, null)
        val billRight = localHeadRot.rotateVector(Vector3(1f, 0f, 0f))
        val billUp = localHeadRot.rotateVector(Vector3(0f, 1f, 0f))

        renderSurface(frame.surface, o, bx, by, bz)
        renderBillboards(
            mesh = solidMesh,
            entity = solidEntity,
            count = frame.solidCount,
            vertices = solidVertices,
            xs = frame.solidX,
            ys = frame.solidY,
            zs = frame.solidZ,
            radii = frame.solidRadius,
            rgbas = frame.solidRgba,
            o = o, bx = bx, by = by, bz = bz,
            billRight = billRight, billUp = billUp,
        )

        renderBillboards(
            mesh = glowMesh,
            entity = glowEntity,
            count = frame.glowCount,
            vertices = glowVertices,
            xs = frame.glowX,
            ys = frame.glowY,
            zs = frame.glowZ,
            radii = frame.glowRadius,
            rgbas = frame.glowRgba,
            o = o, bx = bx, by = by, bz = bz,
            billRight = billRight, billUp = billUp,
        )
    }

    private fun renderSurface(
        surface: PhotoSurfaceState?,
        o: Vector3,
        bx: Vector3,
        by: Vector3,
        bz: Vector3,
    ) {
        if (surface == null) {
            if (surfaceEntity.enabled) surfaceEntity.enabled = false
            return
        }
        val pose = surface.pose
        val peelPhase = surface.peelPhase
        val baseFade = surface.settle * surface.visibility

        surfaceMesh.updateRawMeshVertexBuffer(0, RawMeshBufferWriter { buffer ->
            buffer.order(ByteOrder.nativeOrder())
            buffer.clear()
            for (iy in 0..SURFACE_GRID) {
                val v = iy.toFloat() / SURFACE_GRID
                for (ix in 0..SURFACE_GRID) {
                    val u = ix.toFloat() / SURFACE_GRID
                    val wp = pose.pointAt(u, v, PhotoChoreography.SURFACE_LIFT)
                    val lx = o.x + bx.x * wp.x + by.x * wp.y + bz.x * wp.z
                    val ly = o.y + bx.y * wp.x + by.y * wp.y + bz.y * wp.z
                    val lz = o.z + bx.z * wp.x + by.z * wp.y + bz.z * wp.z

                    val wave = photoPeelProgress(u, v)
                    val leftScreen = smoothRange(-0.035f, 0.095f, peelPhase - wave)
                    val margin = min(min(u, 1f - u), min(v, 1f - v))
                    val edge = smoothRange(0f, 0.065f, margin)
                    val alpha = ((0.48f + 0.50f * leftScreen) * edge * baseFade).coerceIn(0f, 1f)
                    val ai = (alpha * 255f + 0.5f).toInt().coerceIn(0, 255)
                    // Deep dark screen mask matching Glow.metal surfaceFragment (0.004, 0.004, 0.0045).
                    val rgba = 2 or (2 shl 8) or (3 shl 16) or (ai shl 24)

                    buffer.putFloat(lx)
                    buffer.putFloat(ly)
                    buffer.putFloat(lz)
                    buffer.putFloat(u)
                    buffer.putFloat(v)
                    buffer.putInt(rgba)
                }
            }
            true
        })
        if (!surfaceEntity.enabled) surfaceEntity.enabled = true
    }

    private fun renderBillboards(
        mesh: MeshResource,
        entity: Entity,
        count: Int,
        vertices: IntArray,
        xs: FloatArray,
        ys: FloatArray,
        zs: FloatArray,
        radii: FloatArray,
        rgbas: IntArray,
        o: Vector3,
        bx: Vector3,
        by: Vector3,
        bz: Vector3,
        billRight: Vector3,
        billUp: Vector3,
    ) {
        if (count == 0) {
            if (entity.enabled) entity.enabled = false
            return
        }
        val brx = billRight.x
        val bry = billRight.y
        val brz = billRight.z
        val bux = billUp.x
        val buy = billUp.y
        val buz = billUp.z

        var offset = 0
        for (i in 0 until count) {
            val wx = xs[i]
            val wy = ys[i]
            val wz = zs[i]
            val cx = o.x + bx.x * wx + by.x * wy + bz.x * wz
            val cy = o.y + bx.y * wx + by.y * wy + bz.y * wz
            val cz = o.z + bx.z * wx + by.z * wy + bz.z * wz
            val r = radii[i]
            val rx = brx * r
            val ry = bry * r
            val rz = brz * r
            val ux = bux * r
            val uy = buy * r
            val uz = buz * r
            val rgba = rgbas[i]

            offset = putVertex(vertices, offset, cx - rx - ux, cy - ry - uy, cz - rz - uz, 0f, 1f, rgba)
            offset = putVertex(vertices, offset, cx + rx - ux, cy + ry - uy, cz + rz - uz, 1f, 1f, rgba)
            offset = putVertex(vertices, offset, cx + rx + ux, cy + ry + uy, cz + rz + uz, 1f, 0f, rgba)
            offset = putVertex(vertices, offset, cx - rx + ux, cy - ry + uy, cz - rz + uz, 0f, 0f, rgba)
        }
        vertices.fill(0, offset)
        mesh.updateRawMeshVertexBuffer(0, RawMeshBufferWriter { buffer ->
            buffer.clear()
            buffer.order(ByteOrder.nativeOrder()).asIntBuffer().put(vertices)
            true
        })
        if (!entity.enabled) entity.enabled = true
    }

    private fun putVertex(data: IntArray, offset: Int, x: Float, y: Float, z: Float, u: Float, v: Float, rgba: Int): Int {
        data[offset] = x.toRawBits()
        data[offset + 1] = y.toRawBits()
        data[offset + 2] = z.toRawBits()
        data[offset + 3] = u.toRawBits()
        data[offset + 4] = v.toRawBits()
        data[offset + 5] = rgba
        return offset + 6
    }

    override fun close() {
        listOf(surfaceEntity, solidEntity, glowEntity).forEach { entity ->
            root.removeChild(entity)
            entity.destroy()
        }
        surfaceMesh.close()
        solidMesh.close()
        glowMesh.close()
        surfaceMaterial.close()
        solidMaterial.close()
        glowMaterial.close()
        solidTexture.close()
        glowTexture.close()
    }

    companion object {
        private fun createDynamicGridMesh(name: String): MeshResource {
            val descriptor = RawMeshDescriptorBuilder().use { builder ->
                builder
                    .streamLayout(RawMeshStreamLayout(0, 0, VERTEX_STRIDE))
                    .streamAttribute(RawMeshStreamAttribute(MeshVertexAttribute.POSITION, MeshVertexAttributeType.FLOAT3, false, 0, 0))
                    .streamAttribute(RawMeshStreamAttribute(MeshVertexAttribute.UV0, MeshVertexAttributeType.FLOAT2, false, 12, 0))
                    .streamAttribute(RawMeshStreamAttribute(MeshVertexAttribute.COLOR, MeshVertexAttributeType.UBYTE4, true, 20, 0))
                    .vertexCount(SURFACE_VERTS)
                    .indexCount(SURFACE_INDICES)
                    .indexType(MeshIndexSizeType.UNSIGNED_SHORT)
                    .isDynamic(true)
                    .boundingBox(BoundingBox(Vector3(0f, 0f, 0f), Vector3(400f, 400f, 400f)))
                    .addSubMesh(0, SURFACE_INDICES, 0, "main", PrimitiveType.TRIANGLES)
                    .build()
            }
            return descriptor.use { desc ->
                RawMesh.create(desc).use { raw ->
                    raw.populateVertexBuffer(0, RawMeshBufferWriter { buffer ->
                        zeroFill(buffer, SURFACE_VERTS * VERTEX_STRIDE)
                        true
                    })
                    raw.populateIndicesBuffer(RawMeshBufferWriter { buffer ->
                        buffer.order(ByteOrder.nativeOrder())
                        buffer.clear()
                        val stride = SURFACE_GRID + 1
                        for (iy in 0 until SURFACE_GRID) {
                            for (ix in 0 until SURFACE_GRID) {
                                val a = iy * stride + ix
                                val b = a + 1
                                val c = a + stride
                                val d = c + 1
                                buffer.putShort(a.toShort())
                                buffer.putShort(b.toShort())
                                buffer.putShort(d.toShort())
                                buffer.putShort(a.toShort())
                                buffer.putShort(d.toShort())
                                buffer.putShort(c.toShort())
                            }
                        }
                        true
                    })
                    MeshResource.createWithRawMesh(raw, name)
                }
            }
        }

        private fun createDynamicQuadMesh(name: String, maxQuads: Int): MeshResource {
            val vertexCount = maxQuads * 4
            val indexCount = maxQuads * 6
            val descriptor = RawMeshDescriptorBuilder().use { builder ->
                builder
                    .streamLayout(RawMeshStreamLayout(0, 0, VERTEX_STRIDE))
                    .streamAttribute(RawMeshStreamAttribute(MeshVertexAttribute.POSITION, MeshVertexAttributeType.FLOAT3, false, 0, 0))
                    .streamAttribute(RawMeshStreamAttribute(MeshVertexAttribute.UV0, MeshVertexAttributeType.FLOAT2, false, 12, 0))
                    .streamAttribute(RawMeshStreamAttribute(MeshVertexAttribute.COLOR, MeshVertexAttributeType.UBYTE4, true, 20, 0))
                    .vertexCount(vertexCount)
                    .indexCount(indexCount)
                    .indexType(MeshIndexSizeType.UNSIGNED_SHORT)
                    .isDynamic(true)
                    .boundingBox(BoundingBox(Vector3(0f, 0f, 0f), Vector3(400f, 400f, 400f)))
                    .addSubMesh(0, indexCount, 0, "main", PrimitiveType.TRIANGLES)
                    .build()
            }
            return descriptor.use { desc ->
                RawMesh.create(desc).use { raw ->
                    raw.populateVertexBuffer(0, RawMeshBufferWriter { buffer ->
                        zeroFill(buffer, vertexCount * VERTEX_STRIDE)
                        true
                    })
                    raw.populateIndicesBuffer(RawMeshBufferWriter { buffer ->
                        buffer.order(ByteOrder.nativeOrder())
                        buffer.clear()
                        for (q in 0 until maxQuads) {
                            val base = q * 4
                            buffer.putShort(base.toShort())
                            buffer.putShort((base + 1).toShort())
                            buffer.putShort((base + 2).toShort())
                            buffer.putShort(base.toShort())
                            buffer.putShort((base + 2).toShort())
                            buffer.putShort((base + 3).toShort())
                        }
                        true
                    })
                    MeshResource.createWithRawMesh(raw, name)
                }
            }
        }

        private fun zeroFill(buffer: ByteBuffer, byteCount: Int) {
            buffer.order(ByteOrder.nativeOrder())
            buffer.clear()
            val zeros = ByteArray(min(byteCount, 4096))
            var remaining = byteCount
            while (remaining > 0) {
                val chunk = min(remaining, zeros.size)
                buffer.put(zeros, 0, chunk)
                remaining -= chunk
            }
        }

        /**
         * Solid crisp circular grain matching Glow.metal's photo-fidelity kernel:
         * crisp AA edge around r = 0.79 and subtle 20% border falloff.
         */
        private fun createSolidDotTexture(): TextureResource {
            val size = 64
            val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            try {
                for (y in 0 until size) {
                    val ny = (y + 0.5f) / size * 2f - 1f
                    for (x in 0 until size) {
                        val nx = (x + 0.5f) / size * 2f - 1f
                        val r = sqrt(nx * nx + ny * ny)
                        val cover = 1f - smoothRange(0.71f, 0.87f, r)
                        val border = smoothRange(0.48f, 0.83f, r)
                        val shade = (1f - 0.18f * border).coerceIn(0f, 1f)
                        val c = (shade * 255f + 0.5f).toInt().coerceIn(0, 255)
                        val a = (cover * 255f + 0.5f).toInt().coerceIn(0, 255)
                        bitmap.setPixel(x, y, (a shl 24) or (c shl 16) or (c shl 8) or c)
                    }
                }
                return TextureResource.create(bitmap)
            } finally {
                bitmap.recycle()
            }
        }

        /**
         * Soft radial energy kernel matching Glow.metal's palm-reception & release mist.
         */
        private fun createSoftGlowTexture(): TextureResource {
            val size = 64
            val bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            try {
                for (y in 0 until size) {
                    val ny = (y + 0.5f) / size * 2f - 1f
                    for (x in 0 until size) {
                        val nx = (x + 0.5f) / size * 2f - 1f
                        val r2 = nx * nx + ny * ny
                        val edgeFade = 1f - smoothRange(0.72f, 1.0f, sqrt(r2))
                        val core = exp(-2.4f * r2)
                        val mist = exp(-0.85f * r2) * 0.25f
                        val intensity = min(1f, (core + mist) * edgeFade)
                        val c = (intensity * 255f + 0.5f).toInt().coerceIn(0, 255)
                        bitmap.setPixel(x, y, (c shl 24) or (c shl 16) or (c shl 8) or c)
                    }
                }
                return TextureResource.create(bitmap)
            } finally {
                bitmap.recycle()
            }
        }
    }
}
