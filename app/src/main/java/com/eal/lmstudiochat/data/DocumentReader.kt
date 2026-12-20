package com.eal.lmstudiochat.data

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.text.PDFTextStripper
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserFactory
import java.io.ByteArrayInputStream
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.util.zip.ZipInputStream

data class AttachedDocument(
    val name: String,
    val text: String,
)

class DocumentReader(private val context: Context) {
    fun read(uri: Uri): AttachedDocument {
        val name = displayName(uri)
        val extension = name.substringAfterLast('.', "").lowercase()
        if (extension !in SUPPORTED) {
            error("Можно прикрепить файл txt, pdf, docx, epub или fb2")
        }
        val bytes = context.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            ?: error("Не удалось открыть файл")
        if (bytes.isEmpty()) error("Файл пустой")
        if (bytes.size > MAX_FILE_BYTES) error("Файл больше 20 МБ")
        if (extension == "pdf") PDFBoxResourceLoader.init(context.applicationContext)
        val extracted = when (extension) {
            "txt" -> decodeText(bytes)
            "fb2" -> fb2Text(bytes)
            "docx" -> docxText(bytes)
            "epub" -> epubText(bytes)
            "pdf" -> pdfText(bytes)
            else -> error("Можно прикрепить файл txt, pdf, docx, epub или fb2")
        }.replace('\u00A0', ' ').trim()
        if (extracted.isBlank()) {
            error(
                if (extension == "pdf") {
                    "В PDF нет текста. Похоже, это скан."
                } else {
                    "В файле нет текста"
                },
            )
        }
        val text = if (extracted.length > MAX_TEXT_CHARS) {
            extracted.take(MAX_TEXT_CHARS) + "\n\n[Текст файла обрезан]"
        } else {
            extracted
        }
        return AttachedDocument(name = name, text = text)
    }

