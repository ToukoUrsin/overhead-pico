package fi.toukoursin.overhead.scene

import com.pico.spatial.core.ecs.resource.MeshIndexSizeType
import com.pico.spatial.core.ecs.resource.MeshResource
import com.pico.spatial.core.ecs.resource.MeshVertexAttribute
import com.pico.spatial.core.ecs.resource.MeshVertexAttributeType
import com.pico.spatial.core.ecs.resource.PrimitiveType
import com.pico.spatial.core.ecs.resource.RawMesh
import com.pico.spatial.core.ecs.resource.RawMeshDescriptorBuilder
import com.pico.spatial.core.ecs.resource.RawMeshStreamAttribute
import com.pico.spatial.core.ecs.resource.RawMeshStreamLayout
import com.pico.spatial.core.ecs.BoundingBox
import com.pico.spatial.core.math.Vector3
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * Meshes built in code. Scene axes: +Y is Earth's north pole, ECEF/TEME (x, y, z) maps to (x, z, -y),
 * one unit is one Earth radius (the globe entity carries the metric scale).
 */
object Meshes {

    /** Opaque white per-vertex colour (slot 1); the material's base colour then tints it. Without a colour
     *  stream some renderers read undefined vertex colours. */
    private fun whiteColors(raw: RawMesh, n: Int) {
        raw.populateVertexBuffer(1) { buf -> for (k in 0 until n) buf.putInt(k * 4, -1); true }
    }

    /** UV sphere with equirectangular texture coordinates (u = 0 at 180 W). The renderer's v axis runs from the bottom
     *  of the bitmap, so v = 1 at the north pole puts the top row of the map (north) at the top of the globe. */
    fun globe(name: String, radius: Float = 1f, stacks: Int = 64, slices: Int = 128): MeshResource {
        val vCount = (stacks + 1) * (slices + 1)
        val iCount = stacks * slices * 6
        val stride = 5 * 4
        val desc = RawMeshDescriptorBuilder().use { b ->
            b.streamLayout(RawMeshStreamLayout(bufferSlot = 0, baseOffset = 0, stride = stride))
                .streamAttribute(RawMeshStreamAttribute(MeshVertexAttribute.POSITION, MeshVertexAttributeType.FLOAT3, false, 0, 0))
                .streamLayout(RawMeshStreamLayout(bufferSlot = 1, baseOffset = 0, stride = 4))
                .streamAttribute(RawMeshStreamAttribute(MeshVertexAttribute.COLOR, MeshVertexAttributeType.UBYTE4, true, 0, 1))
                .streamAttribute(RawMeshStreamAttribute(MeshVertexAttribute.UV0, MeshVertexAttributeType.FLOAT2, false, 12, 0))
                .vertexCount(vCount).indexCount(iCount).indexType(MeshIndexSizeType.UNSIGNED_INT)
                .boundingBox(BoundingBox(Vector3(0f, 0f, 0f), Vector3(radius, radius, radius)))
                .addSubMesh(0, iCount, 0, name, PrimitiveType.TRIANGLES)
                .build()
        }
        val raw = desc.use { RawMesh.create(it) }
            whiteColors(raw, vCount)
        raw.populateVertexBuffer(0) { buf ->
            buf.order(ByteOrder.nativeOrder())
            var o = 0
            for (i in 0..stacks) {
                val lat = PI / 2 - PI * i / stacks
                for (j in 0..slices) {
                    val lon = -PI + 2 * PI * j / slices
                    val x = cos(lat) * cos(lon); val y = cos(lat) * sin(lon); val z = sin(lat)
                    buf.putFloat(o, (x * radius).toFloat()); buf.putFloat(o + 4, (z * radius).toFloat()); buf.putFloat(o + 8, (-y * radius).toFloat())
                    buf.putFloat(o + 12, j.toFloat() / slices); buf.putFloat(o + 16, 1f - i.toFloat() / stacks)
                    o += stride
                }
            }
            true
        }
        raw.populateIndicesBuffer { buf ->
            buf.order(ByteOrder.nativeOrder())
            var o = 0
            for (i in 0 until stacks) for (j in 0 until slices) {
                val a = i * (slices + 1) + j; val b = a + slices + 1
                for (v in intArrayOf(a, b, a + 1, a + 1, b, b + 1)) { buf.putInt(o, v); o += 4 }
            }
            true
        }
        return raw.use { MeshResource.createWithRawMesh(it, name) }
    }

    /**
     * A dynamic cloud of small octahedra, one per satellite. Positions are rewritten each tick with
     * [DynamicCloud.update].
     */
    class DynamicCloud(val name: String, val capacity: Int, val size: Float) {
        val mesh: MeshResource
        private val verts = FloatArray(capacity * 6 * 3)

