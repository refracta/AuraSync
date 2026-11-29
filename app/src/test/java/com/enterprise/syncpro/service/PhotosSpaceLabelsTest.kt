package com.enterprise.syncpro.service

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhotosSpaceLabelsTest {
    private val title = "이 기기의 여유 공간 확보"
    private val safety = "이 항목은 선택한 화질로 이미 안전하게 백업되었습니다."

    @Test fun acceptsTheBackedUpDeviceCopiesScreen() {
        assertTrue(PhotosSpaceLabels.canConfirm(title, safety, "여유 공간 168MB 확보"))
        assertTrue(PhotosSpaceLabels.canConfirm("Free up space on this device", "Items are safely backed up", "Free up 1.2 GB"))
    }

    @Test fun recognizesTheEmptyScreenWithoutConfirmingAnything() {
        val empty = "공간 확보가 필요한 항목이 없습니다."
        assertTrue(PhotosSpaceLabels.nothingToFree(empty))
        assertFalse(PhotosSpaceLabels.canConfirm(empty, "", ""))
    }

    @Test fun refusesOtherScreensAndAmbiguousActions() {
        assertFalse(PhotosSpaceLabels.canConfirm("저장용량 관리", safety, "여유 공간 168MB 확보"))
        assertFalse(PhotosSpaceLabels.canConfirm(title, "백업 중", "여유 공간 168MB 확보"))
        assertFalse(PhotosSpaceLabels.canConfirm(title, safety, "여유 공간 0MB 확보"))
        assertFalse(PhotosSpaceLabels.canConfirm(title, safety, "휴지통으로 이동"))
        assertFalse(PhotosSpaceLabels.canConfirm("Free up space", "Items are not safely backed up", "Free up 20 MB"))
    }
}
