package com.onetv.data.emby

import com.onetv.model.MediaServerConfig
import com.onetv.model.ServerType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class EmbyJsonNullParsingTest {

    private val testServer = MediaServerConfig(
        id = "srv_uhd",
        name = "UHD",
        type = ServerType.EMBY,
        baseUrl = "https://example.invalid",
        userId = "01KVSXCPRGT9T70HQCPZNWWC0Q",
        accessToken = "tok_test"
    )

    @Test
    fun parsesLibrariesWhenBackdropImageTagsOrImageTagsAreJsonNull() {
        val raw = """
            {
              "Items": [
                {
                  "Id": "lib_movies",
                  "Name": "4K 电影",
                  "CollectionType": "movies",
                  "ImageTags": { "Primary": "abc123" },
                  "BackdropImageTags": null,
                  "ChildCount": null
                },
                {
                  "Id": "lib_anime",
                  "Name": "国漫动画",
                  "CollectionType": "tvshows",
                  "ImageTags": null,
                  "BackdropImageTags": [null, "bg999"],
                  "ChildCount": 42
                },
                {
                  "Id": "lib_live",
                  "Name": "Live TV",
                  "CollectionType": "livetv",
                  "BackdropImageTags": null
                }
              ]
            }
        """.trimIndent()

        val client = EmbyJellyfinClient()
        val libs = client.parseLibrariesJson(testServer, raw)

        assertEquals(2, libs.size)
        assertEquals("4K 电影", libs[0].name)
        assertTrue(libs[0].imageUrl!!.contains("tag=abc123"))
        assertNull(libs[0].backdropUrl)
        assertEquals(0, libs[0].itemCount)

        assertEquals("国漫动画", libs[1].name)
        assertNull(libs[1].imageUrl)
        assertTrue(libs[1].backdropUrl!!.contains("tag=bg999"))
        assertEquals(42, libs[1].itemCount)
    }

    @Test
    fun parsesMediaItemsWhenOptionalCollectionsAndObjectsAreJsonNull() {
        val raw = """
            {
              "Items": [
                {
                  "Id": "e01KPRN1MCYSD1P3WE3MQEXAF9E",
                  "Name": "重返天南4",
                  "SeriesName": "凡人修仙传",
                  "Type": "Episode",
                  "ProductionYear": 2025,
                  "UserData": null,
                  "ImageTags": null,
                  "BackdropImageTags": null,
                  "ParentBackdropImageTags": null,
                  "Genres": null,
                  "Taglines": null,
                  "People": null,
                  "Chapters": null,
                  "MediaSources": null,
                  "MediaStreams": null
                }
              ]
            }
        """.trimIndent()

        val client = EmbyJellyfinClient()
        val items = client.parseMediaItemsJson(testServer, raw)

        assertEquals(1, items.size)
        assertEquals("重返天南4", items[0].title)
        assertEquals("凡人修仙传", items[0].seriesName)
        assertTrue(items[0].genres.isEmpty())
    }
}
