package com.stash.data.download.files

import android.content.ContentResolver
import android.content.Context
import android.content.UriPermission
import android.net.Uri
import com.stash.core.data.db.dao.TrackDao
import com.stash.core.data.prefs.LibraryLayout
import com.stash.core.data.prefs.StoragePreference
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/**
 * Regression tests for #1120: adoption must see the default internal
 * library (no SAF tree configured) and must report a lost SAF grant
 * instead of silently adopting nothing.
 */
class AdoptExistingFilesIndexTest {

    @get:Rule val tmp = TemporaryFolder()

    private val context = mockk<Context>(relaxed = true)
    private val storagePreference = mockk<StoragePreference>()
    private val trackDao = mockk<TrackDao>(relaxed = true)
    private lateinit var filesDir: File

    @Before
    fun setUp() {
        filesDir = tmp.newFolder("files")
        every { context.filesDir } returns filesDir
        every { context.cacheDir } returns tmp.newFolder("cache")
        every { storagePreference.libraryLayout } returns flowOf(LibraryLayout.ARTIST_ALBUM)
    }

    private fun organizer() = FileOrganizer(context, storagePreference, trackDao)

    @Test
    fun `internal library is indexed when no SAF tree is configured`() = runTest {
        every { storagePreference.externalTreeUri } returns flowOf(null)
        val track = File(filesDir, "music/evanescence/synthesis/lacrymosa.flac")
        track.parentFile!!.mkdirs()
        track.writeText("audio")

        val result = organizer().buildAdoptionIndex()

        val ready = result as FileOrganizer.AdoptionIndexResult.Ready
        assertTrue(ready.internal)
        val match = organizer().resolveInLibraryIndex(
            ready.index, LibraryLayout.ARTIST_ALBUM, "Evanescence", "Synthesis", "Lacrymosa",
        )
        assertEquals(track.absolutePath, match?.path)
        assertEquals(5L, match?.length)
    }

    @Test
    fun `configured SAF tree without persisted grant is inaccessible, not empty`() = runTest {
        val treeUri = mockk<Uri>()
        every { storagePreference.externalTreeUri } returns flowOf(treeUri)
        val resolver = mockk<ContentResolver>()
        every { context.contentResolver } returns resolver
        every { resolver.persistedUriPermissions } returns emptyList<UriPermission>()

        val result = organizer().buildAdoptionIndex()

        assertEquals(FileOrganizer.AdoptionIndexResult.TreeInaccessible, result)
    }

    @Test
    fun `internal index of missing root is empty and matches nothing`() {
        val index = FileOrganizer.indexInternalFiles(File(tmp.root, "nope"))
        assertTrue(index.byDirKey.isEmpty())
        assertNull(
            FileOrganizer.resolveInLibraryIndex(
                index, LibraryLayout.ARTIST_ALBUM, "Evanescence", "Synthesis", "Lacrymosa",
                null, listOf("flac"),
            ),
        )
    }
}
