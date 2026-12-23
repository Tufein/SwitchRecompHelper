package com.tufein.switchrecomphelper.core

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest

/** Builds synthetic NUP (NX Package) files for tests, independently of TestImage and without any keys. */
object TestNup {
    class Pkg(
        val titleId: Long,
        val kind: Int = 0,
        val version: Int = 0x10000,
        val flags: Int = 0,
        val exefs: Map<String, ByteArray>? = null,
        val romfs: Map<String, ByteArray>? = null,
        val data: Map<String, ByteArray> = emptyMap(),
        val meta: ByteArray? = null,
    )

    class Built(
        val bytes: ByteArray,
        val fileRecordOffsets: IntArray,
        val blobOffset: Long,
        val tocOffset: Int,
        val tocSize: Int,
        val dirRecordOffsets: IntArray,
        val packageRecordOffsets: IntArray,
        val childrenOffset: Int,
        val stringPoolOffset: Long,
        val stringPoolSize: Int,
    ) {
        /** Recomputes the superblock TOC SHA-256 after patching bytes inside the TOC. */
        fun resign(src: ByteArray = bytes): ByteArray {
            val copy = src.copyOf()
            val md = MessageDigest.getInstance("SHA-256")
            md.update(copy, tocOffset, tocSize)
            md.digest().copyInto(copy, 0x18)
            return copy
        }
    }

    private const val NO_DIR = -1

    private class FileNode(val name: String, val data: ByteArray) {
        var index = -1
    }

    private class DirNode(val name: String) {
        val dirs = LinkedHashMap<String, DirNode>()
        val files = LinkedHashMap<String, FileNode>()
        var index = -1
    }

    private fun insert(base: DirNode, map: Map<String, ByteArray>) {
        for ((path, data) in map) {
            val parts = path.split('/')
            var cur = base
            for (part in parts.dropLast(1)) cur = cur.dirs.getOrPut(part) { DirNode(part) }
            val name = parts.last()
            cur.files[name] = FileNode(name, data)
        }
    }

    private fun collectDirs(node: DirNode): List<DirNode> {
        val out = ArrayList<DirNode>()
        fun walk(d: DirNode) {
            out.add(d)
            for (child in d.dirs.values) walk(child)
        }
        walk(node)
        return out
    }

