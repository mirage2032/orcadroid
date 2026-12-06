package app.orcadroid

/**
 * libslic3r via JNI (native/jni/orcajni.cpp). The native model is guarded by a mutex;
 * slice() only holds it while copying the model, so edits stay responsive during slicing.
 */
object Native {
    init {
        System.loadLibrary("orcadroid")
    }

    /** Call once before anything else, with absolute app-private directories. */
    @JvmStatic external fun init(dataDir: String, tmpDir: String)

    /** Loads STL/OBJ/3MF from a local path, replacing the current model; returns the object count. Throws RuntimeException on failure. */
    @JvmStatic external fun loadModel(path: String): Int

    /** Slices the current model and writes G-code to [outPath]; returns "layers=N seconds=S". */
    @JvmStatic external fun slice(outPath: String): String

    @JvmStatic external fun objectCount(): Int

    /** Object-space triangles: x,y,z,nx,ny,nz per vertex, 3 vertices per triangle. */
    @JvmStatic external fun getMesh(obj: Int): FloatArray

    /** Instance state, 29 floats: model matrix (16, column-major), world bbox min/max (6), offset (3), rotation rad (3), scale (1). */
    @JvmStatic external fun getInstance(obj: Int): FloatArray

    /**
     * Sets position, rotation (radians) and uniform scale, then drops the object onto the bed;
     * with [allowSink] an object partly below the bed stays there (Orca's sinking). Returns the new state.
     */
    @JvmStatic external fun setInstance(
        obj: Int, x: Float, y: Float, z: Float, rx: Float, ry: Float, rz: Float, scale: Float, allowSink: Boolean,
    ): FloatArray

    @JvmStatic external fun deleteObject(obj: Int)

    /** Returns the index of the copy. */
    @JvmStatic external fun duplicateObject(obj: Int): Int
}
