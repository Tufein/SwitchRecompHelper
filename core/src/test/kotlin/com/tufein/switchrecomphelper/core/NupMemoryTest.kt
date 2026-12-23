package com.tufein.switchrecomphelper.core

import com.tufein.switchrecomphelper.core.io.ByteArraySource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class NupMemoryTest {
    @Test
    fun manyZstdFilesExtractWithinConstrainedHeap() {
        // Regression: planning created a ZstdStreamSource per file, each eagerly allocating a
        // 1 MiB skip buffer and never closing its stream, so ~1000 compressed files OOMed.
        // Core tests run with maxHeapSize 256m (core/build.gradle.kts); this passed after the fix.
        val baseId = 0x0100AABBCCDD0000L
        val data = ByteArray(4096) { (it / 16 % 11).toByte() }
        val romfs = LinkedHashMap<String, ByteArray>(1000)
        for (i in 0 until 1000) romfs["file%04d.bin".format(i)] = data
        val built = TestNup.build(listOf(TestNup.Pkg(baseId, romfs = romfs)), zstd = true)
        assertTrue(
            built.fileRecordOffsets.all { (built.bytes[it + 0x40].toInt() and 0xFF) == 1 },
            "fixture should contain only zstd files",
        )
        val sink = MemorySink()
        val result = SwitchExtractor(KeySet.parse("")).extract(ByteArraySource(built.bytes), sink, ExtractOptions())
        assertEquals(1000, result.titles.single().romFsFiles)
    }
}
