package com.tvfileserver.server

import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import java.io.File
import java.nio.file.Files

class FileRepositorySecurityTest {
    private lateinit var tempDir: File
    private lateinit var repo: FileRepository

    @Before
    fun setUp() {
        tempDir = Files.createTempDirectory("tvfs-repo-test").toFile()
        repo = FileRepository(tempDir)
    }

    @After
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    @Test
    fun blocksPathTraversalAttempts() {
        val secret = File(tempDir.parentFile, "secret.txt")
        secret.writeText("do-not-read")
        try {
            assertNull(repo.resolveSafeExistingFile("../secret.txt"))
            assertNull(repo.resolveSafeExistingFile("..\\secret.txt"))
            assertNull(repo.resolveSafeExistingFile("/etc/passwd"))
            assertFalse(repo.deleteFile("../secret.txt"))
            assertTrue(secret.exists())
        } finally {
            secret.delete()
        }
    }

    @Test
    fun deduplicatesRepeatedFileNames() {
        val t1 = repo.createTempFile().apply { writeText("v1") }
        val f1 = repo.commitTempFile(t1, "demo.apk")
        assertEquals("demo.apk", f1.name)

        val t2 = repo.createTempFile().apply { writeText("v2") }
        val f2 = repo.commitTempFile(t2, "demo.apk")
        assertEquals("demo (1).apk", f2.name)

        val t3 = repo.createTempFile().apply { writeText("v3") }
        val f3 = repo.commitTempFile(t3, "demo.apk")
        assertEquals("demo (2).apk", f3.name)
    }

    @Test
    fun detectsMisnamedApkVariants() {
        assertEquals("kodi.apk", FileRepository.detectMisnamedApkTarget("kodi.apk.1"))
        assertEquals("my_tv.APK", FileRepository.detectMisnamedApkTarget("my_tv.APK.bak"))
        assertEquals("demo.apk", FileRepository.detectMisnamedApkTarget("demo.apk.bin"))
        assertNull(FileRepository.detectMisnamedApkTarget("demo.apk"))
        assertNull(FileRepository.detectMisnamedApkTarget("movie.mp4"))
    }

    @Test
    fun sanitizesDangerousFileNames() {
        assertEquals("app.apk", FileRepository.sanitizeFileName("../../evil/app.apk"))
        assertEquals("app.apk", FileRepository.sanitizeFileName("C:\\Users\\a\\app.apk"))
        assertEquals("a.b.apk", FileRepository.sanitizeFileName("a..b.apk"))
        assertNull(FileRepository.sanitizeFileName(".."))
        assertNull(FileRepository.sanitizeFileName("   "))
    }

    @Test
    fun hidesTempFilesAndCleansOnInit() {
        val stalePart = repo.createTempFile().apply { writeText("partial") }
        assertTrue(stalePart.exists())
        val repo2 = FileRepository(tempDir)
        assertFalse(stalePart.exists())
        assertTrue(repo2.listFiles().isEmpty())
    }
}
