package app.marzha.core

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Минимальная работа с файлами Excel (.xlsx) без сторонних библиотек: запись листов со строками и числами
 * и чтение первых значений ячеек. Этого хватает для таблицы себестоимости, которую открывают Excel,
 * Google Таблицы и «Числа».
 */
object Xlsx {
    class Sheet(val name: String, val rows: List<List<Any?>>, val widths: List<Int> = emptyList())

    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
        .filter { it == '\t' || it == '\n' || it >= ' ' }

    private fun col(i: Int): String {
        var n = i + 1
        val sb = StringBuilder()
        while (n > 0) {
            val r = (n - 1) % 26
            sb.insert(0, ('A' + r))
            n = (n - 1) / 26
        }
        return sb.toString()
    }

    fun write(sheets: List<Sheet>): ByteArray {
        val bos = ByteArrayOutputStream()
        ZipOutputStream(bos).use { z ->
            fun put(path: String, text: String) {
                z.putNextEntry(ZipEntry(path))
                z.write(text.toByteArray(Charsets.UTF_8))
                z.closeEntry()
            }
            put(
                "[Content_Types].xml",
                """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Types xmlns="http://schemas.openxmlformats.org/package/2006/content-types">""" +
                    """<Default Extension="rels" ContentType="application/vnd.openxmlformats-package.relationships+xml"/><Default Extension="xml" ContentType="application/xml"/>""" +
                    """<Override PartName="/xl/workbook.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.sheet.main+xml"/>""" +
                    """<Override PartName="/xl/styles.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.styles+xml"/>""" +
                    sheets.indices.joinToString("") { """<Override PartName="/xl/worksheets/sheet${it + 1}.xml" ContentType="application/vnd.openxmlformats-officedocument.spreadsheetml.worksheet+xml"/>""" } +
                    "</Types>",
            )
            put(
                "_rels/.rels",
                """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships"><Relationship Id="rId1" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/officeDocument" Target="xl/workbook.xml"/></Relationships>""",
            )
            put(
                "xl/workbook.xml",
                """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><workbook xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main" xmlns:r="http://schemas.openxmlformats.org/officeDocument/2006/relationships"><sheets>""" +
                    sheets.withIndex().joinToString("") { (i, s) -> """<sheet name="${esc(s.name.take(31))}" sheetId="${i + 1}" r:id="rId${i + 1}"/>""" } +
                    "</sheets></workbook>",
            )
            put(
                "xl/_rels/workbook.xml.rels",
                """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><Relationships xmlns="http://schemas.openxmlformats.org/package/2006/relationships">""" +
                    sheets.indices.joinToString("") { """<Relationship Id="rId${it + 1}" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/worksheet" Target="worksheets/sheet${it + 1}.xml"/>""" } +
                    """<Relationship Id="rId${sheets.size + 1}" Type="http://schemas.openxmlformats.org/officeDocument/2006/relationships/styles" Target="styles.xml"/></Relationships>""",
            )
            // Стиль 1 — жирный заголовок.
            put(
                "xl/styles.xml",
                """<?xml version="1.0" encoding="UTF-8" standalone="yes"?><styleSheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">""" +
                    """<fonts count="2"><font><sz val="11"/><name val="Calibri"/></font><font><b/><sz val="11"/><name val="Calibri"/></font></fonts>""" +
                    """<fills count="2"><fill><patternFill patternType="none"/></fill><fill><patternFill patternType="gray125"/></fill></fills>""" +
                    """<borders count="1"><border/></borders><cellStyleXfs count="1"><xf/></cellStyleXfs>""" +
                    """<cellXfs count="2"><xf fontId="0"/><xf fontId="1" applyFont="1"/></cellXfs></styleSheet>""",
            )
            for ((i, s) in sheets.withIndex()) {
                val sb = StringBuilder("""<?xml version="1.0" encoding="UTF-8" standalone="yes"?><worksheet xmlns="http://schemas.openxmlformats.org/spreadsheetml/2006/main">""")
                if (s.widths.isNotEmpty()) {
                    sb.append("<cols>")
                    s.widths.forEachIndexed { c, w -> sb.append("""<col min="${c + 1}" max="${c + 1}" width="$w" customWidth="1"/>""") }
                    sb.append("</cols>")
                }
                sb.append("<sheetData>")
                for ((r, row) in s.rows.withIndex()) {
                    sb.append("""<row r="${r + 1}">""")
                    for ((c, v) in row.withIndex()) {
                        val ref = col(c) + (r + 1)
                        val style = if (r == 0) """ s="1"""" else ""
                        when (v) {
                            null -> {}
                            is Number -> sb.append("""<c r="$ref"$style><v>${v.toDouble().let { if (it == Math.floor(it) && kotlin.math.abs(it) < 1e15) it.toLong().toString() else it.toString() }}</v></c>""")
                            else -> sb.append("""<c r="$ref" t="inlineStr"$style><is><t xml:space="preserve">${esc(v.toString())}</t></is></c>""")
                        }
                    }
                    sb.append("</row>")
                }
                sb.append("</sheetData></worksheet>")
                put("xl/worksheets/sheet${i + 1}.xml", sb.toString())
            }
        }
        return bos.toByteArray()
    }

