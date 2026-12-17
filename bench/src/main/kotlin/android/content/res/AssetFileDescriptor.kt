package android.content.res

import java.io.Closeable
import java.io.File
import java.io.FileInputStream

class AssetFileDescriptor(
    private val file: File,
    val startOffset: Long = 0L,
    val length: Long = file.length(),
) : Closeable {
    fun createInputStream(): FileInputStream = FileInputStream(file)

    override fun close() = Unit
}