        init {
            val vCount = capacity * 6
            val iCount = capacity * 24
            val desc = RawMeshDescriptorBuilder().use { b ->
                b.streamLayout(RawMeshStreamLayout(bufferSlot = 0, baseOffset = 0, stride = 12))
                    .streamAttribute(RawMeshStreamAttribute(MeshVertexAttribute.POSITION, MeshVertexAttributeType.FLOAT3, false, 0, 0))
                .streamLayout(RawMeshStreamLayout(bufferSlot = 1, baseOffset = 0, stride = 4))
                .streamAttribute(RawMeshStreamAttribute(MeshVertexAttribute.COLOR, MeshVertexAttributeType.UBYTE4, true, 0, 1))
                    .vertexCount(vCount).indexCount(iCount).indexType(MeshIndexSizeType.UNSIGNED_INT)
                    .isDynamic(true)
                    .boundingBox(BoundingBox(Vector3(0f, 0f, 0f), Vector3(12f, 12f, 12f)))
                    .addSubMesh(0, iCount, 0, name, PrimitiveType.TRIANGLES)
                    .build()
            }
            val raw = desc.use { RawMesh.create(it) }
            whiteColors(raw, vCount)
            raw.populateVertexBuffer(0) { buf -> buf.order(ByteOrder.nativeOrder()); for (k in 0 until vCount * 3) buf.putFloat(k * 4, 0f); true }
            val faces = intArrayOf(0, 2, 4, 2, 1, 4, 1, 3, 4, 3, 0, 4, 2, 0, 5, 1, 2, 5, 3, 1, 5, 0, 3, 5)
            raw.populateIndicesBuffer { buf ->
                buf.order(ByteOrder.nativeOrder())
                var o = 0
                for (s in 0 until capacity) for (f in faces) { buf.putInt(o, s * 6 + f); o += 4 }
                true
            }
            mesh = raw.use { MeshResource.createWithRawMesh(it, name) }
        }

        /** [pos] holds x,y,z per satellite in scene units; [count] satellites are drawn, the rest collapse to the origin. */
        /** Multiplies [size]; the globe draws bigger dots when it is filtered down to a few satellites. */
        var scale = 1f

        fun update(pos: FloatArray, count: Int) {
            val s = size * scale
            var o = 0
            for (i in 0 until capacity) {
                if (i < count) {
                    val x = pos[i * 3]; val y = pos[i * 3 + 1]; val z = pos[i * 3 + 2]
                    verts[o++] = x + s; verts[o++] = y; verts[o++] = z
                    verts[o++] = x - s; verts[o++] = y; verts[o++] = z
                    verts[o++] = x; verts[o++] = y + s; verts[o++] = z
                    verts[o++] = x; verts[o++] = y - s; verts[o++] = z
                    verts[o++] = x; verts[o++] = y; verts[o++] = z + s
                    verts[o++] = x; verts[o++] = y; verts[o++] = z - s
                } else {
                    for (k in 0 until 18) verts[o++] = 0f
                }
            }
            mesh.updateRawMeshVertexBuffer(0) { buf ->
                buf.order(ByteOrder.nativeOrder())
                buf.asFloatBuffer().put(verts, 0, capacity * 18)
                true
            }
        }
    }

    /** A ribbon (flat band) along a polyline; [side] gives the offset direction per point. Dynamic. */
    class Ribbon(val name: String, val maxPoints: Int) {
        val mesh: MeshResource
        private val verts = FloatArray(maxPoints * 2 * 3)

        init {
            val vCount = maxPoints * 2
            val iCount = (maxPoints - 1) * 6
            val desc = RawMeshDescriptorBuilder().use { b ->
                b.streamLayout(RawMeshStreamLayout(bufferSlot = 0, baseOffset = 0, stride = 12))
                    .streamAttribute(RawMeshStreamAttribute(MeshVertexAttribute.POSITION, MeshVertexAttributeType.FLOAT3, false, 0, 0))
                .streamLayout(RawMeshStreamLayout(bufferSlot = 1, baseOffset = 0, stride = 4))
                .streamAttribute(RawMeshStreamAttribute(MeshVertexAttribute.COLOR, MeshVertexAttributeType.UBYTE4, true, 0, 1))
                    .vertexCount(vCount).indexCount(iCount).indexType(MeshIndexSizeType.UNSIGNED_INT)
                    .isDynamic(true)
                    .boundingBox(BoundingBox(Vector3(0f, 0f, 0f), Vector3(12f, 12f, 12f)))
                    .addSubMesh(0, iCount, 0, name, PrimitiveType.TRIANGLES)
                    .build()
            }
            val raw = desc.use { RawMesh.create(it) }
            whiteColors(raw, vCount)
            raw.populateVertexBuffer(0) { buf -> buf.order(ByteOrder.nativeOrder()); for (k in 0 until vCount * 3) buf.putFloat(k * 4, 0f); true }
            raw.populateIndicesBuffer { buf ->
                buf.order(ByteOrder.nativeOrder())
                var o = 0
                for (i in 0 until maxPoints - 1) {
                    val a = i * 2
                    for (v in intArrayOf(a, a + 1, a + 2, a + 1, a + 3, a + 2)) { buf.putInt(o, v); o += 4 }
                }
                true
            }
            mesh = raw.use { MeshResource.createWithRawMesh(it, name) }
        }

