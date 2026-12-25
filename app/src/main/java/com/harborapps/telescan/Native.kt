package com.harborapps.telescan

import android.graphics.Bitmap
import java.nio.ByteBuffer

/** The scanning engine (C++, in /engine). Handles are raw pointers: free each one exactly once. */
object Native {
    init { System.loadLibrary("telescan") }

    external fun guideNew(): Long
    external fun guideFree(h: Long)
    external fun guideKeyframe(h: Long)
    /** turn, overlap, speed, light, detail, take */
    external fun guideFeed(h: Long, y: ByteBuffer, w: Int, hh: Int, stride: Int): FloatArray?
    external fun guideLap(h: Long, y: ByteBuffer, w: Int, hh: Int, stride: Int, setStart: Boolean): Boolean
    external fun sharpness(b: Bitmap): Float

    external fun jobNew(photos: Int): Long
    external fun jobFree(h: Long)
    external fun jobCancel(h: Long)
    external fun jobProgress(h: Long): Float
    external fun jobStage(h: Long): String
    external fun jobAdd(h: Long, index: Int, b: Bitmap, denseEdge: Int): Boolean
    external fun jobRun(h: Long, focalFrac: Double, k1: Double, k2: Double, calibrated: Boolean, out: String): String?

    external fun open(path: String): Long
    external fun close(h: Long)
    external fun info(h: Long): DoubleArray
    external fun photosUsed(h: Long): BooleanArray
    external fun edit(h: Long, removeTable: Boolean, biggest: Boolean, close: Boolean, smoothing: Int, lift: Float, radius: Float): FloatArray?
    external fun vertexBuffer(h: Long): ByteBuffer?
    external fun indexBuffer(h: Long): ByteBuffer?
    external fun pick(h: Long, ox: Float, oy: Float, oz: Float, dx: Float, dy: Float, dz: Float): FloatArray?
    external fun locate(h: Long, photos: IntArray, uv: DoubleArray): DoubleArray?
    external fun caliper(h: Long, a: FloatArray, b: FloatArray, patch: Float): DoubleArray?
    external fun export(h: Long, path: String, fmt: String, scale: Float): Boolean
}
