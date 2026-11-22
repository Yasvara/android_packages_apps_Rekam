/*
 * SPDX-FileCopyrightText: The Yasvara Project
 * SPDX-License-Identifier: Apache-2.0
 */
package org.yasvara.rekam.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class InterfaceSettingsTest {
    @Test fun zeroIsTheDefaults() {
        assertEquals(InterfaceSettings(), InterfaceSettings.unpack(0))
    }

    @Test fun packedIsNeverZero() {
        assertNotEquals(0, InterfaceSettings(preview = false, previewFps = InterfaceSettings.PREVIEW_DISPLAY, previewSize = 0, storage = false, scenes = false, mixer = false).pack())
    }

    @Test fun everyCombinationRoundTrips() {
        for (preview in listOf(true, false)) for (storage in listOf(true, false)) for (scenes in listOf(true, false)) for (mixer in listOf(true, false))
            for (fps in InterfaceSettings.PREVIEW_FPS) for (size in InterfaceSettings.SIZE_SMALL..InterfaceSettings.SIZE_LARGE) {
                val s = InterfaceSettings(preview, fps, size, storage, scenes, mixer)
                assertEquals(s, InterfaceSettings.unpack(s.pack()))
            }
    }

    @Test fun hiddenFromCaptureUnlessAsked() {
        assertEquals(false, InterfaceSettings().showInCapture)
        assertEquals(false, InterfaceSettings.unpack(InterfaceSettings().pack()).showInCapture)
        assertEquals(true, InterfaceSettings.unpack(InterfaceSettings(showInCapture = true).pack()).showInCapture)
    }

    @Test fun outOfRangeValuesFallBack() {
        val s = InterfaceSettings.unpack(InterfaceSettings(previewFps = 999, previewSize = 77).pack())
        assertEquals(30, s.previewFps)
        assertEquals(InterfaceSettings.SIZE_LARGE, s.previewSize)
    }

    @Test fun garbageStaysInRange() {
        for (v in listOf(-1, Int.MAX_VALUE, Int.MIN_VALUE, 0x10000, 0x1ffff)) {
            val s = InterfaceSettings.unpack(v)
            assert(s.previewFps in InterfaceSettings.PREVIEW_FPS)
            assert(s.previewSize in InterfaceSettings.SIZE_SMALL..InterfaceSettings.SIZE_LARGE)
        }
    }
}