        /** [pts] and [side] are x,y,z triples; width is applied as +-side*halfWidth. Unused points collapse onto the last one. */
        fun update(pts: FloatArray, side: FloatArray, n: Int, halfWidth: Float) {
            var o = 0
            for (i in 0 until maxPoints) {
                val k = minOf(i, maxOf(n - 1, 0)) * 3
                for (sgn in intArrayOf(1, -1)) {
                    verts[o++] = pts[k] + sgn * side[k] * halfWidth
                    verts[o++] = pts[k + 1] + sgn * side[k + 1] * halfWidth
                    verts[o++] = pts[k + 2] + sgn * side[k + 2] * halfWidth
                }
            }
            mesh.updateRawMeshVertexBuffer(0) { buf ->
                buf.order(ByteOrder.nativeOrder())
                buf.asFloatBuffer().put(verts, 0, maxPoints * 6)
                true
            }
        }
    }

    /** A dynamic polyline drawn as GPU lines. */
    class LineStrip(val name: String, val maxPoints: Int, loop: Boolean = false) {
        val mesh: MeshResource
        private val verts = FloatArray(maxPoints * 3)

        init {
            val segs = if (loop) maxPoints else maxPoints - 1
            val iCount = segs * 2
            val desc = RawMeshDescriptorBuilder().use { b ->
                b.streamLayout(RawMeshStreamLayout(bufferSlot = 0, baseOffset = 0, stride = 12))
                    .streamAttribute(RawMeshStreamAttribute(MeshVertexAttribute.POSITION, MeshVertexAttributeType.FLOAT3, false, 0, 0))
                .streamLayout(RawMeshStreamLayout(bufferSlot = 1, baseOffset = 0, stride = 4))
                .streamAttribute(RawMeshStreamAttribute(MeshVertexAttribute.COLOR, MeshVertexAttributeType.UBYTE4, true, 0, 1))
                    .vertexCount(maxPoints).indexCount(iCount).indexType(MeshIndexSizeType.UNSIGNED_INT)
                    .isDynamic(true)
                    .boundingBox(BoundingBox(Vector3(0f, 0f, 0f), Vector3(12f, 12f, 12f)))
                    .addSubMesh(0, iCount, 0, name, PrimitiveType.LINES)
                    .build()
            }
            val raw = desc.use { RawMesh.create(it) }
            whiteColors(raw, maxPoints)
            raw.populateVertexBuffer(0) { buf -> buf.order(ByteOrder.nativeOrder()); for (k in 0 until maxPoints * 3) buf.putFloat(k * 4, 0f); true }
            raw.populateIndicesBuffer { buf ->
                buf.order(ByteOrder.nativeOrder())
                var o = 0
                for (i in 0 until segs) { buf.putInt(o, i); buf.putInt(o + 4, (i + 1) % maxPoints); o += 8 }
                true
            }
            mesh = raw.use { MeshResource.createWithRawMesh(it, name) }
        }

        fun update(pts: FloatArray, n: Int) {
            for (i in 0 until maxPoints) {
                val k = minOf(i, maxOf(n - 1, 0)) * 3
                verts[i * 3] = pts[k]; verts[i * 3 + 1] = pts[k + 1]; verts[i * 3 + 2] = pts[k + 2]
            }
            mesh.updateRawMeshVertexBuffer(0) { buf ->
                buf.order(ByteOrder.nativeOrder())
                buf.asFloatBuffer().put(verts, 0, maxPoints * 3)
                true
            }
        }
    }
/** A static flat polygon mesh from x,y,z triples and a triangle index list. */
    fun polygon(name: String, pts: FloatArray, idx: IntArray): MeshResource {
        val vCount = pts.size / 3
        val iCount = idx.size
        var mx = 0f
        for (v in pts) mx = maxOf(mx, kotlin.math.abs(v))
        val desc = RawMeshDescriptorBuilder().use { b ->
            b.streamLayout(RawMeshStreamLayout(bufferSlot = 0, baseOffset = 0, stride = 12))
                .streamAttribute(RawMeshStreamAttribute(MeshVertexAttribute.POSITION, MeshVertexAttributeType.FLOAT3, false, 0, 0))
                .streamLayout(RawMeshStreamLayout(bufferSlot = 1, baseOffset = 0, stride = 4))
                .streamAttribute(RawMeshStreamAttribute(MeshVertexAttribute.COLOR, MeshVertexAttributeType.UBYTE4, true, 0, 1))
                .vertexCount(vCount).indexCount(iCount).indexType(MeshIndexSizeType.UNSIGNED_INT)
                .boundingBox(BoundingBox(Vector3(0f, 0f, 0f), Vector3(mx + 1f, mx + 1f, mx + 1f)))
                .addSubMesh(0, iCount, 0, name, PrimitiveType.TRIANGLES)
                .build()
        }
        val raw = desc.use { RawMesh.create(it) }
        whiteColors(raw, vCount)
        raw.populateVertexBuffer(0) { buf -> buf.order(ByteOrder.nativeOrder()); for (k in pts.indices) buf.putFloat(k * 4, pts[k]); true }
        raw.populateIndicesBuffer { buf -> buf.order(ByteOrder.nativeOrder()); for (k in idx.indices) buf.putInt(k * 4, idx[k]); true }
        return raw.use { MeshResource.createWithRawMesh(it, name) }
    }

