package app.orcadroid

/** libslic3r via JNI (native/jni/orcajni.cpp). Not thread-safe from the Kotlin side: call from one worker. */
object Native {
    init {
        System.loadLibrary("orcadroid")
    }

    /** Call once before anything else, with absolute app-private directories. */
    @JvmStatic external fun init(dataDir: String, tmpDir: String)

    /** Loads STL/OBJ/3MF from a local path; returns the object count. Throws RuntimeException on failure. */
    @JvmStatic external fun loadModel(path: String): Int

    /** Slices the loaded model and writes G-code to [outPath]; returns "layers=N seconds=S". */
    @JvmStatic external fun slice(outPath: String): String
}
