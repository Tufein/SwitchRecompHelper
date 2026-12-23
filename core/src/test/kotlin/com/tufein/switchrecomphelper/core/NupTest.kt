package com.tufein.switchrecomphelper.core

import com.tufein.switchrecomphelper.core.fs.Nso
import com.tufein.switchrecomphelper.core.fs.Nup
import com.tufein.switchrecomphelper.core.io.ByteArraySource
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class NupTest {
    private val baseId = 0x0100AABBCCDD0000L

    private fun extract(
        file: ByteArray,
        options: ExtractOptions = ExtractOptions(),
        listener: ProgressListener = object : ProgressListener {},
        keys: KeySet = KeySet.parse(""),
        sink: MemorySink = MemorySink(),
    ): Pair<MemorySink, ExtractionResult> {
        val result = SwitchExtractor(keys).extract(ByteArraySource(file), sink, options, listener)
        return sink to result
    }

    private fun hex(id: Long) = "%016x".format(id)

    @Test
    fun basePackageExtractsNestedExeFsRomFsAndEmptyFile() {
        val exefs = linkedMapOf(
            "main" to ByteArray(1234) { it.toByte() },
            "sub/nested.bin" to "nested".toByteArray(),
        )
        val romfs = linkedMapOf(
            "a.txt" to "hello".toByteArray(),
            "dir/deep/data.bin" to ByteArray(70_000) { (it * 7).toByte() },
            "dir/empty" to ByteArray(0),
        )
        val built = TestNup.build(listOf(TestNup.Pkg(baseId, exefs = exefs, romfs = romfs, meta = "meta".toByteArray())))
        val (sink, result) = extract(built.bytes)
        val id = hex(baseId)
        for ((n, d) in exefs) assertContentEquals(d, sink.bytes("$id/exefs/$n"), n)
        for ((n, d) in romfs) assertContentEquals(d, sink.bytes("$id/romfs/$n"), n)
        assertTrue(sink.files.containsKey("$id/${RecompInfo.FILE_NAME}"))
        assertEquals(1, result.titles.size)
        assertEquals(baseId, result.titles.single().programId)
        assertEquals(exefs.size, result.titles.single().exeFsFiles)
        assertEquals(romfs.size, result.titles.single().romFsFiles)
        assertTrue(!result.titles.single().updateApplied)
    }

    @Test
    fun zstdCompressedMultiMibFilesAreStreamedAndExtracted() {
        val big = ByteArray(6 * 1024 * 1024 + 77) { (it / 64 % 7).toByte() }
        val random = ByteArray(300_000).also { Random(4).nextBytes(it) }
        val romfs = linkedMapOf("big.bin" to big, "random.bin" to random, "tiny" to byteArrayOf(1, 2, 3))
        val built = TestNup.build(listOf(TestNup.Pkg(baseId, romfs = romfs)), zstd = true)
        assertTrue(built.fileRecordOffsets.any { (built.bytes[it + 0x40].toInt() and 0xFF) == 1 }, "fixture should contain zstd files")
        val (sink, _) = extract(built.bytes)
        val id = hex(baseId)
        for ((n, d) in romfs) assertContentEquals(d, sink.bytes("$id/romfs/$n"), n)
    }

    @Test
    fun extractionNeedsNoKeys() {
        val built = TestNup.build(listOf(TestNup.Pkg(baseId, romfs = mapOf("file" to "data".toByteArray()))))
        val (sink, _) = extract(built.bytes, keys = KeySet.parse(""))
        assertContentEquals("data".toByteArray(), sink.bytes("${hex(baseId)}/romfs/file"))
    }

    @Test
    fun packagesGetSeparateFoldersAndDoNotOverwrite() {
        val updateBitId = baseId or 0x800L
        val dlcId = 0x0100AABBCCDD1001L
        val packages = listOf(
            TestNup.Pkg(baseId, kind = 0, version = 0x10000, romfs = mapOf("base.txt" to "base".toByteArray())),
            TestNup.Pkg(baseId, kind = 1, version = 0x20000, romfs = mapOf("upd.txt" to "upd".toByteArray())),
            TestNup.Pkg(baseId, kind = 1, version = 0x30000, romfs = mapOf("upd2.txt" to "upd2".toByteArray())),
            TestNup.Pkg(updateBitId, kind = 1, version = 0x40000, romfs = mapOf("upd3.txt" to "upd3".toByteArray())),
            TestNup.Pkg(dlcId, kind = 2, version = 0x10000, romfs = mapOf("dlc.txt" to "dlc".toByteArray())),
        )
        val built = TestNup.build(packages)
        val (sink, result) = extract(built.bytes)
        if (result.titles.size != 5) error("expected 5 packages")
        val folders = result.titles.map { it.folder }
        assertEquals(folders.size, folders.toSet().size, folders.toString())
        assertEquals(hex(baseId), folders[0])
        assertEquals("${hex(baseId)}_update", folders[1])
        assertEquals("${hex(baseId)}_update_v30000", folders[2])
        assertEquals(hex(updateBitId), folders[3])
        assertEquals(hex(dlcId), folders[4])
        assertContentEquals("base".toByteArray(), sink.bytes("${folders[0]}/romfs/base.txt"))
        assertContentEquals("upd".toByteArray(), sink.bytes("${folders[1]}/romfs/upd.txt"))
        assertContentEquals("upd2".toByteArray(), sink.bytes("${folders[2]}/romfs/upd2.txt"))
        assertContentEquals("upd3".toByteArray(), sink.bytes("${folders[3]}/romfs/upd3.txt"))
        assertContentEquals("dlc".toByteArray(), sink.bytes("${folders[4]}/romfs/dlc.txt"))
    }

    @Test
    fun standaloneUpdateIsStillExtractedWithNote() {
        val built = TestNup.build(
            listOf(
                TestNup.Pkg(
                    baseId, kind = 1, flags = 1,
                    exefs = mapOf("main" to "code".toByteArray()),
                    romfs = mapOf("x" to "y".toByteArray()),
                ),
            ),
        )
        val msgs = ArrayList<String>()
        val l = object : ProgressListener {
            override fun status(message: String) { msgs.add(message) }
        }
        val (sink, result) = extract(built.bytes, listener = l)
        assertContentEquals("code".toByteArray(), sink.bytes("${hex(baseId)}/exefs/main"))
        assertContentEquals("y".toByteArray(), sink.bytes("${hex(baseId)}/romfs/x"))
        assertEquals(1, result.titles.size)
        assertTrue(msgs.any { "standalone" in it }, msgs.toString())
    }

    @Test
    fun optionsSelectParts() {
        val built = TestNup.build(
            listOf(
                TestNup.Pkg(
                    baseId,
                    exefs = mapOf("main" to "code".toByteArray()),
                    romfs = mapOf("a.txt" to "hi".toByteArray()),
                ),
            ),
        )
        val (romOnly, _) = extract(built.bytes, ExtractOptions(exeFs = false, romFs = true))
        assertTrue(romOnly.files.keys.all { "/romfs/" in it }, romOnly.files.keys.toString())
        assertContentEquals("hi".toByteArray(), romOnly.bytes("${hex(baseId)}/romfs/a.txt"))

        val (exeOnly, _) = extract(built.bytes, ExtractOptions(exeFs = true, romFs = false))
        assertTrue(exeOnly.files.keys.all { "/exefs/" in it || it.endsWith("/${RecompInfo.FILE_NAME}") }, exeOnly.files.keys.toString())
        assertContentEquals("code".toByteArray(), exeOnly.bytes("${hex(baseId)}/exefs/main"))
    }

    @Test
    fun nsoInExeFsGetsUncompressedCopyAndRecompInfo() {
        val rnd = Random(22)
        val text = ByteArray(20_000) { (it / 32 % 13).toByte() }
        val ro = ByteArray(3000) { 'A'.code.toByte() } + ByteArray(200).also(rnd::nextBytes)
        val data = ByteArray(777).also(rnd::nextBytes)
        val mainNso = TestNso.build(text, ro, data)
        val nodm = ByteArray(100).also(rnd::nextBytes)
        val exefs = linkedMapOf("main" to mainNso, "main.npdm" to nodm)
        val built = TestNup.build(listOf(TestNup.Pkg(baseId, exefs = exefs, romfs = mapOf("a.txt" to "hi".toByteArray()))))
        val (sink, result) = extract(built.bytes)
        val id = hex(baseId)
        assertContentEquals(mainNso, sink.bytes("$id/exefs/main"))
        val uncompressed = Nso.decompress(ByteArraySource(mainNso), Nso.parseHeader(ByteArraySource(mainNso))).bytes
        assertContentEquals(uncompressed, sink.bytes("$id/exefs_uncompressed/main"))
        assertEquals(1, result.titles.single().uncompressedNsoFiles)
        val toml = String(sink.bytes("$id/${RecompInfo.FILE_NAME}"))
        assertTrue("program_id = \"$id\"" in toml, toml)
        assertTrue("build_id = \"${TestNso.buildId.toHex().uppercase()}\"" in toml, toml)
        assertTrue("segment_hashes_checked = [true, true, true]" in toml, toml)
    }

    @Test
    fun tocHashMismatchIsRejected() {
        val built = TestNup.build(listOf(TestNup.Pkg(baseId, romfs = mapOf("a" to "b".toByteArray()))))
        val bad = built.bytes.copyOf().also { it[0x18] = (it[0x18].toInt() xor 1).toByte() }
        val e = assertFailsWith<SwitchFormatException> { extract(bad) }
        assertTrue("NUP TOC SHA-256" in e.message!!, e.message)
    }

    @Test
    fun truncatedFileIsRejected() {
        val built = TestNup.build(listOf(TestNup.Pkg(baseId, romfs = mapOf("a" to "hello".toByteArray()))))
        val e = assertFailsWith<SwitchFormatException> { extract(built.bytes.copyOf(built.bytes.size - 5)) }
        assertTrue("truncated" in e.message!!, e.message)
    }

    @Test
    fun unknownCodecIsRejected() {
        val built = TestNup.build(listOf(TestNup.Pkg(baseId, romfs = mapOf("a" to "hello".toByteArray()))))
        val patched = built.bytes.copyOf().also { it[built.fileRecordOffsets[0] + 0x40] = 2 }
        val e = assertFailsWith<SwitchFormatException> { extract(built.resign(patched)) }
        assertTrue("codec" in e.message!!, e.message)
    }

    @Test
    fun fileHashMismatchFailsByDefaultButNotWhenVerificationIsOff() {
        val data = "integrity is important".toByteArray()
        val built = TestNup.build(listOf(TestNup.Pkg(baseId, romfs = mapOf("f.bin" to data))))
        val extent = ByteBuffer.wrap(built.bytes).order(ByteOrder.LITTLE_ENDIAN)
            .getLong(built.fileRecordOffsets[0] + 0x10).toInt()
        val corrupt = built.bytes.copyOf().also { it[extent] = (it[extent].toInt() xor 1).toByte() }
        val e = assertFailsWith<SwitchFormatException> { extract(corrupt) }
        assertTrue("damaged" in e.message!! && "SHA-256" in e.message!!, e.message)
        val (sink, _) = extract(corrupt, ExtractOptions(verifyHashes = false))
        val expected = corrupt.copyOfRange(extent, extent + data.size)
        assertContentEquals(expected, sink.bytes("${hex(baseId)}/romfs/f.bin"))
    }

    @Test
    fun unsafeNameIsRejected() {
        val built = TestNup.build(listOf(TestNup.Pkg(baseId, romfs = mapOf("../x" to "evil".toByteArray()))))
        val e = assertFailsWith<SwitchFormatException> { extract(built.bytes) }
        assertTrue("unsafe" in e.message!!, e.message)
    }

    @Test
    fun directoryCycleIsRejected() {
        val built = TestNup.build(listOf(TestNup.Pkg(baseId, romfs = mapOf("a.txt" to "hi".toByteArray()))))
        val patched = built.bytes.copyOf()
        val bb = ByteBuffer.wrap(patched).order(ByteOrder.LITTLE_ENDIAN)
        val romfsDir = bb.getInt(built.packageRecordOffsets[0] + 0x10)
        val firstChild = bb.getInt(built.dirRecordOffsets[romfsDir] + 8)
        bb.putInt(built.childrenOffset + firstChild * 4, romfsDir) // romfs is its own child
        val e = assertFailsWith<SwitchFormatException> { extract(built.resign(patched)) }
        assertTrue("loop" in e.message!!, e.message)
    }

    @Test
    fun extentOutsideFileIsRejected() {
        val built = TestNup.build(listOf(TestNup.Pkg(baseId, romfs = mapOf("a" to "hello".toByteArray()))))
        val badOffset = ((built.bytes.size + 15) / 16 * 16).toLong()
        val patched = built.bytes.copyOf()
        ByteBuffer.wrap(patched).order(ByteOrder.LITTLE_ENDIAN).putLong(built.fileRecordOffsets[0] + 0x10, badOffset)
        val e = assertFailsWith<SwitchFormatException> { extract(built.resign(patched)) }
        assertTrue("outside" in e.message!!, e.message)
    }

    @Test
    fun packageWithOnlyDataOrNothingGivesClearError() {
        val dataOnly = TestNup.build(
            listOf(TestNup.Pkg(baseId, exefs = null, romfs = null, data = mapOf("d.bin" to "d".toByteArray()))),
        )
        val e1 = assertFailsWith<SwitchFormatException> { extract(dataOnly.bytes) }
        assertTrue("NUP" in e1.message!! && "ExeFS or RomFS" in e1.message!!, e1.message)
        val nothing = TestNup.build(listOf(TestNup.Pkg(baseId)))
        val e2 = assertFailsWith<SwitchFormatException> { extract(nothing.bytes) }
        assertTrue("NUP" in e2.message!! && "ExeFS or RomFS" in e2.message!!, e2.message)
    }

    @Test
    fun nonNupFallsBackToXciOrNspPath() {
        val e = assertFailsWith<SwitchFormatException> {
            extract(ByteArray(0x400), keys = KeySet.parse(""))
        }
        assertTrue("header_key" in e.message!!, e.message)
    }

    @Test
    fun nupUsesNoFrameworkMethodsNewerThanMinSdk() {
        // ByteBuffer.get(int, byte[]) is Android API 35+ (minSdk 26): a NoSuchMethodError there
        // crashes extraction on Android <15 and is not caught by catch(Exception). JVM tests
        // cannot catch it (JDK 17 has the method), so scan the emitted bytecode instead.
        val forbidden = "(I[B)Ljava/nio/ByteBuffer;"
        for (name in listOf("Nup.class", "Nup\$Companion.class")) {
            val path = "/com/tufein/switchrecomphelper/core/fs/$name"
            val bytes = Nup::class.java.getResourceAsStream(path)?.readBytes()
                ?: error("missing test resource $path")
            val text = String(bytes, Charsets.ISO_8859_1)
            assertFalse(text.contains(forbidden), "$name uses ByteBuffer.get(int, byte[]) (API 35+)")
        }
    }

    @Test
    fun emptyRootDirNameAndTocRelativeNameOffsetsAreAccepted() {
        // Real producers (reference packer, Lichii) give the root dir an empty name
        // (len 0); rejecting len 0 was the v0.8.1 real-world failure.
        val built = TestNup.build(listOf(TestNup.Pkg(baseId, romfs = mapOf("a.txt" to "hello".toByteArray()))))
        val bb = ByteBuffer.wrap(built.bytes).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(0, bb.getInt(built.dirRecordOffsets[0] + 4), "root dir name length")
        val (sink, _) = extract(built.bytes)
        assertContentEquals("hello".toByteArray(), sink.bytes("${hex(baseId)}/romfs/a.txt"))

        // Writers that store name offsets relative to the TOC start instead of the
        // string pool must also read back.
        val tocRelative = TestNup.build(
            listOf(TestNup.Pkg(baseId, romfs = mapOf("a.txt" to "hello".toByteArray()))),
            tocRelativeNames = true,
        )
        val (sink2, _) = extract(tocRelative.bytes)
        assertContentEquals("hello".toByteArray(), sink2.bytes("${hex(baseId)}/romfs/a.txt"))
    }

    @Test
    fun sharedSubdirectoryIsListedUnderBothParents() {
        val exefs = linkedMapOf("a/f.txt" to "shared".toByteArray(), "b/g.txt" to "gee".toByteArray())
        val built = TestNup.build(listOf(TestNup.Pkg(baseId, exefs = exefs)))
        val patched = built.bytes.copyOf()
        val bb = ByteBuffer.wrap(patched).order(ByteOrder.LITTLE_ENDIAN)
        val exefsIdx = bb.getInt(built.packageRecordOffsets[0] + 0xC)
        val exefsRec = built.dirRecordOffsets[exefsIdx]
        val first = bb.getInt(exefsRec + 8)
        val aIdx = bb.getInt(built.childrenOffset + first * 4)
        val bIdx = bb.getInt(built.childrenOffset + (first + 1) * 4)
        val bFirst = bb.getInt(built.dirRecordOffsets[bIdx] + 8)
        bb.putInt(built.childrenOffset + bFirst * 4, aIdx) // b's child is now directory a (shared, not a cycle)
        val (sink, _) = extract(built.resign(patched))
        assertContentEquals("shared".toByteArray(), sink.bytes("${hex(baseId)}/exefs/a/f.txt"))
        assertContentEquals("shared".toByteArray(), sink.bytes("${hex(baseId)}/exefs/b/a/f.txt"))
    }

    @Test
    fun cancellationStopsNupExtraction() {
        val built = TestNup.build(listOf(TestNup.Pkg(baseId, romfs = mapOf("a" to "b".toByteArray()))))
        val l = object : ProgressListener {
            override val cancelled = true
        }
        assertFailsWith<ExtractionCancelledException> { extract(built.bytes, listener = l) }
    }
}
