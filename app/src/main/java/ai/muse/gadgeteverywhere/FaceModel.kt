package ai.muse.gadgeteverywhere

import java.io.File
import java.io.InputStream
import java.security.MessageDigest

/** Optional local model. Never run arbitrary input through native ONNX code. */
internal object FaceModel {
    private const val SHA256 = "9cc6e4a75f0e2bf0b1aed94578f144d15175f357bdc05e815e5c4a02b319eb4f"
    private const val MAX_BYTES = 16 * 1024 * 1024

    fun file(filesDir: File) = File(filesDir, "models/w600k_mbf.onnx")

    fun install(filesDir: File, input: InputStream) {
        val target = file(filesDir)
        val directory = checkNotNull(target.parentFile)
        directory.mkdirs()
        val staged = File.createTempFile("face-", ".tmp", directory)
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            val buffer = ByteArray(8192)
            var size = 0
            staged.outputStream().use { output ->
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    require(count > 0 && size + count <= MAX_BYTES)
                    digest.update(buffer, 0, count)
                    output.write(buffer, 0, count)
                    size += count
                }
            }
            require(digest.digest().joinToString("") { "%02x".format(it) } == SHA256)
            check(staged.renameTo(target))
        } finally {
            staged.delete()
        }
    }
}
