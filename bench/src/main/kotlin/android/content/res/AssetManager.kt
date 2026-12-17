package android.content.res

import java.io.File
import java.io.FileNotFoundException
import java.io.InputStream

class AssetManager(
    private val dir: File,
) {
    fun open(name: String): InputStream = File(dir, name).inputStream()

    fun openFd(name: String): AssetFileDescriptor {
        val file = File(dir, name)
        if (!file.isFile) throw FileNotFoundException(file.path)
        return AssetFileDescriptor(file)
    }
}