    /** Independent line segments drawn as thin quads that face the origin (the user's head). Dynamic. */
    class Segments(val name: String, val maxSegs: Int) {
        val mesh: MeshResource
        private val verts = FloatArray(maxSegs * 12)

        init {
            val vCount = maxSegs * 4
            val iCount = maxSegs * 6
            val desc = RawMeshDescriptorBuilder().use { b ->
                b.streamLayout(RawMeshStreamLayout(bufferSlot = 0, baseOffset = 0, stride = 12))
                    .streamAttribute(RawMeshStreamAttribute(MeshVertexAttribute.POSITION, MeshVertexAttributeType.FLOAT3, false, 0, 0))
                    .streamLayout(RawMeshStreamLayout(bufferSlot = 1, baseOffset = 0, stride = 4))
                    .streamAttribute(RawMeshStreamAttribute(MeshVertexAttribute.COLOR, MeshVertexAttributeType.UBYTE4, true, 0, 1))
                    .vertexCount(vCount).indexCount(iCount).indexType(MeshIndexSizeType.UNSIGNED_INT)
                    .isDynamic(true)
                    .boundingBox(BoundingBox(Vector3(0f, 0f, 0f), Vector3(12f, 12f, 12f)))
                    .addSubMesh(0, iCount, 0, name, PrimitiveType.TRIANGLES)
                    .build()
            }
            val raw = desc.use { RawMesh.create(it) }
            whiteColors(raw, vCount)
            raw.populateVertexBuffer(0) { buf -> buf.order(ByteOrder.nativeOrder()); for (k in 0 until vCount * 3) buf.putFloat(k * 4, 0f); true }
            raw.populateIndicesBuffer { buf ->
                buf.order(ByteOrder.nativeOrder())
                var o = 0
                for (s in 0 until maxSegs) { val a = s * 4; for (v in intArrayOf(a, a + 1, a + 2, a + 1, a + 3, a + 2)) { buf.putInt(o, v); o += 4 } }
                true
            }
            mesh = raw.use { MeshResource.createWithRawMesh(it, name) }
        }

        /** [pts] holds 6 floats per segment; segments past [n] collapse to the origin. */
        fun update(pts: FloatArray, n: Int, halfWidth: Float) {
            val m = minOf(n, maxSegs)
            java.util.Arrays.fill(verts, 0f)
            for (s in 0 until m) {
                val k = s * 6
                val ax = pts[k]; val ay = pts[k + 1]; val az = pts[k + 2]; val bx = pts[k + 3]; val by = pts[k + 4]; val bz = pts[k + 5]
                val dx = bx - ax; val dy = by - ay; val dz = bz - az
                val mx = (ax + bx) / 2; val my = (ay + by) / 2; val mz = (az + bz) / 2
                var sx = my * dz - mz * dy; var sy = mz * dx - mx * dz; var sz = mx * dy - my * dx
                val l = kotlin.math.sqrt(sx * sx + sy * sy + sz * sz).coerceAtLeast(1e-6f)
                sx = sx / l * halfWidth; sy = sy / l * halfWidth; sz = sz / l * halfWidth
                val o = s * 12
                verts[o] = ax + sx; verts[o + 1] = ay + sy; verts[o + 2] = az + sz
                verts[o + 3] = ax - sx; verts[o + 4] = ay - sy; verts[o + 5] = az - sz
                verts[o + 6] = bx + sx; verts[o + 7] = by + sy; verts[o + 8] = bz + sz
                verts[o + 9] = bx - sx; verts[o + 10] = by - sy; verts[o + 11] = bz - sz
            }
            mesh.updateRawMeshVertexBuffer(0) { buf ->
                buf.order(ByteOrder.nativeOrder())
                buf.asFloatBuffer().put(verts, 0, maxSegs * 12)
                true
            }
        }
    }
}
