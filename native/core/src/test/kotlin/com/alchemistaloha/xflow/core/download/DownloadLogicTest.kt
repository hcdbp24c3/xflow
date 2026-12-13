package com.alchemistaloha.xflow.core.download

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class DownloadLogicTest {
    @Test fun fileNamesAreSafeAndCarryHandleAndId() {
        assertEquals("xflow_bob_123.mp4", DownloadLogic.fileName("@bob", "123", "MP4"))
        assertEquals("xflow_a_b_1_2_3.jpg", DownloadLogic.fileName("a/b", "1 2", ".jpg", index = 2))
        assertEquals("xflow_x_post.png", DownloadLogic.fileName("@", "", "png"))
    }

    @Test fun extensionAndMimeComeFromTheUrl() {
        assertEquals("mp4", DownloadLogic.extensionOf("https://video.twimg.com/a/b.mp4?tag=12", "bin"))
        assertEquals("jpg", DownloadLogic.extensionOf("https://pbs.twimg.com/media/x.jpg:large", "bin"))
        assertEquals("bin", DownloadLogic.extensionOf("https://example.com/noext", "bin"))
        assertEquals("video/mp4", DownloadLogic.mimeType("mp4"))
        assertEquals("image/jpeg", DownloadLogic.mimeType("jpg", "application/octet-stream"))
        assertEquals("image/png", DownloadLogic.mimeType("jpg", "image/png; charset=binary"))
        assertTrue(DownloadLogic.isVideoUrl("https://v.twimg.com/a.mp4"))
        assertTrue(DownloadLogic.isImageUrl("https://pbs.twimg.com/a.webp"))
        assertTrue(DownloadLogic.isHlsUrl("https://video.twimg.com/a.m3u8?x=1"))
        assertFalse(DownloadLogic.isHlsUrl("https://video.twimg.com/a.mp4"))
    }

    @Test fun xImagesUpgradeToOriginalSize() {
        assertEquals(
            "https://pbs.twimg.com/media/abc.jpg?format=jpg&name=orig",
            DownloadLogic.originalImageUrl("https://pbs.twimg.com/media/abc.jpg"),
        )
        assertEquals(
            "https://pbs.twimg.com/media/abc.png?format=png&name=orig",
            DownloadLogic.originalImageUrl("https://pbs.twimg.com/media/abc.png?name=small"),
        )
        assertEquals(
            "https://example.com/a.jpg",
            DownloadLogic.originalImageUrl("https://example.com/a.jpg"),
        )
    }

    @Test fun postUrlAndTextCardBudget() {
        assertEquals("https://x.com/bob/status/42", DownloadLogic.postUrl("@bob", "42"))
        assertEquals(480, DownloadLogic.textCardHeight(1, 10, 100))
        assertEquals(4096, DownloadLogic.textCardHeight(500, 50, 300))
        assertTrue(DownloadLogic.textCardFontPx(100) > DownloadLogic.textCardFontPx(2000))
    }
}
