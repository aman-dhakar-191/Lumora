package com.aman.lumora

import org.junit.Assert.assertEquals
import org.junit.Test

class MediaCountTextTest {
    @Test fun photosAndVideos() = assertEquals("750 photos · 126 videos", mediaCountText(750, 126))
    @Test fun onlyPhotos() = assertEquals("2 photos", mediaCountText(2, 0))
    @Test fun onlyVideos() = assertEquals("298 videos", mediaCountText(0, 298))
    @Test fun singular() = assertEquals("1 photo · 1 video", mediaCountText(1, 1))
    @Test fun empty() = assertEquals("0 photos", mediaCountText(0, 0))
}
