package fi.toukoursin.overhead.scene

import android.util.Log
import com.pico.spatial.core.ecs.Entity
import com.pico.spatial.core.math.Quat
import com.pico.spatial.core.math.Vector3
import com.pico.spatial.sense.plane.PlaneAnchor
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.sqrt

/** One plane PICO scene understanding found in the room, in scene (root) coordinates. */
class RoomPlane(val label: String, val world: FloatArray, val tris: IntArray) {
    val n = world.size / 3
    val c = FloatArray(3)
    val normal = FloatArray(3)
    val u = FloatArray(3)
    val v = FloatArray(3)
    /** Polygon in the plane's own (u, v) coordinates. */
    val p2 = FloatArray(n * 2)
    var minA = 0f; var maxA = 0f; var minB = 0f; var maxB = 0f

    init {
        for (i in 0 until n) for (k in 0..2) c[k] += world[i * 3 + k] / n
        var nx = 0f; var ny = 0f; var nz = 0f
        for (i in 0 until n) {
            val j = (i + 1) % n
            val x1 = world[i * 3]; val y1 = world[i * 3 + 1]; val z1 = world[i * 3 + 2]
            val x2 = world[j * 3]; val y2 = world[j * 3 + 1]; val z2 = world[j * 3 + 2]
            nx += (y1 - y2) * (z1 + z2); ny += (z1 - z2) * (x1 + x2); nz += (x1 - x2) * (y1 + y2)
        }
        val l = sqrt(nx * nx + ny * ny + nz * nz).coerceAtLeast(1e-6f)
        normal[0] = nx / l; normal[1] = ny / l; normal[2] = nz / l
        val ax = if (abs(normal[1]) < 0.9f) floatArrayOf(0f, 1f, 0f) else floatArrayOf(1f, 0f, 0f)
        cross(ax, normal, u); norm(u)
        cross(normal, u, v); norm(v)
        minA = Float.MAX_VALUE; maxA = -Float.MAX_VALUE; minB = Float.MAX_VALUE; maxB = -Float.MAX_VALUE
        for (i in 0 until n) {
            val dx = world[i * 3] - c[0]; val dy = world[i * 3 + 1] - c[1]; val dz = world[i * 3 + 2] - c[2]
            val a = dx * u[0] + dy * u[1] + dz * u[2]; val b = dx * v[0] + dy * v[1] + dz * v[2]
            p2[i * 2] = a; p2[i * 2 + 1] = b
            minA = minOf(minA, a); maxA = maxOf(maxA, a); minB = minOf(minB, b); maxB = maxOf(maxB, b)
        }
    }

    val horizontal get() = abs(normal[1]) > 0.8f
    val width get() = maxA - minA
    val height get() = maxB - minB

    /** Distance t along the ray o + t*d to this polygon, or -1 if the ray misses it. */
    fun hit(ox: Float, oy: Float, oz: Float, dx: Float, dy: Float, dz: Float): Float {
        val den = dx * normal[0] + dy * normal[1] + dz * normal[2]
        if (abs(den) < 1e-4f) return -1f
        val t = ((c[0] - ox) * normal[0] + (c[1] - oy) * normal[1] + (c[2] - oz) * normal[2]) / den
        if (t < 0.05f) return -1f
        val hx = ox + t * dx - c[0]; val hy = oy + t * dy - c[1]; val hz = oz + t * dz - c[2]
        val a = hx * u[0] + hy * u[1] + hz * u[2]; val b = hx * v[0] + hy * v[1] + hz * v[2]
        return if (inside(a, b)) t else -1f
    }

    fun inside(a: Float, b: Float): Boolean {
        if (a < minA || a > maxA || b < minB || b > maxB) return false
        var odd = false
        var j = n - 1
        for (i in 0 until n) {
            val ai = p2[i * 2]; val bi = p2[i * 2 + 1]; val aj = p2[j * 2]; val bj = p2[j * 2 + 1]
            if ((bi > b) != (bj > b) && a < (aj - ai) * (b - bi) / (bj - bi) + ai) odd = !odd
            j = i
        }
        return odd
    }

    /** Rotation whose local X, Y, Z axes are this plane's u, v and normal. */
    fun basisQuat(): Quat = quatFromBasis(u, v, normal)

    override fun toString() = label + " c=(" + f(c[0]) + "," + f(c[1]) + "," + f(c[2]) + ") n=(" + f(normal[0]) + "," + f(normal[1]) + "," + f(normal[2]) + ") " + f(width) + "x" + f(height) + " m, " + n + " pts"

