package com.ethran.notable.receiver

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** The largest PDF the receiver takes. */
const val MAX_PDF_BYTES = 200L * 1024 * 1024

/** Leaves room for the temporary `.<name>.<random>.part` under the filesystem's 255-byte limit. */
private const val MAX_NAME_BYTES = 200

private val PDF_MAGIC = "%PDF-".encodeToByteArray()

/**
 * Whether [name] may be written in the receive folder: a plain `.pdf` file name, so a push can't
 * reach outside the folder, and can't collide with the temporary files.
 */
fun isAllowedName(name: String): Boolean =
    name.isNotEmpty() &&
        name.encodeToByteArray().size <= MAX_NAME_BYTES &&
        '/' !in name && '\u0000' !in name &&
        !name.startsWith('.') &&
        name.endsWith(".pdf", ignoreCase = true)

sealed interface WriteResult {
    data object Written : WriteResult

    /** Refused: the file in place, if any, isn't this push's. */
    sealed interface Refused : WriteResult

    /** Refused after reading part of the body: the rest may still be coming. */
    data object NotPdf : Refused

    /**
     * The body ended before its announced length (the sender stopped, or the link broke), or went
     * on past it, and may still be going: it is not read further.
     */
    data object WrongLength : Refused
    data object Unreadable : Refused

    /** May have happened partway through the body. */
    data class Failed(val error: IOException) : Refused

    /**
     * A later push of the same name replaced the file first: before the rename (`renameIf`
     * declined), or the open.
     */
    data object Superseded : Refused
}

/**
 * Writes [body], announced as [length] bytes, over [target] so that nothing ever reads half a
 * file: into a temporary file next to it, checked to be exactly [length] bytes and a PDF of at
 * least one page ([countPages]), then renamed over [target] if [renameIf] runs the rename it is
 * given. On any failure [target] is left as it was. [length] is the only limit on what is read, so
 * the caller bounds it.
 */
fun writeReceivedPdf(
    body: InputStream,
    length: Long,
    target: File,
    countPages: (File) -> Int,
    renameIf: (rename: () -> Unit) -> Boolean = { rename -> rename(); true },
): WriteResult {
    val dir = requireNotNull(target.absoluteFile.parentFile) { "No folder for $target" }
    var temp: File? = null
    try {
        dir.mkdirs()
        // Unique per push: two pushes of one name may arrive together.
        temp = File.createTempFile(".${target.name}.", ".part", dir)
        FileOutputStream(temp).use { out ->
            val magic = body.readUpTo(PDF_MAGIC.size)
            if (!magic.contentEquals(PDF_MAGIC)) return WriteResult.NotPdf
            out.write(magic)
            var total = magic.size.toLong()
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val read = body.read(buffer)
                if (read < 0) break
                total += read
                if (total > length) return WriteResult.WrongLength
                out.write(buffer, 0, read)
            }
            // The server reports a cut-off body as an ordinary end; a PDF reader may still
            // repair it into a few pages.
            if (total != length) return WriteResult.WrongLength
            out.fd.sync()
        }
        if (countPages(temp) <= 0) return WriteResult.Unreadable
        val checked = temp.toPath()
        val renamed = renameIf {
            Files.move(
                checked, target.toPath(),
                StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE
            )
        }
        return if (renamed) WriteResult.Written else WriteResult.Superseded
    } catch (e: IOException) {
        return WriteResult.Failed(e)
    } finally {
        temp?.delete()
    }
}

/** Deletes temporary files a crash left behind in [dir]. */
fun deleteLeftoverParts(dir: File) {
    dir.listFiles { file -> file.name.startsWith(".") && file.name.endsWith(".part") }
        ?.forEach { it.delete() }
}

private fun InputStream.readUpTo(count: Int): ByteArray {
    val bytes = ByteArray(count)
    var filled = 0
    while (filled < count) {
        val read = read(bytes, filled, count - filled)
        if (read < 0) break
        filled += read
    }
    return bytes.copyOf(filled)
}
