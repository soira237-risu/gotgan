package com.quickfiles.baselineprofile

import android.content.ComponentName
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Environment
import androidx.benchmark.macro.MacrobenchmarkScope
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import java.io.File

const val TARGET = "com.quickfiles.app"

/** Folder the journeys browse: photos, documents and subfolders, as a camera or download folder looks. */
object Fixture {
    const val FOLDER = "Download/GotganBaseline"
    const val PHOTOS = 240
    const val FILES = 900
    const val FOLDERS = 30

    private val shell get() = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())

    /** Grants the permissions the app asks for at first launch, so no system screen covers the journeys. */
    fun grantApp() {
        shell.executeShellCommand("appops set --uid $TARGET MANAGE_EXTERNAL_STORAGE allow")
        shell.executeShellCommand("pm grant $TARGET android.permission.POST_NOTIFICATIONS")
    }

    /** Writes the folder once per device; later runs reuse it. */
    fun prepare() {
        grantApp()
        val self = InstrumentationRegistry.getInstrumentation().context.packageName
        shell.executeShellCommand("appops set --uid $self MANAGE_EXTERNAL_STORAGE allow")
        val root = File(Environment.getExternalStorageDirectory(), FOLDER)
        val done = File(root, ".complete")
        if (done.isFile) return
        root.deleteRecursively()
        check(root.mkdirs()) { "Cannot write $root; the test package needs all-files access." }
        val bitmap = Bitmap.createBitmap(1200, 1600, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        val paint = Paint().apply { textSize = 120f; color = Color.WHITE }
        repeat(PHOTOS) { index ->
            canvas.drawColor(Color.rgb(40 + index % 180, 70 + index % 60, 120))
            canvas.drawText("IMG $index", 80f, 800f, paint)
            File(root, "IMG_${20260101 + index}_${index.toString().padStart(4, '0')}.jpg").outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, 85, it) }
        }
        bitmap.recycle()
        repeat(FILES) { index ->
            val ext = listOf("txt", "pdf", "zip", "mp3", "docx")[index % 5]
            File(root, "document-$index.$ext").writeText("곳간 baseline fixture $index\n".repeat(1 + index % 20))
        }
        repeat(FOLDERS) { File(root, "folder-$it").mkdir() }
        done.writeText("ok")
    }

    /** A folder shortcut intent (FolderShortcuts.ACTION) that opens the fixture straight away. */
    fun openIntent(): Intent = Intent("com.quickfiles.app.OPEN_FOLDER")
        .setComponent(ComponentName(TARGET, "$TARGET.MainActivity"))
        .putExtra("location", """{"source":"phone","path":"$FOLDER"}""")
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP)
}

/** Waits for the first screen: the dock is drawn once the workspace is composed. */
fun MacrobenchmarkScope.awaitHome() {
    device.wait(Until.hasObject(By.pkg(TARGET).depth(0)), 10_000)
    device.waitForIdle()
}

/** Opens the fixture folder and waits for its first rows. */
fun MacrobenchmarkScope.openFixture() {
    startActivityAndWait(Fixture.openIntent())
    check(device.wait(Until.hasObject(By.textStartsWith("folder-")), 15_000)) { "The fixture folder did not open." }
}

/** Flings the folder down and back up, as browsing a long folder does. */
fun MacrobenchmarkScope.scrollFolder(flings: Int = 4) {
    val list = device.findObject(By.scrollable(true)) ?: error("No scrollable folder list on screen.")
    // Keep away from the system gesture areas and the dock at the bottom.
    list.setGestureMargins(0, device.displayHeight / 8, 0, device.displayHeight / 4)
    repeat(flings) { list.fling(Direction.DOWN); device.waitForIdle() }
    repeat(flings) { list.fling(Direction.UP); device.waitForIdle() }
}

/** Opens a photo in the viewer and returns to the folder. */
fun MacrobenchmarkScope.openPhotoAndBack() {
    val photo = device.findObject(By.textStartsWith("IMG_")) ?: return
    photo.click()
    device.wait(Until.gone(By.textStartsWith("folder-")), 5_000)
    device.waitForIdle()
    device.pressBack()
    device.wait(Until.hasObject(By.textStartsWith("folder-")), 5_000)
}
