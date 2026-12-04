package com.av.r1.home;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.ShortBuffer;

/**
 * A procedural mesh for the 3D avatars: positions, smooth normals, triangle
 * indices and, for the plush, a per-vertex fur weight (null otherwise).
 */
final class AvatarMesh {
    final FloatBuffer posBuf;
    final FloatBuffer normBuf;
    final FloatBuffer furBuf;
    final ShortBuffer idxBuf;
    final int indexCount;

    AvatarMesh(float[] pos, float[] norm, short[] idx) {
        this(pos, norm, null, idx);
    }

    AvatarMesh(float[] pos, float[] norm, float[] fur, short[] idx) {
        posBuf = toFloatBuffer(pos);
        normBuf = toFloatBuffer(norm);
        furBuf = fur != null ? toFloatBuffer(fur) : null;
        idxBuf = toShortBuffer(idx);
        indexCount = idx.length;
    }

    /** Signed power, for superellipsoid shaping. */
    static float spow(float v, float p) {
        return (float) (Math.signum(v) * Math.pow(Math.abs(v), p));
    }

    private static FloatBuffer toFloatBuffer(float[] a) {
        FloatBuffer fb = ByteBuffer.allocateDirect(a.length * 4)
                .order(ByteOrder.nativeOrder()).asFloatBuffer();
        fb.put(a).position(0);
        return fb;
    }

    private static ShortBuffer toShortBuffer(short[] a) {
        ShortBuffer sb = ByteBuffer.allocateDirect(a.length * 2)
                .order(ByteOrder.nativeOrder()).asShortBuffer();
        sb.put(a).position(0);
        return sb;
    }
}
