package com.onetv.core.update

import java.io.File
import org.junit.Assert.*
import org.junit.Test

class UpdateTransferTest {
    @Test fun notePagesRespectParagraphsAndEmoji() {
        assertEquals(listOf("第一行", "第二行"), AppUpdateParser.notePages("第一行\n第二行", 5))
        val notes = "abc🙂def"
        val pages = AppUpdateParser.notePages(notes, 4)
        assertEquals(notes, pages.joinToString(""))
        assertTrue(pages.none { it.last().isHighSurrogate() })
    }

    private fun release(name: String, digest: String = "null") = """{"tag_name":"v2.4.8","assets":[
        {"name":"$name","size":123,"digest":$digest,"browser_download_url":"https://github.com/lhp462/OneTV/releases/download/v2.4.8/$name"}]}"""

    @Test fun onlyMatchingReleaseAssetIsAccepted() {
        assertNull(AppUpdateParser.parseLatestReleaseJson(release("app-debug.apk")))
        assertNull(AppUpdateParser.parseLatestReleaseJson(release("OneTV-v2.4.7-release.apk")))
        val name = "OneTV-v2.4.8-release.apk"
        assertNotNull(AppUpdateParser.parseLatestReleaseJson(release(name)))
        assertNull(AppUpdateParser.parseLatestReleaseJson(release(name, "\"sha256:123\"")))
        assertNull(AppUpdateParser.parseLatestReleaseJson(release(name).replace("123", "0")))
    }

    @Test fun onlyAppendToExactSuffix() {
        assertTrue(UpdateTransfer.canAppend(206, "bytes 4-8/9", 4, 9))
        assertFalse(UpdateTransfer.canAppend(200, "bytes 4-8/9", 4, 9))
        assertFalse(UpdateTransfer.canAppend(206, "bytes 3-8/9", 4, 9))
        assertFalse(UpdateTransfer.canAppend(206, "bytes 4-8/10", 4, 9))
    }

    @Test fun changedBytesInvalidateCachedDownload() {
        val file = File.createTempFile("update", ".part")
        try {
            val expected = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
            file.writeText("abc")
            assertTrue(UpdateTransfer.matchesDigest(file, expected))
            file.writeText("abd")
            assertFalse(UpdateTransfer.matchesDigest(file, expected))
        } finally { file.delete() }
    }
}
