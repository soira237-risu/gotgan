package com.quickfiles.app

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Environment
import android.util.Base64
import android.util.Log
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.result.contract.ActivityResultContracts
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File

/** Temporary probe: where does Gotgan show up when another app asks for a file? Not meant to be merged. */
class PickerProbeDeviceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private val automation = instrumentation.uiAutomation

    private fun log(line: String) = Log.i("PROBE", line).let { }

    private fun nodes(): List<AccessibilityNodeInfo> {
        val found = ArrayList<AccessibilityNodeInfo>()
        fun walk(node: AccessibilityNodeInfo?) { node ?: return; found += node; for (i in 0 until node.childCount) walk(node.getChild(i)) }
        walk(automation.rootInActiveWindow)
        return found
    }
    private fun labels() = nodes().mapNotNull { (it.text ?: it.contentDescription)?.toString()?.takeIf(String::isNotBlank) }
    private fun find(label: String, timeoutMs: Long = 20_000): AccessibilityNodeInfo {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            nodes().firstOrNull { it.text?.toString() == label || it.contentDescription?.toString() == label }?.let { return it }
            Thread.sleep(200)
        }
        shot("missing-${System.currentTimeMillis()}")
        throw AssertionError("no '$label' among ${labels()}")
    }
    private fun tap(node: AccessibilityNodeInfo) {
        val r = Rect().also(node::getBoundsInScreen)
        automation.executeShellCommand("input tap ${r.centerX()} ${r.centerY()}").close()
    }
    private fun shot(name: String) {
        Thread.sleep(1500)
        val full = automation.takeScreenshot() ?: return
        val small = Bitmap.createScaledBitmap(full, 360, full.height * 360 / full.width, true)
        val bytes = ByteArrayOutputStream().also { small.compress(Bitmap.CompressFormat.JPEG, 60, it) }.toByteArray()
        Base64.encodeToString(bytes, Base64.NO_WRAP).chunked(3000).forEachIndexed { i, part -> Log.i("SHOT", "$name ${"%03d".format(i)} $part") }
        log("$name labels=${labels()}")
    }

    @Test fun anyFile() = probe("*/*", "any")
    @Test fun imagesOnly() = probe("image/*", "img")

    private fun probe(type: String, tag: String) {
        val pick = Intent(Intent.ACTION_GET_CONTENT).setType(type).addCategory(Intent.CATEGORY_OPENABLE)
        context.packageManager.queryIntentActivities(pick, 0).forEach {
            log("$tag handler ${it.activityInfo.packageName}/${it.activityInfo.name} priority=${it.priority} default=${it.isDefault}")
        }
        context.startActivity(Intent.createChooser(pick, "probe").putExtra("android.intent.extra.AUTO_LAUNCH_SINGLE_CHOICE", false).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        Thread.sleep(4000)
        shot("$tag-1-chooser")
        automation.performGlobalAction(android.accessibilityservice.AccessibilityService.GLOBAL_ACTION_BACK)
        Thread.sleep(2000)

        @Suppress("DEPRECATION")
        val file = File(Environment.getExternalStorageDirectory(), "0-pick-me.png")
        Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply { eraseColor(-0x10000) }.let { bitmap -> file.outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) } }
        var result: Pair<Int, Intent?>? = null
        try {
            ActivityScenario.launch(MainActivity::class.java).use { host ->
                host.onActivity { activity ->
                    activity.activityResultRegistry.register("probe", ActivityResultContracts.StartActivityForResult()) { result = it.resultCode to it.data }.launch(pick)
                }
                Thread.sleep(4000)
                shot("$tag-2-picker")
                if (labels().none { it == "Show roots" }) {
                    // The photo picker takes image requests; its menu leads back to the system file picker.
                    tap(find("More options"))
                    Thread.sleep(1500)
                    shot("$tag-2b-menu")
                    tap(nodes().first { (it.text ?: it.contentDescription)?.toString()?.startsWith("Browse") == true })
                    Thread.sleep(4000)
                    shot("$tag-2c-browse")
                }
                tap(find("Show roots"))
                Thread.sleep(1500)
                shot("$tag-3-drawer")
                tap(find(context.getString(R.string.pick_label)))
                Thread.sleep(3000)
                shot("$tag-4-gotgan")
                tap(find(file.name))
                val end = System.currentTimeMillis() + 15_000
                while (result == null && System.currentTimeMillis() < end) Thread.sleep(100)
                assertEquals(Activity.RESULT_OK, result?.first)
                val bytes = context.contentResolver.openInputStream(result!!.second!!.data!!)!!.use { it.readBytes() }
                assertArrayEquals(file.readBytes(), bytes)
                log("$tag RESULT ok uri=${result!!.second!!.data} bytes=${bytes.size}")
            }
        } finally { file.delete() }
    }
}
