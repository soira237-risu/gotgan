package com.quickfiles.app

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.view.View
import android.widget.FrameLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.quickfiles.app.storage.LOCAL_SOURCE
import com.quickfiles.app.storage.StorageLocation
import com.quickfiles.app.widget.HomeWidget
import com.quickfiles.app.widget.HomeWidgetProvider
import com.quickfiles.app.widget.WidgetPlace
import com.quickfiles.app.widget.WidgetSpace
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** The launcher rejects a widget layout it cannot inflate, so the real RemoteViews is applied here. */
@RunWith(AndroidJUnit4::class)
class HomeWidgetDeviceTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun theWidgetIsOfferedToTheLauncher() {
        val provider = ComponentName(context, HomeWidgetProvider::class.java)
        assertNotNull(AppWidgetManager.getInstance(context).installedProviders.firstOrNull { it.provider == provider })
    }

    @Test fun rowsThatFitShowTheirFoldersAndOpenThem() {
        val places = listOf(
            WidgetPlace("여행", StorageLocation(LOCAL_SOURCE, "Pictures/여행"), true),
            WidgetPlace("Download", StorageLocation(LOCAL_SOURCE, "Download"), false),
            WidgetPlace("문서", StorageLocation(LOCAL_SOURCE, "Documents"), false),
        )
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            val view = HomeWidget.views(context, places, WidgetSpace(free = 25, total = 100), rows = 2).apply(context, FrameLayout(context))
            val first = view.findViewById<TextView>(R.id.widget_row_1)
            assertEquals("여행", first.text.toString())
            assertEquals(View.VISIBLE, first.visibility)
            assertTrue(first.hasOnClickListeners())
            assertEquals("Download", view.findViewById<TextView>(R.id.widget_row_2).text.toString())
            assertEquals(View.GONE, view.findViewById<View>(R.id.widget_row_3).visibility)
            assertEquals(View.GONE, view.findViewById<View>(R.id.widget_row_4).visibility)
            assertEquals(75, view.findViewById<ProgressBar>(R.id.widget_usage).progress)
            assertTrue(view.findViewById<TextView>(R.id.widget_space).text.startsWith("여유 "))
        }
    }
}
