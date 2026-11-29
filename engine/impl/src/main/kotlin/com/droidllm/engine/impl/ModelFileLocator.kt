package com.droidllm.engine.impl

import android.content.ContentResolver
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.Closeable

/**
 * Turns a plan's stored file locations into something the native loader can read
 * (`docs/00-architecture.md` §3, "file access by descriptor").
 *
 * The store keeps a picked document's `content://` URI and never copies the file. Such a file is not
 * readable by the app's own uid (scoped storage) and the loader cannot re-open it through
 * `/proc/self/fd/<fd>` either, so the descriptor itself is handed to the native side, which reads
 * from it directly. An app-private absolute path is passed through untouched, and the native layer
 * never calls back into `ContentResolver`.
 */
fun interface ModelFileLocator {

    /**
     * Opens [locations]. The caller must [ResolvedFiles.close] once the model using them is freed,
     * so the descriptors do not leak.
     *
     * @throws java.io.IOException when a content URI cannot be opened.
     */
    fun resolve(locations: List<String>): ResolvedFiles
}

/** The locations in both forms, with the descriptors backing them alive until [close]. */
interface ResolvedFiles : Closeable {

    /**
     * Path form of each location: the absolute path for an app-private file, `/proc/self/fd/<fd>`
     * for a content URI — the only form the projector loader accepts, since `mtmd` has no
     * descriptor-based entry point.
     */
    val paths: Array<String>

    /** Parallel to [paths]: the open descriptor, or [NO_DESCRIPTOR] when the path is readable. */
    val descriptors: IntArray
}

/**
 * Leaves locations untouched — for app-private paths, and for JVM tests that have no
 * `ContentResolver`.
 */
object PassThroughModelFileLocator : ModelFileLocator {
    override fun resolve(locations: List<String>): ResolvedFiles = object : ResolvedFiles {
        override val paths: Array<String> = locations.toTypedArray()
        override val descriptors: IntArray = IntArray(locations.size) { NO_DESCRIPTOR }
        override fun close() = Unit
    }
}

/** The production locator: `content://` picks are opened, absolute paths pass through. */
class AndroidModelFileLocator(private val resolver: ContentResolver) : ModelFileLocator {

    override fun resolve(locations: List<String>): ResolvedFiles {
        val opened = mutableListOf<ParcelFileDescriptor>()
        try {
            val descriptors = IntArray(locations.size) { NO_DESCRIPTOR }
            val paths = locations.mapIndexed { index, location ->
                if (!location.startsWith(CONTENT_SCHEME)) {
                    location
                } else {
                    val descriptor = resolver.openFileDescriptor(Uri.parse(location), "r")
                        ?: error("cannot open $location")
                    opened += descriptor
                    descriptors[index] = descriptor.fd
                    "/proc/self/fd/${descriptor.fd}"
                }
            }.toTypedArray()
            return object : ResolvedFiles {
                override val paths: Array<String> = paths
                override val descriptors: IntArray = descriptors
                override fun close() = opened.forEach { runCatching { it.close() } }
            }
        } catch (failure: Throwable) {
            opened.forEach { runCatching { it.close() } }
            throw failure
        }
    }

    private companion object {
        const val CONTENT_SCHEME = "content://"
    }
}

/** [ResolvedFiles.descriptors] entry for a location that is already readable as a path. */
internal const val NO_DESCRIPTOR = -1
