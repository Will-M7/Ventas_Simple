package com.example.sistema_tienda.erp

import java.io.ByteArrayOutputStream
import java.util.Locale

/** Small, standards-based PDF writer using embedded text operators and the standard Courier fonts. */
object TicketPdf {
    private val encoding = charset("windows-1252")
    private fun escaped(text: String) = text.replace("\\", "\\\\").replace("(", "\\(").replace(")", "\\)")
    fun pages(receipt: SaleReceipt, paper: TicketPaper, linesPerPage: Int = 52): List<List<TicketLine>> {
        require(linesPerPage > 0)
        val source = TicketFormatter.lines(receipt, paper)
        val groups = mutableListOf<List<TicketLine>>()
        var group = mutableListOf<TicketLine>()
        source.forEach { line ->
            group.add(line)
            if (!line.keepWithNext) { groups.add(group.toList()); group = mutableListOf() }
        }
        if (group.isNotEmpty()) groups.add(group)
        val header = if (linesPerPage >= 8) listOf(TicketLine(receipt.reference, TicketAlignment.CENTER, true), TicketLine("Continuación", TicketAlignment.CENTER), TicketLine("-".repeat(paper.columns))) else emptyList()
        val result = mutableListOf<List<TicketLine>>()
        var current = mutableListOf<TicketLine>()
        groups.forEach { original ->
            // A very long product name is split only when its complete block cannot fit on one page.
            original.chunked((linesPerPage - header.size).coerceAtLeast(1)).forEach { block ->
                if (current.size + block.size > linesPerPage && current.isNotEmpty()) {
                    result.add(current.toList()); current = header.toMutableList()
                }
                current.addAll(block)
            }
        }
        if (current.isNotEmpty()) result.add(current)
        return result
    }

    fun bytes(receipt: SaleReceipt, paper: TicketPaper): ByteArray {
        val pages = pages(receipt, paper)
        val objects = mutableListOf<ByteArray>()
        fun ascii(value: String) = value.toByteArray(Charsets.US_ASCII)
        objects += ascii("<< /Type /Catalog /Pages 2 0 R >>")
        objects += ascii("<< /Type /Pages /Count ${pages.size} /Kids [${pages.indices.joinToString(" ") { "${5 + it * 2} 0 R" }}] >>")
        objects += ascii("<< /Type /Font /Subtype /Type1 /BaseFont /Courier /Encoding /WinAnsiEncoding >>")
        objects += ascii("<< /Type /Font /Subtype /Type1 /BaseFont /Courier-Bold /Encoding /WinAnsiEncoding >>")
        pages.forEachIndexed { index, lines ->
            val pageId = 5 + index * 2
            objects += ascii("<< /Type /Page /Parent 2 0 R /MediaBox [0 0 420 842] /Resources << /Font << /F1 3 0 R /F2 4 0 R >> >> /Contents ${pageId + 1} 0 R >>")
            val content = buildString {
                append("BT\n")
                lines.forEachIndexed { lineIndex, line ->
                    val aligned = TicketFormatter.aligned(line, paper.columns)
                    val x = (420 - paper.columns * 6) / 2
                    append("/${if (line.bold) "F2" else "F1"} 10 Tf\n1 0 0 1 $x ${802 - lineIndex * 14} Tm\n(${escaped(aligned)}) Tj\n")
                }
                append("/F1 8 Tf\n1 0 0 1 150 24 Tm\n(Página ${index + 1} de ${pages.size}) Tj\nET\n")
            }.toByteArray(encoding)
            objects += ascii("<< /Length ${content.size} >>\nstream\n") + content + ascii("endstream")
        }
        val out = ByteArrayOutputStream()
        out.write(ascii("%PDF-1.4\n"))
        val offsets = mutableListOf(0)
        objects.forEachIndexed { index, bytes ->
            offsets += out.size()
            out.write(ascii("${index + 1} 0 obj\n")); out.write(bytes); out.write(ascii("\nendobj\n"))
        }
        val start = out.size()
        out.write(ascii("xref\n0 ${objects.size + 1}\n0000000000 65535 f \n"))
        offsets.drop(1).forEach { offset -> out.write(ascii(String.format(Locale.ROOT, "%010d 00000 n \n", offset))) }
        out.write(ascii("trailer\n<< /Size ${objects.size + 1} /Root 1 0 R >>\nstartxref\n$start\n%%EOF\n"))
        return out.toByteArray()
    }
}
