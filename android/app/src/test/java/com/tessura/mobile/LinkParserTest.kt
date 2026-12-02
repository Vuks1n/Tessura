package com.tessura.mobile

import com.tessura.mobile.engine.LinkParser
import org.junit.Assert.assertEquals
import org.junit.Test

class LinkParserTest {
    private val pasted = """
        here u go bro 👇
        https://cdn.example.com/dl/subnautica.part2.rar?token=abc
        https://cdn.example.com/dl/sekiro.part1.rar,
        pw for sekiro is in the txt (https://cdn.example.com/dl/subnautica.part1.rar)
        https://cdn.example.com/dl/sekiro.part3.rar
        https://cdn.example.com/dl/sekiro.part1.rar
    """.trimIndent()

    @Test
    fun pullsLinksOutOfAMessyMessageWithoutDuplicates() {
        val urls = LinkParser.extractUrls(pasted)
        assertEquals(4, urls.size)
        assertEquals("https://cdn.example.com/dl/sekiro.part1.rar", urls[1])
        assertEquals("https://cdn.example.com/dl/subnautica.part1.rar", urls[2])
    }

    @Test
    fun twoGamesStayTwoGroupsInPartOrder() {
        val groups = LinkParser.group(LinkParser.extractUrls(pasted)).associateBy { it.key }
        assertEquals(setOf("subnautica", "sekiro"), groups.keys)
        assertEquals(
            listOf("subnautica.part1.rar", "subnautica.part2.rar?token=abc"),
            groups.getValue("subnautica").urls.map { it.substringAfterLast('/') }
        )
        assertEquals(emptyList<Int>(), groups.getValue("subnautica").missing)
    }

    @Test
    fun warnsAboutAMissingPart() {
        val sekiro = LinkParser.group(LinkParser.extractUrls(pasted)).first { it.key == "sekiro" }
        assertEquals(listOf(2), sekiro.missing)
    }
}