    /** Читает все листы: имя листа → строки (значения как текст). */
    fun read(bytes: ByteArray): Map<String, List<List<String>>> {
        val files = HashMap<String, String>()
        ZipInputStream(ByteArrayInputStream(bytes)).use { z ->
            var e = z.nextEntry
            while (e != null) {
                if (e.name.endsWith(".xml") || e.name.endsWith(".rels")) files[e.name.removePrefix("/")] = z.readBytes().toString(Charsets.UTF_8)
                e = z.nextEntry
            }
        }
        val shared = files["xl/sharedStrings.xml"]?.let { xml ->
            Regex("<si>(.*?)</si>", RegexOption.DOT_MATCHES_ALL).findAll(xml).map { m ->
                Regex("<t[^>]*>(.*?)</t>", RegexOption.DOT_MATCHES_ALL).findAll(m.groupValues[1]).joinToString("") { unesc(it.groupValues[1]) }
            }.toList()
        } ?: emptyList()
        val wb = files["xl/workbook.xml"] ?: return emptyMap()
        val rels = files["xl/_rels/workbook.xml.rels"].orEmpty()
        val relTarget = Regex("""<Relationship[^>]*?Id="([^"]+)"[^>]*?Target="([^"]+)"""").findAll(rels).associate { it.groupValues[1] to it.groupValues[2] } +
            Regex("""<Relationship[^>]*?Target="([^"]+)"[^>]*?Id="([^"]+)"""").findAll(rels).associate { it.groupValues[2] to it.groupValues[1] }
        val out = LinkedHashMap<String, List<List<String>>>()
        for (m in Regex("""<sheet\b[^>]*>""").findAll(wb)) {
            val tag = m.value
            val name = Regex("""name="([^"]*)"""").find(tag)?.groupValues?.get(1)?.let(::unesc) ?: continue
            val rid = Regex("""r:id="([^"]*)"""").find(tag)?.groupValues?.get(1) ?: continue
            val target = relTarget[rid] ?: continue
            val path = if (target.startsWith("/")) target.removePrefix("/") else "xl/" + target.removePrefix("./")
            val xml = files[path] ?: continue
            out[name] = parseSheet(xml, shared)
        }
        return out
    }

    private fun parseSheet(xml: String, shared: List<String>): List<List<String>> {
        val rows = ArrayList<List<String>>()
        for (rm in Regex("<row\\b[^>]*>(.*?)</row>", RegexOption.DOT_MATCHES_ALL).findAll(xml)) {
            val cells = ArrayList<String>()
            for (cm in Regex("<c\\b([^>]*?)(?:/>|>(.*?)</c>)", RegexOption.DOT_MATCHES_ALL).findAll(rm.groupValues[1])) {
                val attrs = cm.groupValues[1]
                val body = cm.groupValues[2]
                val ref = Regex("""r="([A-Z]+)\d+"""").find(attrs)?.groupValues?.get(1)
                val idx = ref?.let { letters -> letters.fold(0) { a, ch -> a * 26 + (ch - 'A' + 1) } - 1 } ?: cells.size
                val type = Regex("""t="([^"]+)"""").find(attrs)?.groupValues?.get(1)
                val raw = Regex("<v>(.*?)</v>", RegexOption.DOT_MATCHES_ALL).find(body)?.groupValues?.get(1)
                val value = when (type) {
                    "s" -> raw?.trim()?.toIntOrNull()?.let { shared.getOrNull(it) } ?: ""
                    "inlineStr" -> Regex("<t[^>]*>(.*?)</t>", RegexOption.DOT_MATCHES_ALL).findAll(body).joinToString("") { unesc(it.groupValues[1]) }
                    else -> raw?.let(::unesc) ?: ""
                }
                while (cells.size < idx) cells += ""
                if (idx < cells.size) cells[idx] = value else cells += value
            }
            rows += cells
        }
        return rows
    }

    private fun unesc(s: String) = s.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&amp;", "&")

    /** Похоже ли на xlsx (zip-архив). */
    fun isXlsx(bytes: ByteArray) = bytes.size > 4 && bytes[0] == 'P'.code.toByte() && bytes[1] == 'K'.code.toByte()
}