    private fun displayName(uri: Uri): String {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (index >= 0) {
                    val name = cursor.getString(index)
                    if (!name.isNullOrBlank()) return name
                }
            }
        }
        return uri.lastPathSegment?.substringAfterLast('/') ?: "файл"
    }

    private fun pdfText(bytes: ByteArray): String {
        PDDocument.load(bytes).use { document ->
            return PDFTextStripper().getText(document)
        }
    }

    private fun docxText(bytes: ByteArray): String {
        val xml = zipEntry(bytes, "word/document.xml") ?: error("Не удалось прочитать DOCX")
        return xmlText(decodeText(xml), paragraphTags = setOf("p"), textTags = setOf("t"))
    }

    private fun epubText(bytes: ByteArray): String {
        val entries = zipEntries(bytes)
        val ordered = epubSpine(entries).ifEmpty {
            entries.keys.filter { name ->
                val lower = name.lowercase()
                lower.endsWith(".xhtml") || lower.endsWith(".html") || lower.endsWith(".htm")
            }.sorted()
        }
        val text = ordered.mapNotNull { path ->
            entries[path]?.let { htmlText(decodeText(it)) }
        }.filter { it.isNotBlank() }.joinToString("\n\n")
        if (text.isBlank()) error("Не удалось прочитать EPUB")
        return text
    }

    private fun epubSpine(entries: Map<String, ByteArray>): List<String> {
        val container = entries["META-INF/container.xml"] ?: return emptyList()
        val rootPath = xmlAttribute(decodeText(container), "rootfile", "full-path") ?: return emptyList()
        val opf = entries[rootPath] ?: return emptyList()
        val opfText = decodeText(opf)
        val base = rootPath.substringBeforeLast('/', "")
        val manifest = xmlElements(opfText, "item").mapNotNull { item ->
            val id = item["id"] ?: return@mapNotNull null
            val href = item["href"] ?: return@mapNotNull null
            id to resolvePath(base, href)
        }.toMap()
        return xmlElements(opfText, "itemref").mapNotNull { item ->
            item["idref"]?.let { manifest[it] }
        }
    }

    private fun fb2Text(bytes: ByteArray): String {
        val xml = decodeXml(bytes)
        val body = xml.substringAfter("<body", xml).substringBefore("</body>", xml)
        return htmlText(body)
    }

    private fun decodeXml(bytes: ByteArray): String {
        val head = bytes.copyOf(minOf(bytes.size, 200)).toString(Charsets.ISO_8859_1)
        val declared = Regex("""encoding\s*=\s*["']([^"']+)["']""", RegexOption.IGNORE_CASE)
            .find(head)
            ?.groupValues
            ?.get(1)
        if (!declared.isNullOrBlank()) {
            val charset = runCatching { Charset.forName(declared) }.getOrNull()
            if (charset != null) return bytes.toString(charset)
        }
        return decodeText(bytes)
    }

    private fun decodeText(bytes: ByteArray): String {
        if (bytes.size >= 3 && bytes[0] == 0xEF.toByte() && bytes[1] == 0xBB.toByte() && bytes[2] == 0xBF.toByte()) {
            return bytes.copyOfRange(3, bytes.size).toString(Charsets.UTF_8)
        }
        val utf8 = runCatching {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
        }.getOrNull()
        if (utf8 != null) return utf8
        return bytes.toString(Charset.forName("windows-1251"))
    }

    private fun zipEntry(bytes: ByteArray, path: String): ByteArray? = zipEntries(bytes)[path]

    private fun zipEntries(bytes: ByteArray): Map<String, ByteArray> {
        val entries = linkedMapOf<String, ByteArray>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                if (!entry.isDirectory && !entry.name.contains("..")) {
                    entries[entry.name] = zip.readBytes()
                }
                zip.closeEntry()
            }
        }
        return entries
    }

    private fun xmlText(xml: String, paragraphTags: Set<String>, textTags: Set<String>): String {
        val parser = parser(xml)
        val out = StringBuilder()
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            val name = parser.name?.substringAfter(':').orEmpty()
            when (event) {
                XmlPullParser.START_TAG -> if (name in textTags) out.append(parser.nextText())
                XmlPullParser.END_TAG -> if (name in paragraphTags) out.append('\n')
            }
            event = parser.next()
        }
        return out.toString()
    }

    private fun htmlText(html: String): String {
        val withoutNoise = html
            .replace(Regex("(?is)<script\\b[^>]*>.*?</script>"), " ")
            .replace(Regex("(?is)<style\\b[^>]*>.*?</style>"), " ")
            .replace(Regex("(?is)<binary\\b[^>]*>.*?</binary>"), " ")
        return withoutNoise
            .replace(Regex("(?i)<br\\s*/?>"), "\n")
            .replace(Regex("(?i)</(p|div|h[1-6]|li|tr|section|title)>"), "\n")
            .replace(Regex("<[^>]+>"), " ")
            .replace("&nbsp;", " ")
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace(Regex("[ \\t]+"), " ")
            .replace(Regex(" *\\n *"), "\n")
            .replace(Regex("\\n{3,}"), "\n\n")
            .trim()
    }

    private fun xmlAttribute(xml: String, tag: String, attribute: String): String? =
        xmlElements(xml, tag).firstOrNull()?.get(attribute)

    private fun xmlElements(xml: String, tag: String): List<Map<String, String>> {
        val parser = parser(xml)
        val found = mutableListOf<Map<String, String>>()
        var event = parser.eventType
        while (event != XmlPullParser.END_DOCUMENT) {
            if (event == XmlPullParser.START_TAG && parser.name?.substringAfter(':') == tag) {
                found += buildMap {
                    for (index in 0 until parser.attributeCount) {
                        put(parser.getAttributeName(index).substringAfter(':'), parser.getAttributeValue(index))
                    }
                }
            }
            event = parser.next()
        }
        return found
    }

    private fun parser(xml: String): XmlPullParser {
        val parser = XmlPullParserFactory.newInstance().newPullParser()
        parser.setInput(xml.reader())
        return parser
    }

    private fun resolvePath(base: String, href: String): String {
        val clean = href.substringBefore('#').replace('\\', '/')
        if (base.isBlank()) return clean
        val parts = (base.split('/') + clean.split('/')).toMutableList()
        val resolved = mutableListOf<String>()
        parts.forEach { part ->
            when (part) {
                "", "." -> Unit
                ".." -> if (resolved.isNotEmpty()) resolved.removeAt(resolved.lastIndex)
                else -> resolved += part
            }
        }
        return resolved.joinToString("/")
    }

    private companion object {
        val SUPPORTED = setOf("txt", "pdf", "docx", "epub", "fb2")
        const val MAX_FILE_BYTES = 20 * 1024 * 1024
        const val MAX_TEXT_CHARS = 100_000
    }
}
