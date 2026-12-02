package com.tessura.mobile.engine

import java.net.URLDecoder

/**
 * Turns whatever the user pasted (a chat message, a list, one link) into download links sorted
 * into games. Two games pasted together stay two groups, each with its own parts in order.
 */
object LinkParser {
    data class ParsedGroup(
        /** Lower-case group name: the same key the download engine groups finished parts by. */
        val key: String,
        val name: String,
        /** Links in part order. */
        val urls: List<String>,
        /** Part numbers that a multi-part set is missing below its highest part. */
        val missing: List<Int>
    )

    private val urlRegex = Regex("""https?://[^\s<>"'`]+""")

    fun extractUrls(text: String): List<String> =
        urlRegex.findAll(text).map { it.value.trimEnd('.', ',', ')', ']', ';', '!', '>') }.distinct().toList()

    fun fileNameOf(url: String): String {
        val last = url.substringBefore('#').substringBefore('?').trimEnd('/').substringAfterLast('/')
        return runCatching { URLDecoder.decode(last, "UTF-8") }.getOrDefault(last)
    }

    /** Same rule as the engine: detected archive name, else the file name without its extension. */
    fun groupNameOf(fileName: String): String =
        ArchivePartDetector.parse(fileName)?.groupName ?: fileName.substringBeforeLast('.').ifEmpty { "download" }

    fun group(urls: List<String>): List<ParsedGroup> =
        urls.groupBy { groupNameOf(fileNameOf(it)).lowercase() }.map { (key, list) ->
            val parts = list.map { it to ArchivePartDetector.parse(fileNameOf(it)) }
            val numbers = parts.mapNotNull { (_, d) -> d?.takeIf { it.isMultipart }?.partNumber }.toSet()
            ParsedGroup(
                key = key,
                name = groupNameOf(fileNameOf(list.first())),
                urls = parts.sortedBy { (_, d) -> d?.partNumber ?: 1 }.map { it.first },
                missing = if (numbers.isEmpty()) emptyList() else (1..numbers.max()).filter { it !in numbers }
            )
        }
}
