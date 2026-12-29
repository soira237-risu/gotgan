package com.quickfiles.app

import com.quickfiles.app.data.SavedValue
import com.quickfiles.app.data.encode
import com.quickfiles.app.storage.LOCAL_SOURCE
import com.quickfiles.app.storage.StorageLocation
import com.quickfiles.app.storage.VAULT_SOURCE
import com.quickfiles.app.widget.HomeWidget
import com.quickfiles.app.widget.WidgetSpace
import org.junit.Assert.assertEquals
import org.junit.Test

class HomeWidgetTest {
    private fun saved(prefix: String, location: StorageLocation) = SavedValue("$prefix:${location.key}", location.encode())
    private fun local(path: String) = StorageLocation(LOCAL_SOURCE, path)
    private val name: (String) -> String = { if (it == LOCAL_SOURCE) "휴대폰 저장소" else "서버" }

    @Test fun favoritesComeFirstAndAFolderShowsOnce() {
        val places = HomeWidget.places(
            listOf(saved("favorite", local("Pictures/여행"))),
            listOf(saved("recent", local("Download")), saved("recent", local("Pictures/여행")), saved("recent", StorageLocation("nas"))),
            name,
        )
        assertEquals(listOf("여행", "Download", "서버"), places.map { it.label })
        assertEquals(listOf(true, false, false), places.map { it.favorite })
    }

    @Test fun vaultFoldersAndDamagedRowsNeverReachTheHomeScreen() {
        val places = HomeWidget.places(
            listOf(saved("favorite", StorageLocation(VAULT_SOURCE, "비밀")), SavedValue("favorite:broken", "{")),
            (1..6).map { saved("recent", local("folder$it")) },
            name,
        )
        assertEquals(listOf("folder1", "folder2", "folder3", "folder4"), places.map { it.label })
    }

    @Test fun anEmptyHistoryStillOffersPhoneFolders() {
        assertEquals(listOf("휴대폰 저장소", "다운로드"), HomeWidget.places(emptyList(), emptyList(), name).map { it.label })
    }

    @Test fun rowsFollowTheHeightAndSpaceStaysInRange() {
        assertEquals(1, HomeWidget.rows(80))
        assertEquals(2, HomeWidget.rows(170))
        assertEquals(4, HomeWidget.rows(400))
        assertEquals(4, HomeWidget.rows(0))
        assertEquals(75, WidgetSpace(free = 25, total = 100).usedPercent)
        assertEquals(0, WidgetSpace(free = 0, total = 0).usedPercent)
    }
}
