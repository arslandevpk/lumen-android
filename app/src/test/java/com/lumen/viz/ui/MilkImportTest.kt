package com.lumen.viz.ui

import org.junit.Assert.*
import org.junit.Test

class MilkImportTest {
    private val valid = "MILKDROP_PRESET_VERSION=201\r\n[preset00]\r\nfRating=3.0\r\n"

    @Test fun acceptsClassicAndShaderPresets() {
        assertEquals("", MilkImport.inspect("[preset00]\nzoom=1".toByteArray()))
        assertEquals("", MilkImport.inspect((valid+"warp_1=sampler_main + sampler_fc_blur1").toByteArray()))
        assertEquals("cloud", MilkImport.inspect((valid+"comp_1=sampler_cloud").toByteArray()))
    }

    @Test fun rejectsMalformedAndOverLimitInput() {
        for (data in listOf("hello", "[preset00]", valid+"\u0000", valid+"x".repeat(16385))) {
            assertThrows(IllegalArgumentException::class.java) { MilkImport.inspect(data.toByteArray()) }
        }
        assertThrows(IllegalArgumentException::class.java) {
            MilkImport.read(ByteArray(MilkImport.LIMIT + 1).inputStream())
        }
    }

    @Test fun identityDependsOnlyOnExactBytes() {
        val bytes = valid.toByteArray()
        assertEquals(MilkImport.id(bytes), MilkImport.id(MilkImport.read(bytes.inputStream())))
        assertNotEquals(MilkImport.id(bytes), MilkImport.id((valid+"zoom=2").toByteArray()))
    }

    @Test fun nestedZipReadsOnlyPresetsAndCleansUp() {
        val folder = java.nio.file.Files.createTempDirectory("milk-test").toFile()
        try {
            val zip = java.io.ByteArrayOutputStream()
            java.util.zip.ZipOutputStream(zip).use { stream ->
                for (name in listOf("album/A.MILK", "B.milk", "cover.jpg", "more.zip", "__MACOSX/._A.milk")) {
                    stream.putNextEntry(java.util.zip.ZipEntry(name))
                    stream.write(valid.toByteArray())
                    stream.closeEntry()
                }
            }
            val seen = mutableListOf<String>()
            MilkImport.archive(zip.toByteArray().inputStream(),folder,2) { name, read ->
                seen.add(name)
                assertArrayEquals(valid.toByteArray(),read())
            }
            assertEquals(listOf("A.MILK","B.milk"),seen)
            assertThrows(IllegalArgumentException::class.java) {
                MilkImport.archive(zip.toByteArray().inputStream(),folder,1) { _, _ -> fail() }
            }
            assertTrue(folder.listFiles().orEmpty().isEmpty())
        } finally { folder.deleteRecursively() }
    }
}
