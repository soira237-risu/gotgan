package com.quickfiles.app

import android.graphics.Bitmap
import android.graphics.Color
import android.media.ExifInterface
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import com.quickfiles.app.storage.*
import com.quickfiles.app.ui.ExplorerViewModel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/** Server photos served from memory, so the viewer's network paths run without a server or any file on the device. */
class ServerImageDeviceTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    private class Photos(private val id: String, count: Int, private val bytes: ByteArray = photo(600, 900)) : StorageProvider {
        @Volatile var offline = false
        val reads = AtomicInteger()
        val entries = List(count) { i -> FileEntry(StorageLocation(id, "photos/p$i.jpg"), "p$i.jpg", false, bytes.size.toLong(), 1_700_000_000_000, "\"v1\"") }
        private fun online() { if (offline) throw StorageException(StorageError.NETWORK, "연결이 끊겼습니다.") }
        override val capabilities = StorageCapabilities(rangedRead = true)
        override suspend fun list(location: StorageLocation) = entries
        override suspend fun stat(location: StorageLocation): FileEntry { online(); return entries.first { it.location == location } }
        override suspend fun openRead(location: StorageLocation) = openRead(location, 0, null)
        override suspend fun openRead(location: StorageLocation, offset: Long, expected: Revision?): ReadHandle {
            online(); reads.incrementAndGet()
            return ReadHandle(bytes.inputStream().apply { skip(offset) }, bytes.size - offset)
        }
    }

    private fun open(count: Int, bytes: ByteArray = photo(600, 900), block: (ExplorerViewModel, Photos) -> Unit) {
        val application = compose.activity.applicationContext as FixtureApplication
        val graph = AppGraph.get(compose.activity)
        val id = "photos-${UUID.randomUUID()}"
        val photos = Photos(id, count, bytes)
        val folder = StorageLocation(id, "photos")
        application.providers[id] = photos
        lateinit var model: ExplorerViewModel
        compose.waitUntil(15_000) { graph.workspace.state.value.ready }
        compose.runOnIdle {
            graph.workspace.activate(0); graph.workspace.split(false)
            model = ViewModelProvider(compose.activity).get("A", ExplorerViewModel::class.java); model.home()
        }
        compose.waitUntil(15_000) { model.state.value.profilesReady }
        try {
            compose.runOnIdle { model.navigate(folder) }
            compose.waitUntil(15_000) { model.state.value.entries.size == count && !model.state.value.loading }
            block(model, photos)
        } finally {
            compose.runOnIdle { model.closePreview(); model.home() }
            runBlocking { graph.dao.removeSaved("recent:${folder.key}"); photos.entries.forEach { graph.dao.removeSaved("opened:${it.location.key}") } }
            application.providers.remove(id)
        }
    }
    private fun shown() = compose.onAllNodesWithTag("image-gesture-surface").fetchSemanticsNodes()
        .any { it.config.getOrNull(SemanticsProperties.StateDescription) == "화면 맞춤" }

    /** The photo that failed is the one already selected; "다시 시도" must still load it. */
    @Test fun retryLoadsThePhotoThatFailed() = open(2) { model, photos ->
        photos.offline = true
        compose.runOnIdle { model.open(photos.entries[0]) }
        compose.waitUntil(20_000) { model.state.value.preview?.error != null }
        photos.offline = false
        compose.onNodeWithText("다시 시도").performClick()
        compose.waitUntil(15_000) { model.state.value.preview?.let { it.error == null && !it.loading } == true && shown() }
        assertEquals(photos.entries[0].id, model.state.value.preview?.entry?.id)
    }

    /** Moving through a server folder keeps the pager, the selected file and its counter together. */
    @Test fun swipingShowsTheNextServerPhoto() = open(6) { model, photos ->
        compose.runOnIdle { model.open(photos.entries[0]) }
        compose.waitUntil(15_000) { shown() }
        for (page in 1..3) {
            compose.onNodeWithTag("image-gesture-surface").performTouchInput { swipeLeft() }
            compose.waitUntil(15_000) { model.state.value.preview?.entry?.id == photos.entries[page].id && shown() }
            compose.onNodeWithText("${page + 1} / 6").assertExists()
        }
    }

    /** A camera stores a portrait shot as a landscape picture plus a turn; the dialog names the photo's own size, not the screen's. */
    @Test fun infoShowsThePhotosOwnResolution() {
        val file = File.createTempFile("turned", ".jpg", compose.activity.cacheDir)
        val turned = try {
            file.writeBytes(photo(3600, 2400))
            ExifInterface(file).apply { setAttribute(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_ROTATE_90.toString()); saveAttributes() }
            file.readBytes()
        } finally { file.delete() }
        open(1, turned) { model, photos ->
            compose.runOnIdle { model.open(photos.entries[0]) }
            compose.waitUntil(15_000) { shown() }
            compose.onNodeWithContentDescription("파일 정보").performClick()
            compose.waitUntil(15_000) { compose.onAllNodesWithText("해상도 · 2400 × 3600 px").fetchSemanticsNodes().isNotEmpty() }
        }
    }

    private companion object {
        fun photo(width: Int, height: Int): ByteArray = ByteArrayOutputStream().also { out ->
            Bitmap.createBitmap(width, height, Bitmap.Config.RGB_565).apply { eraseColor(Color.rgb(35, 85, 120)); compress(Bitmap.CompressFormat.JPEG, 90, out); recycle() }
        }.toByteArray()
    }
}
