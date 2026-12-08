package com.example

import com.example.data.parser.M3uParser
import org.junit.Assert.*
import org.junit.Test
import java.io.ByteArrayInputStream

class ExampleUnitTest {
    @Test
    fun m3uParser_extractsAllLogoVariants() {
        val sample = """
            #EXTM3U
            #EXTINF:-1 tvg-logo="https://cdn.example.com/a.png" group-title="Sports",Channel Alpha HD
            https://stream.example.com/a.m3u8
            #EXTINF:-1 tvg-logo='http://cdn.example.com/b.svg' group-title='News',Channel Beta
            http://stream.example.com/b.m3u8
            #EXTINF:-1 tvg-logo=//cdn.example.com/c.webp group-title=Movies,Channel Gamma
            https://stream.example.com/c.m3u8
            #EXTINF:-1 logo="https://cdn.example.com/d.png",Channel Delta
            https://stream.example.com/d.m3u8
        """.trimIndent()

        val channels = M3uParser.parse(ByteArrayInputStream(sample.toByteArray()), "p1", "Test")
        assertEquals(4, channels.size)
        assertEquals("https://cdn.example.com/a.png", channels[0].logoUrl)
        assertEquals("Channel Alpha HD", channels[0].name)
        assertEquals("Sports", channels[0].groupTitle)

        assertEquals("http://cdn.example.com/b.svg", channels[1].logoUrl)
        assertEquals("News", channels[1].groupTitle)

        assertEquals("https://cdn.example.com/c.webp", channels[2].logoUrl)
        assertEquals("Movies", channels[2].groupTitle)

        assertEquals("https://cdn.example.com/d.png", channels[3].logoUrl)
        assertEquals("Channel Delta", channels[3].name)
    }

    @Test
    fun m3uParser_supportsPngAndDataUriLogos() {
        val sample = """
            #EXTM3U
            #EXTINF:-1 tvg-name="Spaced"tvg-logo="https://cdn.example.com/my logo.png" group-title="Sports",Channel Spaced PNG
            https://stream.example.com/1.m3u8
            #EXTINF:-1 tvg-logo="data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR42mP8z8BQDwAEhQGAhKmMIQAAAABJRU5ErkJggg==",Channel Inline PNG
            https://stream.example.com/2.m3u8
        """.trimIndent()

        val channels = M3uParser.parse(ByteArrayInputStream(sample.toByteArray()), "p2", "PNG Test")
        assertEquals(2, channels.size)
        assertEquals("https://cdn.example.com/my%20logo.png", channels[0].logoUrl)
        assertTrue(channels[1].logoUrl?.startsWith("data:image/png;base64,") == true)
    }

    @Test
    fun m3uParser_parses40kChannelsFast() {
        val sb = StringBuilder(4_500_000)
        sb.append("#EXTM3U\n")
        for (i in 1..40_000) {
            sb.append("#EXTINF:-1 tvg-logo=\"https://img.example.com/$i.png\" group-title=\"Cat${i % 50}\",Channel $i Live HD\n")
            sb.append("http://stream.example.com/live/$i.ts\n")
        }
        val bytes = sb.toString().toByteArray()
        val parsed = M3uParser.parse(ByteArrayInputStream(bytes), "big", "Big Playlist")
        assertEquals(40_000, parsed.size)
        assertEquals("https://img.example.com/40000.png", parsed.last().logoUrl)
    }
}
