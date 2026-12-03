package com.mustayot.recall.core.export

import com.mustayot.recall.core.fsrs.Rating
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** One exported review history row. */
@Serializable
data class ReviewHistoryRow(
    val reviewedAtUtcMillis: Long,
    val learningDay: String,
    val word: String,
    val pos: String,
    val meaningZh: String,
    val direction: String,
    val rating: Rating,
    val stateBefore: String,
    val stateAfter: String,
    val stabilityBefore: Double? = null,
    val stabilityAfter: Double? = null,
    val dueAfterUtcMillis: Long,
    val undone: Boolean = false,
    val sessionId: String? = null,
)

/**
 * CSV writer for the review history export (contract §1: “CSV 历史导出”, P2-03: “CSV 正确转义并防表格
 * 公式注入”). Two independent protections:
 *
 *  1. RFC 4180 escaping: fields containing `, " CR LF` are quoted and inner quotes doubled.
 *  2. Spreadsheet formula injection: a field beginning with `= + - @ TAB CR` is prefixed with `'`
 *     so LibreOffice/Excel/Sheets do not evaluate it.
 */
object CsvExporter {
    private val DANGEROUS_PREFIX = charArrayOf('=', '+', '-', '@', '\t', '\r')

    fun escape(field: String): String {
        var value = field
        if (value.isNotEmpty() && value[0] in DANGEROUS_PREFIX) {
            value = "'$value"
        }
        val needsQuoting = value.any { it == ',' || it == '"' || it == '\n' || it == '\r' }
        return if (needsQuoting) "\"" + value.replace("\"", "\"\"") + "\"" else value
    }

    fun historyCsv(rows: List<ReviewHistoryRow>, zoneLabel: (Long) -> String = { it.toString() }): String {
        val sb = StringBuilder()
        sb.append(
            listOf(
                "reviewed_at_utc_ms",
                "reviewed_at_local",
                "learning_day",
                "word",
                "pos",
                "meaning_zh",
                "direction",
                "rating",
                "state_before",
                "state_after",
                "stability_before",
                "stability_after",
                "due_after_utc_ms",
                "undone",
                "session_id",
            ).joinToString(",") { escape(it) },
        ).append("\r\n")

        for (row in rows) {
            val values = listOf(
                row.reviewedAtUtcMillis.toString(),
                zoneLabel(row.reviewedAtUtcMillis),
                row.learningDay,
                row.word,
                row.pos,
                row.meaningZh,
                row.direction,
                row.rating.name,
                row.stateBefore,
                row.stateAfter,
                row.stabilityBefore?.toString() ?: "",
                row.stabilityAfter?.toString() ?: "",
                row.dueAfterUtcMillis.toString(),
                if (row.undone) "1" else "0",
                row.sessionId ?: "",
            )
            sb.append(values.joinToString(",") { escape(it) }).append("\r\n")
        }
        return sb.toString()
    }

    val json: Json = Json { prettyPrint = false; encodeDefaults = true }
}
