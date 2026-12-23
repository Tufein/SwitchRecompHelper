package com.tufein.switchrecomphelper.core.fs

import com.tufein.switchrecomphelper.core.SwitchFormatException
import com.tufein.switchrecomphelper.core.io.ByteArraySource
import com.tufein.switchrecomphelper.core.io.RandomAccessSource
import com.tufein.switchrecomphelper.core.io.readBytes
import com.tufein.switchrecomphelper.core.io.readFully
import com.tufein.switchrecomphelper.core.io.slice
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

/** Absolute bulk get via position (ByteBuffer.get(int, ByteArray) is API 35+; minSdk is 26). */
private fun ByteBuffer.bytesAt(index: Int, length: Int): ByteArray {
    val saved = position()
    position(index)
    val out = ByteArray(length)
    get(out)
    position(saved)
    return out
}

/** One package (base game, update, DLC, …) inside a NX Package (.nup) container. */
class NupPackage(
    val index: Int,
    val titleId: Long,
    val version: Int,
    val kind: Int,
    val flags: Int,
    val rootDir: Int,
    val exefsDir: Int,
    val romfsDir: Int,
    val metaOffset: Long,
    val metaSize: Int,
) {
    val kindName: String
        get() = when (kind) {
            0 -> "base"
            1 -> "update"
            2 -> "addon"
            3 -> "addon_update"
            4 -> "system"
            else -> "kind$kind"
        }

    /** major.minor.micro, packed in the 32-bit package version word. */
    val versionName: String
        get() = "${(version ushr 16) and 0xFFFF}.${(version ushr 8) and 0xFF}.${version and 0xFF}"

    val hasExeFs: Boolean get() = exefsDir != Nup.NO_DIR
    val hasRomFs: Boolean get() = romfsDir != Nup.NO_DIR
}

class NupMember(
    val path: String,
    val fileIndex: Int,
    val size: Long,
    val extentOffset: Long,
)

/**
 * NX Package (.nup): an unencrypted container of loose ExeFS/RomFS directory trees for one or more packages
 * (base game, update, DLC, system). Offsets and field layouts follow the public NUP specification; no keys
 * are involved. File extents in the blob may be raw or one zstd frame per file, and may be shared.
 */