    fun build(packages: List<Pkg>, zstd: Boolean = false, tocRelativeNames: Boolean = false): Built {
        require(packages.isNotEmpty())
        val roots = ArrayList<DirNode>()
        val exeNodes = ArrayList<DirNode?>()
        val romNodes = ArrayList<DirNode?>()
        for (pkg in packages) {
            // Real producers (reference packer, Lichii) give the root dir an empty name.
            val root = DirNode("")
            var exe: DirNode? = null
            var rom: DirNode? = null
            if (pkg.exefs != null) {
                exe = DirNode("exefs")
                root.dirs["exefs"] = exe
                insert(exe, pkg.exefs)
            }
            if (pkg.romfs != null) {
                rom = DirNode("romfs")
                root.dirs["romfs"] = rom
                insert(rom, pkg.romfs)
            }
            val dataNode = DirNode("data")
            root.dirs["data"] = dataNode
            insert(dataNode, pkg.data)
            roots.add(root)
            exeNodes.add(exe)
            romNodes.add(rom)
        }

        val allDirs = ArrayList<DirNode>()
        for (root in roots) allDirs.addAll(collectDirs(root))
        allDirs.forEachIndexed { i, d -> d.index = i }
        val allFiles = ArrayList<FileNode>()
        for (d in allDirs) {
            for (f in d.files.values) {
                f.index = allFiles.size
                allFiles.add(f)
            }
        }

        val dirCount = allDirs.size
        val fileCount = allFiles.size
        val dirFirst = IntArray(dirCount)
        val dirChildCount = IntArray(dirCount)
        val childSlots = ArrayList<Int>()
        for ((di, d) in allDirs.withIndex()) {
            dirFirst[di] = childSlots.size
            for (cd in d.dirs.values) childSlots.add(cd.index)
            for (f in d.files.values) childSlots.add(dirCount + f.index)
            dirChildCount[di] = childSlots.size - dirFirst[di]
        }

        // String pool: UTF-8 names, not NUL-terminated, shared by identical names.
        val pool = ByteArrayOutputStream()
        val interned = HashMap<String, Pair<Int, Int>>()
        fun intern(name: String): Pair<Int, Int> = interned.getOrPut(name) {
            val bytes = name.toByteArray(Charsets.UTF_8)
            val off = pool.size()
            pool.write(bytes)
            off to bytes.size
        }
        val dirNames = allDirs.map { intern(it.name) }
        val fileNames = allFiles.map { intern(it.name) }
        val poolBytes = pool.toByteArray()

        val tocOffset = 0x80L
        val pkgStart = 0x30L
        val dirStart = pkgStart + packages.size.toLong() * 0x40
        val fileStart = dirStart + dirCount.toLong() * 0x18
        val childrenStart = fileStart + fileCount.toLong() * 0x50
        val poolOff = childrenStart + childSlots.size.toLong() * 4
        val tocSize = poolOff + poolBytes.size
        val tocEnd = tocOffset + tocSize

        // Metadata lives right after the TOC, then the blob at a 16-byte boundary.
        val metaOffsets = LongArray(packages.size)
        val metaSizes = IntArray(packages.size)
        val metaOut = ByteArrayOutputStream()
        var metaCursor = tocEnd
        for ((i, pkg) in packages.withIndex()) {
            val meta = pkg.meta
            if (meta != null && meta.isNotEmpty()) {
                metaOffsets[i] = metaCursor
                metaSizes[i] = meta.size
                metaOut.write(meta)
                metaCursor += meta.size
            }
        }
        val blobOffset = (metaCursor + 15) / 16 * 16

        val fileSizes = LongArray(fileCount)
        val fileExtentOffsets = LongArray(fileCount)
        val fileExtentSizes = LongArray(fileCount)
        val fileCodecs = IntArray(fileCount)
        val fileHashes = arrayOfNulls<ByteArray>(fileCount)
        val blob = ByteArrayOutputStream()
        var rel = 0L
        val sha = MessageDigest.getInstance("SHA-256")
        for ((i, file) in allFiles.withIndex()) {
            val data = file.data
            fileSizes[i] = data.size.toLong()
            fileHashes[i] = sha.digest(data)
            if (data.isEmpty()) {
                // SPEC §3.6: zero-length files carry extent_offset 0 (no blob bytes).
                fileExtentOffsets[i] = 0
                fileCodecs[i] = 0
                continue
            }
            var stored = data
            var codec = 0
            if (zstd) {
                val compressed = com.github.luben.zstd.Zstd.compress(data, 3)
                if (compressed.size < data.size) {
                    stored = compressed
                    codec = 1
                }
            }
            val pad = ((16 - (rel % 16)) % 16).toInt()
            if (pad > 0) {
                blob.write(ByteArray(pad))
                rel += pad
            }
            fileCodecs[i] = codec
            fileExtentOffsets[i] = blobOffset + rel
            fileExtentSizes[i] = stored.size.toLong()
            blob.write(stored)
            rel += stored.size
        }
        val blobBytes = blob.toByteArray()

        val tocBuf = ByteBuffer.allocate(tocSize.toInt()).order(ByteOrder.LITTLE_ENDIAN)
        tocBuf.put(0, 'T'.code.toByte())
        tocBuf.put(1, 'O'.code.toByte())
        tocBuf.put(2, 'C'.code.toByte())
        tocBuf.put(3, 1)
        tocBuf.putInt(4, packages.size)
        tocBuf.putLong(8, dirCount.toLong())
        tocBuf.putLong(0x10, fileCount.toLong())
        tocBuf.putLong(0x18, poolOff)
        tocBuf.putLong(0x20, poolBytes.size.toLong())

        for ((i, pkg) in packages.withIndex()) {
            val base = (pkgStart + i * 0x40L).toInt()
            tocBuf.putLong(base, pkg.titleId)
            tocBuf.putInt(base + 8, roots[i].index)
            tocBuf.putInt(base + 0xC, exeNodes[i]?.index ?: NO_DIR)
            tocBuf.putInt(base + 0x10, romNodes[i]?.index ?: NO_DIR)
            tocBuf.putInt(base + 0x14, pkg.version)
            tocBuf.put(base + 0x18, pkg.kind.toByte())
            tocBuf.put(base + 0x19, pkg.flags.toByte())
            tocBuf.putLong(base + 0x20, metaOffsets[i])
            tocBuf.putInt(base + 0x28, metaSizes[i])
        }
        // Spec name offsets are pool-relative; tocRelativeNames emits the TOC-relative
        // variant some writers produce, to prove the parser accepts both.
        fun writtenNameOff(poolRelative: Int): Int = if (tocRelativeNames) (poolOff + poolRelative).toInt() else poolRelative
        for (i in 0 until dirCount) {
            val base = (dirStart + i * 0x18L).toInt()
            tocBuf.putInt(base, writtenNameOff(dirNames[i].first))
            tocBuf.putInt(base + 4, dirNames[i].second)
            tocBuf.putInt(base + 8, dirFirst[i])
            tocBuf.putInt(base + 0xC, dirChildCount[i])
        }
        for (i in 0 until fileCount) {
            val base = (fileStart + i * 0x50L).toInt()
            tocBuf.putInt(base, writtenNameOff(fileNames[i].first))
            tocBuf.putInt(base + 4, fileNames[i].second)
            tocBuf.putLong(base + 8, fileSizes[i])
            tocBuf.putLong(base + 0x10, fileExtentOffsets[i])
            tocBuf.putLong(base + 0x18, fileExtentSizes[i])
            for (b in 0 until 32) tocBuf.put(base + 0x20 + b, fileHashes[i]!![b])
            tocBuf.put(base + 0x40, fileCodecs[i].toByte())
            tocBuf.put(base + 0x41, 0)
        }
        for ((i, id) in childSlots.withIndex()) {
            tocBuf.putInt((childrenStart + i * 4L).toInt(), id)
        }
        val toc = tocBuf.array()
        System.arraycopy(poolBytes, 0, toc, poolOff.toInt(), poolBytes.size)

        val total = (blobOffset + blobBytes.size).toInt()
        val out = ByteArray(total)
        "NUP\u0001".toByteArray(Charsets.ISO_8859_1).copyInto(out, 0)
        val sb = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
        sb.putShort(4, 0x80.toShort())
        sb.putShort(6, 1.toShort())
        sb.putLong(8, tocOffset)
        sb.putLong(0x10, tocSize)
        MessageDigest.getInstance("SHA-256").digest(toc).copyInto(out, 0x18)
        ByteArray(16) { (0x40 + it).toByte() }.copyInto(out, 0x50)
        sb.putLong(0x38, blobOffset)
        sb.putLong(0x40, total.toLong())
        sb.putInt(0x48, packages.size)
        sb.putInt(0x4C, 0)
        System.arraycopy(toc, 0, out, tocOffset.toInt(), toc.size)
        System.arraycopy(metaOut.toByteArray(), 0, out, tocEnd.toInt(), metaOut.size())
        System.arraycopy(blobBytes, 0, out, blobOffset.toInt(), blobBytes.size)

        return Built(
            bytes = out,
            fileRecordOffsets = IntArray(fileCount) { (tocOffset + fileStart + it * 0x50L).toInt() },
            blobOffset = blobOffset,
            tocOffset = tocOffset.toInt(),
            tocSize = tocSize.toInt(),
            dirRecordOffsets = IntArray(dirCount) { (tocOffset + dirStart + it * 0x18L).toInt() },
            packageRecordOffsets = IntArray(packages.size) { (tocOffset + pkgStart + it * 0x40L).toInt() },
            childrenOffset = (tocOffset + childrenStart).toInt(),
            stringPoolOffset = tocOffset + poolOff,
            stringPoolSize = poolBytes.size,
        )
    }
}
