package app.orangedrop.core

import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes

/** Turns folders (and loose files) on disk into shareable sources that keep their folder structure. */
object FolderScanner {
    const val MAX_FILES = 50_000

    /** Files and folders mixed; every folder is walked recursively (symlinks are not followed). */
    fun scanAll(roots: List<File>): List<FileSource> {
        val out = ArrayList<FileSource>()
        for (root in roots) {
            if (out.size >= MAX_FILES) break
            out += scan(root, MAX_FILES - out.size)
        }
        return out
    }

    fun scan(root: File, limit: Int = MAX_FILES): List<FileSource> {
        if (root.isFile) return listOf(JavaFileSource(root))
        if (!root.isDirectory) return emptyList()
        val base = root.canonicalFile
        val top = base.name.ifEmpty { "Folder" }
        val out = ArrayList<FileSource>()
        Files.walkFileTree(
            base.toPath(),
            object : SimpleFileVisitor<Path>() {
                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (attrs.isRegularFile) {
                        val relative = base.toPath().relativize(file).toString().replace('\\', '/')
                        out += JavaFileSource(file.toFile(), relativePath = "$top/$relative")
                    }
                    return if (out.size >= limit) FileVisitResult.TERMINATE else FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult = FileVisitResult.CONTINUE
            },
        )
        return out
    }
}