class Nup private constructor(
    private val source: RandomAccessSource,
    val packages: List<NupPackage>,
    private val dirs: List<DirRec>,
    private val files: List<FileRec>,
    private val dirChildren: List<IntArray>,
) {
    private class DirRec(val name: String, val firstChild: Int, val childCount: Int)

    private class FileRec(
        val name: String,
        val size: Long,
        val extentOffset: Long,
        val extentSize: Long,
        val sha256: ByteArray,
        val codec: Int,
    )

    /** Lists every file below [dirIndex] as paths relative to that directory, using '/' separators. */
    fun list(dirIndex: Int): List<NupMember> {
        if (dirIndex < 0 || dirIndex >= dirs.size) {
            throw SwitchFormatException("NUP directory index $dirIndex is out of range")
        }
        val result = ArrayList<NupMember>()
        // A directory node may be shared by several parents (deduped subtrees in real
        // files), so only a directory that is its own ancestor is a loop.
        val onPath = HashSet<Int>()
        // Stack entries are (dir, prefix) to enter, or (-1 - dir, "") exit markers.
        val stack = ArrayDeque<Pair<Int, String>>()
        stack.addLast(dirIndex to "")
        while (stack.isNotEmpty()) {
            val (d, prefix) = stack.removeLast()
            if (d < 0) {
                onPath.remove(-1 - d)
                continue
            }
            if (!onPath.add(d)) throw SwitchFormatException("NUP directory loop detected")
            stack.addLast((-1 - d) to "")
            val childIds = dirChildren[d]
            // Push in reverse so the traversal visits children in their TOC order.
            for (k in childIds.indices.reversed()) {
                val id = childIds[k]
                if (id < dirs.size) {
                    val child = dirs[id]
                    stack.addLast(id to "$prefix${child.name}/")
                } else {
                    val fileIndex = id - dirs.size
                    val f = files[fileIndex]
                    result.add(NupMember("$prefix${f.name}", fileIndex, f.size, f.extentOffset))
                }
            }
        }
        return result
    }

    /**
     * Opens a file from [list]. With [verifyHash], the SHA-256 of the decoded file is checked while it is read
     * front-to-back and a mismatch throws [SwitchFormatException] at EOF.
     */
    fun open(member: NupMember, verifyHash: Boolean): RandomAccessSource {
        val rec = files.getOrNull(member.fileIndex)
            ?: throw SwitchFormatException("NUP file index ${member.fileIndex} is out of range")
        val raw: RandomAccessSource = when {
            rec.size == 0L -> ByteArraySource(ByteArray(0))
            rec.codec == 0 -> source.slice(rec.extentOffset, rec.extentSize)
            else -> ZstdStreamSource(source.slice(rec.extentOffset, rec.extentSize), rec.size, "NUP file '${member.path}'")
        }
        return if (verifyHash) Sha256CheckingSource(raw, rec.sha256, member.path) else raw
    }

    /**
     * Hashes a file while it is read sequentially; a read at 0 restarts hashing (the NSO path reads twice),
     * and a read that skips ahead skips the check instead of reporting a wrong hash.
     */
    private class Sha256CheckingSource(
        private val inner: RandomAccessSource,
        private val expected: ByteArray,
        private val name: String,
    ) : RandomAccessSource {
        private val md = MessageDigest.getInstance("SHA-256")
        private var next = 0L
        private var checked = false
        private var broken = false
        override val size: Long get() = inner.size

        init {
            if (size == 0L) verify()
        }

        private fun verify() {
            val actual = md.digest()
            checked = true
            if (!MessageDigest.isEqual(actual, expected)) {
                throw SwitchFormatException("NUP file '$name' is damaged: SHA-256 does not match the package index")
            }
        }

        override fun read(position: Long, dst: ByteArray, offset: Int, length: Int): Int {
            if (position == 0L) {
                md.reset()
                next = 0
                checked = false
                broken = false
            }
            val n = inner.read(position, dst, offset, length)
            if (n > 0 && !broken && !checked) {
                if (position > next) {
                    broken = true
                } else if (position + n > next) {
                    val skip = (next - position).toInt().coerceAtLeast(0)
                    md.update(dst, offset + skip, n - skip)
                    next = position + n
                    if (next >= size) verify()
                }
            }
            return n
        }
    }

    companion object {
        const val NO_DIR: Int = 0xFFFFFFFF.toInt()

        private const val SUPERBLOCK_SIZE = 0x80
        private const val MAX_TOC_SIZE = 256L shl 20
        private const val MAX_COUNT = 1L shl 24
        private const val MAX_PACKAGES = 1024

        /** True when the first bytes are the NUP magic ("NUP" + version byte); extension does not matter. */
        fun isNup(source: RandomAccessSource): Boolean {
            if (source.size < 3) return false
            val magic = source.readBytes(0, 3)
            return magic[0] == 'N'.code.toByte() && magic[1] == 'U'.code.toByte() && magic[2] == 'P'.code.toByte()
        }

        fun parse(source: RandomAccessSource): Nup {
            if (source.size < SUPERBLOCK_SIZE) throw SwitchFormatException("NUP file is truncated (shorter than its header)")
            val sb = ByteBuffer.wrap(source.readBytes(0, SUPERBLOCK_SIZE)).order(ByteOrder.LITTLE_ENDIAN)
            val magic = sb.bytesAt(0, 4)
            if (magic[0] != 'N'.code.toByte() || magic[1] != 'U'.code.toByte() || magic[2] != 'P'.code.toByte()) {
                throw SwitchFormatException("Not a NUP file (bad magic)")
            }
            val major = magic[3].toInt() and 0xFF
            if (major != 1) throw SwitchFormatException("NUP format version $major is not supported")
            val headerSize = sb.getShort(4).toLong() and 0xFFFF
            val headerVersion = sb.getShort(6).toInt() and 0xFFFF
            if (headerVersion != 1) throw SwitchFormatException("NUP format version $headerVersion is not supported")
            val tocOffset = sb.getLong(8)
            val tocSize = sb.getLong(0x10)
            val tocSha = sb.bytesAt(0x18, 32)
            val blobOffset = sb.getLong(0x38)
            val fileSize = sb.getLong(0x40)
            val packageCount = sb.getInt(0x48)
            val flags = sb.getInt(0x4C)

            if (headerSize < SUPERBLOCK_SIZE) throw SwitchFormatException("NUP header size $headerSize is too small")
            if (tocOffset != headerSize) {
                throw SwitchFormatException("NUP TOC offset 0x${tocOffset.toString(16)} does not match header size 0x${headerSize.toString(16)}")
            }
            if (tocSize <= 0 || tocSize > MAX_TOC_SIZE) throw SwitchFormatException("NUP TOC size $tocSize is implausible")
            if (tocOffset < 0 || tocOffset > source.size || tocSize > source.size - tocOffset) {
                throw SwitchFormatException("NUP TOC lies outside the file (truncated or corrupt NUP?)")
            }
            if (blobOffset < 0 || blobOffset % 16 != 0L) {
                throw SwitchFormatException("NUP blob offset is not 16-byte aligned")
            }
            if (blobOffset < tocOffset + tocSize) throw SwitchFormatException("NUP blob overlaps the TOC")
            if (fileSize < 0 || blobOffset > fileSize) throw SwitchFormatException("NUP blob offset lies outside the file")
            if (fileSize != source.size) {
                if (fileSize > source.size) {
                    throw SwitchFormatException("NUP file is truncated: expected $fileSize bytes, got ${source.size}")
                }
                throw SwitchFormatException("NUP file has ${source.size - fileSize} trailing bytes (file size $fileSize does not match)")
            }
            if (flags != 0) throw SwitchFormatException("NUP superblock flags 0x${flags.toString(16)} are not supported")
            for (i in 0x60 until 0x80) {
                if (sb.get(i) != 0.toByte()) throw SwitchFormatException("NUP superblock reserved bytes are not zero")
            }
            if (packageCount !in 1..MAX_PACKAGES) throw SwitchFormatException("NUP package count $packageCount is invalid")

            val toc = source.readBytes(tocOffset, tocSize.toInt())
            val digest = MessageDigest.getInstance("SHA-256").digest(toc)
            if (!MessageDigest.isEqual(digest, tocSha)) {
                throw SwitchFormatException("NUP TOC SHA-256 does not match (corrupt or truncated NUP file?)")
            }
            if (toc.size < 0x30) throw SwitchFormatException("NUP TOC is too small")
            val tb = ByteBuffer.wrap(toc).order(ByteOrder.LITTLE_ENDIAN)
            val tocMagic = tb.bytesAt(0, 4)
            if (tocMagic[0] != 'T'.code.toByte() || tocMagic[1] != 'O'.code.toByte() ||
                tocMagic[2] != 'C'.code.toByte() || tocMagic[3] != 1.toByte()
            ) {
                throw SwitchFormatException("NUP TOC magic is invalid (not TOC version 1)")
            }
            if (tb.getInt(4) != packageCount) throw SwitchFormatException("NUP TOC package count does not match the superblock")
            val dirCount = tb.getLong(8)
            val fileCount = tb.getLong(0x10)
            val poolOff = tb.getLong(0x18)
            val poolSize = tb.getLong(0x20)
            if (dirCount < 0 || dirCount > MAX_COUNT || fileCount < 0 || fileCount > MAX_COUNT) {
                throw SwitchFormatException("NUP TOC entry count is implausible (directories=$dirCount, files=$fileCount)")
            }
            for (i in 0x28 until 0x30) {
                if (tb.get(i) != 0.toByte()) throw SwitchFormatException("NUP TOC reserved bytes are not zero")
            }
            val pkgStart = 0x30L
            val dirStart = pkgStart + packageCount.toLong() * 0x40
            val fileStart = dirStart + dirCount * 0x18
            val childrenStart = fileStart + fileCount * 0x50
            if (poolOff < childrenStart || poolOff > tocSize || poolSize < 0 || poolSize > tocSize - poolOff) {
                throw SwitchFormatException("NUP TOC tables or string pool lie outside the TOC")
            }
            val childrenBytes = poolOff - childrenStart
            if (childrenBytes % 4L != 0L) throw SwitchFormatException("NUP TOC children array is not 4-byte aligned")
            val childSlots = (childrenBytes / 4).toInt()

            fun name(off: Long, len: Long): String {
                // SPEC §3.2/§3.4: name_off is a byte offset into the string pool, i.e.
                // pool-relative (the reference packer/reader and Lichii's writer all
                // intern names that way). Real files give the root directory an empty
                // name (len 0), so a zero length is valid here; callers reject empty
                // file names. As a fallback only, offsets already relative to the TOC
                // start (poolOff + pool-relative) are accepted when the pool-relative
                // reading falls outside the pool, so spec files always win.
                if (len < 0 || len > Int.MAX_VALUE) {
                    throw SwitchFormatException("NUP entry name lies outside the string pool")
                }
                val start = when {
                    off in 0..poolSize && len <= poolSize - off -> poolOff + off
                    off in poolOff..(poolOff + poolSize) && len <= poolOff + poolSize - off -> off
                    else -> throw SwitchFormatException("NUP entry name lies outside the string pool")
                }
                val s = String(toc, start.toInt(), len.toInt(), Charsets.UTF_8)
                if (s == "." || s == ".." || s.any { it == '/' || it == '\\' || it == '\u0000' }) {
                    throw SwitchFormatException("Refusing unsafe name '${s.filter { it >= ' ' }}' in NUP package")
                }
                return s
            }

            val dirs = ArrayList<DirRec>(dirCount.toInt())
            val files = ArrayList<FileRec>(fileCount.toInt())
            val dirFirst = IntArray(dirCount.toInt())
            val dirCounts = IntArray(dirCount.toInt())
            val packages = ArrayList<NupPackage>(packageCount)

            fun u32(v: Int): Long = v.toLong() and 0xFFFFFFFFL

            for (i in 0 until packageCount) {
                val base = (pkgStart + i * 0x40).toInt()
                val titleId = tb.getLong(base)
                val rootDir = tb.getInt(base + 8)
                val exefsDir = tb.getInt(base + 0xC)
                val romfsDir = tb.getInt(base + 0x10)
                val version = tb.getInt(base + 0x14)
                val kind = tb.get(base + 0x18).toInt() and 0xFF
                val pkgFlags = tb.get(base + 0x19).toInt() and 0xFF
                if (kind > 4) throw SwitchFormatException("NUP package $i has unsupported kind $kind")
                if (pkgFlags and 1.inv() != 0) throw SwitchFormatException("NUP package $i has unsupported flags 0x${pkgFlags.toString(16)}")
                for (p in base + 0x1A until base + 0x20) {
                    if (tb.get(p) != 0.toByte()) throw SwitchFormatException("NUP package $i reserved bytes are not zero")
                }
                val metaOffset = tb.getLong(base + 0x20)
                val metaSizeU = u32(tb.getInt(base + 0x28))
                for (p in base + 0x2C until base + 0x40) {
                    if (tb.get(p) != 0.toByte()) throw SwitchFormatException("NUP package $i reserved bytes are not zero")
                }
                if (metaSizeU != 0L) {
                    if (metaOffset < 0 || metaSizeU > Int.MAX_VALUE || metaOffset > fileSize || metaSizeU > fileSize - metaOffset) {
                        throw SwitchFormatException("NUP package $i metadata lies outside the file")
                    }
                }
                fun checkDirRef(id: Int, label: String, optional: Boolean): Int {
                    if (id == NO_DIR) {
                        if (optional) return id
                        throw SwitchFormatException("NUP package $i has no $label directory")
                    }
                    val v = u32(id)
                    if (v >= dirCount) throw SwitchFormatException("NUP package $i has an invalid $label directory index")
                    return v.toInt()
                }
                val root = checkDirRef(rootDir, "root", optional = false)
                val exe = checkDirRef(exefsDir, "ExeFS", optional = true)
                val rom = checkDirRef(romfsDir, "RomFS", optional = true)
                packages.add(
                    NupPackage(i, titleId, version, kind, pkgFlags, root, exe, rom, metaOffset, metaSizeU.toInt()),
                )
            }

            for (i in 0 until dirCount.toInt()) {
                val base = (dirStart + i * 0x18L).toInt()
                val n = name(u32(tb.getInt(base)), u32(tb.getInt(base + 4)))
                val firstChildU = u32(tb.getInt(base + 8))
                val childCountU = u32(tb.getInt(base + 0xC))
                for (p in base + 0x10 until base + 0x18) {
                    if (tb.get(p) != 0.toByte()) throw SwitchFormatException("NUP directory $i reserved bytes are not zero")
                }
                if (firstChildU > childSlots || childCountU > childSlots - firstChildU) {
                    throw SwitchFormatException("NUP directory '$n' children lie outside the children array")
                }
                dirFirst[i] = firstChildU.toInt()
                dirCounts[i] = childCountU.toInt()
                dirs.add(DirRec(n, firstChildU.toInt(), childCountU.toInt()))
            }

            for (i in 0 until fileCount.toInt()) {
                val base = (fileStart + i * 0x50L).toInt()
                val n = name(u32(tb.getInt(base)), u32(tb.getInt(base + 4)))
                val size = tb.getLong(base + 8)
                val extentOffset = tb.getLong(base + 0x10)
                val extentSize = tb.getLong(base + 0x18)
                val sha = tb.bytesAt(base + 0x20, 32)
                val codec = tb.get(base + 0x40).toInt() and 0xFF
                val codecFlags = tb.get(base + 0x41).toInt() and 0xFF
                if (codec !in 0..1) throw SwitchFormatException("NUP file '$n' uses unsupported codec $codec")
                if (codecFlags != 0) throw SwitchFormatException("NUP file '$n' has unsupported codec flags $codecFlags")
                for (p in base + 0x42 until base + 0x50) {
                    if (tb.get(p) != 0.toByte()) throw SwitchFormatException("NUP file $i reserved bytes are not zero")
                }
                if (n.isEmpty()) throw SwitchFormatException("NUP file record $i has an empty name")
                if (size < 0 || extentOffset < 0 || extentSize < 0) {
                    throw SwitchFormatException("NUP file '$n' has an invalid size or extent")
                }
                if (size == 0L) {
                    // SPEC §3.6: zero-length files have extent_offset == 0, extent_size
                    // == 0 and codec == 0; the offset names no blob bytes and is unused.
                    if (extentSize != 0L || codec != 0) throw SwitchFormatException("NUP file '$n' has an invalid empty extent")
                } else {
                    if (extentOffset % 16 != 0L) throw SwitchFormatException("NUP file '$n' extent is not 16-byte aligned")
                    if (extentOffset < blobOffset) throw SwitchFormatException("NUP file '$n' extent lies before the blob")
                    if (extentOffset > fileSize || extentSize > fileSize - extentOffset) {
                        throw SwitchFormatException("NUP file '$n' extent lies outside the file")
                    }
                    if (extentSize == 0L) throw SwitchFormatException("NUP file '$n' has an empty extent")
                    if (codec == 0 && extentSize != size) {
                        throw SwitchFormatException("Raw NUP file '$n' extent size does not match its size")
                    }
                }
                files.add(FileRec(n, size, extentOffset, extentSize, sha, codec))
            }

            var totalChildren = 0L
            for (c in dirCounts) totalChildren += c
            if (totalChildren != childSlots.toLong()) {
                throw SwitchFormatException("NUP children array size does not match the directory child counts")
            }
            val dirChildren = ArrayList<IntArray>(dirs.size)
            val totalIds = dirCount + fileCount
            for (i in dirs.indices) {
                val arr = IntArray(dirCounts[i])
                val seen = HashSet<String>()
                for (j in 0 until arr.size) {
                    val slot = dirFirst[i] + j
                    val idU = u32(tb.getInt((childrenStart + slot * 4L).toInt()))
                    if (idU >= totalIds || idU > Int.MAX_VALUE) {
                        throw SwitchFormatException("NUP directory '${dirs[i].name}' has a child index out of range")
                    }
                    val id = idU.toInt()
                    arr[j] = id
                    val childName = if (id < dirs.size) dirs[id].name else files[id - dirs.size].name
                    if (!seen.add(childName)) {
                        throw SwitchFormatException("NUP directory '${dirs[i].name}' has duplicate child name '$childName'")
                    }
                }
                dirChildren.add(arr)
            }

            return Nup(source, packages, dirs, files, dirChildren)
        }
    }
}