    companion object {
        private fun f(x: Float) = String.format(java.util.Locale.ROOT, "%.2f", x)
        fun cross(a: FloatArray, b: FloatArray, out: FloatArray) {
            out[0] = a[1] * b[2] - a[2] * b[1]; out[1] = a[2] * b[0] - a[0] * b[2]; out[2] = a[0] * b[1] - a[1] * b[0]
        }
        fun norm(a: FloatArray) { val l = sqrt(a[0] * a[0] + a[1] * a[1] + a[2] * a[2]).coerceAtLeast(1e-9f); a[0] /= l; a[1] /= l; a[2] /= l }

        /** Quaternion from an orthonormal basis given as the images of X, Y and Z. */
        fun quatFromBasis(x: FloatArray, y: FloatArray, z: FloatArray): Quat {
            val m00 = x[0]; val m10 = x[1]; val m20 = x[2]
            val m01 = y[0]; val m11 = y[1]; val m21 = y[2]
            val m02 = z[0]; val m12 = z[1]; val m22 = z[2]
            val tr = m00 + m11 + m22
            return if (tr > 0) {
                val s = sqrt(tr + 1f) * 2f
                Quat((m21 - m12) / s, (m02 - m20) / s, (m10 - m01) / s, 0.25f * s)
            } else if (m00 > m11 && m00 > m22) {
                val s = sqrt(1f + m00 - m11 - m22) * 2f
                Quat(0.25f * s, (m01 + m10) / s, (m02 + m20) / s, (m21 - m12) / s)
            } else if (m11 > m22) {
                val s = sqrt(1f + m11 - m00 - m22) * 2f
                Quat((m01 + m10) / s, 0.25f * s, (m12 + m21) / s, (m02 - m20) / s)
            } else {
                val s = sqrt(1f + m22 - m00 - m11) * 2f
                Quat((m02 + m20) / s, (m12 + m21) / s, 0.25f * s, (m10 - m01) / s)
            }
        }

        /** Builds a plane in [root] coordinates from a PICO plane anchor. */
        fun from(a: PlaneAnchor, root: Entity): RoomPlane? {
            val label = a.semantics.toString()
            val tf = a.transform
            val pos = tf.position
            val q = tf.quaternion
            val verts = runCatching { a.vertices }.getOrDefault(emptyList())
            val idx = runCatching { a.indices }.getOrDefault(emptyList())
            val pts = ArrayList<Vector3>()
            if (verts.size >= 3) {
                // Vertices are given in the anchor's frame; a list already in world space would sit far from the anchor.
                var mean = 0f
                for (p in verts) mean += sqrt(p.x * p.x + p.y * p.y + p.z * p.z) / verts.size
                val bb = runCatching { a.boundingBoxSize }.getOrNull()
                val diag = if (bb != null) hypot(bb.x, bb.y) else 3f
                val worldGiven = mean > diag + 0.5f
                for (p in verts) {
                    val w = if (worldGiven) p else {
                        val r = q.rotateVector(p)
                        Vector3(pos.x + r.x, pos.y + r.y, pos.z + r.z)
                    }
                    pts.add(root.convertPositionFrom(w, null))
                }
            } else {
                val bb = runCatching { a.boundingBoxSize }.getOrNull() ?: return null
                val hx = bb.x / 2; val hy = bb.y / 2
                for ((x, y) in listOf(-hx to -hy, hx to -hy, hx to hy, -hx to hy)) {
                    val r = q.rotateVector(Vector3(x, y, 0f))
                    pts.add(root.convertPositionFrom(Vector3(pos.x + r.x, pos.y + r.y, pos.z + r.z), null))
                }
            }
            val w = FloatArray(pts.size * 3)
            for ((i, p) in pts.withIndex()) { w[i * 3] = p.x; w[i * 3 + 1] = p.y; w[i * 3 + 2] = p.z }
            val tris = if (idx.size >= 3 && idx.all { it in pts.indices }) idx.toIntArray() else IntArray((pts.size - 2) * 3) { k ->
                val t = k / 3; when (k % 3) { 0 -> 0; 1 -> t + 1; else -> t + 2 }
            }
            val rp = RoomPlane(label, w, tris)
            Log.i("Overhead", "room plane " + rp + " verts=" + verts.size + " idx=" + idx.size + " pos=" + pos + " v0=" + verts.firstOrNull())
            return rp
        }
    }
}

/** The room as PICO scene understanding sees it. */
class Room(val planes: List<RoomPlane>, head: Vector3) {
    /** The ceiling over the user's head (others, e.g. the next room's, would show through the walls). */
    val ceilings = planes.filter { it.label == "CEILING" && it.horizontal && it.c[1] > head.y + 0.3f }.let { cs ->
        val over = cs.filter { it.hit(head.x, head.y, head.z, 0f, 1f, 0f) > 0 }
        if (over.isNotEmpty()) over else cs.minByOrNull { hypot(it.c[0] - head.x, it.c[2] - head.z) }?.let { listOf(it) } ?: emptyList()
    }
    val walls = planes.filter { it.label in WALLISH && !it.horizontal }
    val tables = planes.filter { it.label == "TABLE" && it.horizontal }
    /** Surfaces the sky is drawn on: ceiling first, then walls. */
    val skySurfaces = ceilings + walls

    fun cast(ox: Float, oy: Float, oz: Float, dx: Float, dy: Float, dz: Float, surfaces: List<RoomPlane>): Float {
        var best = -1f
        for (p in surfaces) {
            val t = p.hit(ox, oy, oz, dx, dy, dz)
            if (t > 0 && (best < 0 || t < best)) best = t
        }
        return best
    }

    /** Table top to seat the globe on: below the head, within reach, nearest the point [fx], [fz] in front of the user. */
    fun bestTable(head: Vector3, fx: Float, fz: Float): RoomPlane? = tables
        .filter { it.c[1] > 0.25f && it.c[1] < head.y - 0.3f && hypot(it.c[0] - head.x, it.c[2] - head.z) < 3.0f && it.width > 0.25f && it.height > 0.25f }
        .minByOrNull { hypot(it.c[0] - fx, it.c[2] - fz) }

    fun summary(): String {
        // What the sky actually uses, not every fragment the headset reported.
        val w = walls.count { it.width >= 0.6f && it.height >= 0.6f }
        val c = ceilings.size
        return (if (c == 1) "1 ceiling" else "$c ceilings") + " and " + (if (w == 1) "1 wall" else "$w walls") + " in use, from " + planes.size + " surfaces found"
    }

    companion object {
        val WALLISH = setOf("WALL", "WINDOW", "CURTAIN", "DOOR", "OPENING", "VIRTUAL_WALL")
    }
}
