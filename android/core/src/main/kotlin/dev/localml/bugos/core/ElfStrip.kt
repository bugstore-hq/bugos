package dev.localml.bugos.core

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Removes debug information and other data the system never loads from a 64-bit ELF library, in
 * place. Published builds of some runtimes carry several times their own size in debug data.
 *
 * Everything the loader maps stays byte for byte where it was: the file is cut after the last
 * loaded byte and a new, shorter section table is written there. A file that is not what this
 * expects is left untouched.
 */
object ElfStrip {
    private const val ALLOC = 0x2L
    private const val NOBITS = 8
    private class Section(val raw: ByteArray, val name: String) {
        private val b = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        val type get() = b.getInt(4)
        val flags get() = b.getLong(8)
        val offset get() = b.getLong(24)
        val size get() = b.getLong(32)
        var link get() = b.getInt(40); set(v) { b.putInt(40, v) }
        var info get() = b.getInt(44); set(v) { b.putInt(44, v) }
        fun setName(v: Int) { b.putInt(0, v) }
        fun place(offset: Long, size: Long) { b.putLong(24, offset); b.putLong(32, size) }
    }

    /** Returns the number of bytes removed (0 if the file was left alone). */
    fun strip(file: File): Long {
        val before = file.length()
        RandomAccessFile(file, "rw").use { f ->
            if (before < 64) return 0
            val head = ByteArray(64).also { f.readFully(it) }
            val h = ByteBuffer.wrap(head).order(ByteOrder.LITTLE_ENDIAN)
            // 64-bit, little-endian ELF only.
            if (head[0] != 0x7f.toByte() || head[1] != 'E'.code.toByte() || head[2] != 'L'.code.toByte() || head[3] != 'F'.code.toByte() || head[4].toInt() != 2 || head[5].toInt() != 1) return 0
            val phoff = h.getLong(32); val shoff = h.getLong(40)
            val phentsize = h.getShort(54).toInt() and 0xffff; val phnum = h.getShort(56).toInt() and 0xffff
            val shentsize = h.getShort(58).toInt() and 0xffff; val shnum = h.getShort(60).toInt() and 0xffff; val shstrndx = h.getShort(62).toInt() and 0xffff
            if (shentsize != 64 || shnum < 2 || shstrndx >= shnum || shoff <= 0 || shoff + shnum.toLong() * 64 > before || phentsize != 56) return 0

            val raws = List(shnum) { i -> ByteArray(64).also { f.seek(shoff + i * 64L); f.readFully(it) } }
            val strtab = ByteBuffer.wrap(raws[shstrndx]).order(ByteOrder.LITTLE_ENDIAN).let { s ->
                val size = s.getLong(32)
                if (size > 1 shl 20) return 0
                ByteArray(size.toInt()).also { f.seek(s.getLong(24)); f.readFully(it) }
            }
            fun name(raw: ByteArray): String {
                val start = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).getInt(0)
                if (start !in strtab.indices) return ""
                var end = start; while (end < strtab.size && strtab[end] != 0.toByte()) end++
                return String(strtab, start, end - start)
            }
            val sections = raws.map { Section(it, name(it)) }

            // The end of everything the loader reads: loaded sections and every segment's file bytes.
            var end = phoff + phnum.toLong() * 56
            for (s in sections) if (s.flags and ALLOC != 0L && s.type != NOBITS) end = maxOf(end, s.offset + s.size)
            for (i in 0 until phnum) {
                val p = ByteArray(56).also { f.seek(phoff + i * 56L); f.readFully(it) }
                val pb = ByteBuffer.wrap(p).order(ByteOrder.LITTLE_ENDIAN)
                end = maxOf(end, pb.getLong(8) + pb.getLong(32))
            }
            if (end <= 0 || end >= before) return 0

            val kept = sections.withIndex().filter { (i, s) -> i == 0 || s.flags and ALLOC != 0L }
            val remap = HashMap<Int, Int>().apply { kept.forEachIndexed { n, (i, _) -> put(i, n) } }
            val names = java.io.ByteArrayOutputStream().apply { write(0) }
            for ((i, s) in kept) {
                if (i == 0) continue
                s.setName(names.size()); names.write(s.name.toByteArray()); names.write(0)
                s.link = remap[s.link] ?: 0
                if (s.flags and 0x40L != 0L || s.type == 4 || s.type == 9) s.info = remap[s.info] ?: 0 // info names a section
            }
            val tableName = names.size(); names.write(".shstrtab".toByteArray()); names.write(0)
            val namesAt = (end + 7) / 8 * 8
            val table = Section(ByteArray(64), ".shstrtab").apply { setName(tableName); ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN).putInt(4, 3).putLong(48, 1); place(namesAt, names.size().toLong()) }
            val headersAt = (namesAt + names.size() + 7) / 8 * 8
            val after = headersAt + (kept.size + 1) * 64L
            if (after >= before) return 0

            f.setLength(end); f.setLength(after) // drop the rest, then zero-fill up to the new end
            f.seek(namesAt); f.write(names.toByteArray())
            f.seek(headersAt); for ((_, s) in kept) f.write(s.raw); f.write(table.raw)
            h.putLong(40, headersAt); h.putShort(60, (kept.size + 1).toShort()); h.putShort(62, kept.size.toShort())
            f.seek(0); f.write(head)
            return before - after
        }
    }
}
