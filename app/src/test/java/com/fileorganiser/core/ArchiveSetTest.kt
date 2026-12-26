package com.fileorganiser.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class ArchiveSetTest {
    private fun find(vararg names: String) = ArchiveFinder.find(names.map { ScannedFile(listOf("d"), it, 10, it) })

    @Test
    fun recognisesEveryKind() {
        val found = find("a.zip", "b.7Z", "c.rar", "d.tar", "e.tar.gz", "f.tgz", "g.iso.gz", "h.tar.xz", "i.bin.zst", "game.chd", "x.txt", "y.r00")
        assertEquals(listOf("a", "b", "c", "d", "e", "f", "g.iso", "h", "i.bin"), found.map { it.title })
        assertEquals(listOf("ZIP", "7Z", "RAR", "TAR", "TAR", "TAR", "GZ", "TAR", "ZST"), found.map { it.format })
        assertEquals(listOf("g.iso", "i.bin"), found.filter { it.isSingleFile }.map { it.title })
    }

    @Test
    fun joinsPartsInOrder() {
        val rar = find("G.part10.rar", *(1..9).map { "G.part0$it.rar" }.toTypedArray()).single()
        assertEquals(10, rar.volumes.size)
        assertEquals("G.part10.rar", rar.volumes.last().name)
        assertNull(rar.problem)
        assertEquals(listOf("G.rar", "G.r00", "G.r01"), find("G.r01", "G.rar", "G.r00").single().volumes.map { it.name })
        assertEquals(listOf("G.7z.001", "G.7z.002"), find("G.7z.002", "G.7z.001").single().volumes.map { it.name })
    }

    @Test
    fun noticesMissingParts() {
        assertEquals("Part 1 is missing", find("G.part2.rar", "G.part3.rar").single().problem)
        assertEquals("Part 2 is missing", find("G.zip.001", "G.zip.003").single().problem)
        assertEquals("Part .r01 is missing", find("G.rar", "G.r00", "G.r02").single().problem)
        assertEquals(false, find("G.zip", "G.z01").single().problem == null)
    }

    @Test
    fun namesStayInsideTheFolder() {
        assertEquals(listOf("a", "b_.bin"), ArchiveFinder.safePath("./a//b?.bin"))
        assertEquals(listOf("etc", "x"), ArchiveFinder.safePath("/etc/x"))
        assertEquals(listOf("C_", "x"), ArchiveFinder.safePath("C:\\x"))
        assertNull(ArchiveFinder.safePath("./"))
        for (bad in listOf("../x", "a/../../x", "a\\..\\x")) {
            assertThrows(ConversionException::class.java) { ArchiveFinder.safePath(bad) }
        }
    }
}
