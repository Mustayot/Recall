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

    fun historyCsv(rows: List<ReviewHistoryRow>, zoneLabel: (Long) -> String = { it.toString() }): String =
        buildString {
            val writer = HistoryWriter(this, zoneLabel)
            for (row in rows) writer.append(row)
            writer.finish()
        }

    /** Keep one chunk of CSV in memory. The destination belongs to the caller. */
    class HistoryWriter(
        private val destination: Appendable,
        private val zoneLabel: (Long) -> String = { it.toString() },
    ) {
        private val buffer = StringBuilder(
            "reviewed_at_utc_ms,reviewed_at_local,learning_day,word,pos,meaning_zh,direction,rating," +
                "state_before,state_after,stability_before,stability_after,due_after_utc_ms,undone,session_id\r\n",
        )
        private var written = 0

        fun append(row: ReviewHistoryRow) {
            buffer.append(escape(row.reviewedAtUtcMillis.toString())).append(',')
                .append(escape(zoneLabel(row.reviewedAtUtcMillis))).append(',')
                .append(escape(row.learningDay)).append(',')
                .append(escape(row.word)).append(',')
                .append(escape(row.pos)).append(',')
                .append(escape(row.meaningZh)).append(',')
                .append(escape(row.direction)).append(',')
                .append(row.rating.name).append(',')
                .append(escape(row.stateBefore)).append(',')
                .append(escape(row.stateAfter)).append(',')
                .append(escape(row.stabilityBefore?.toString().orEmpty())).append(',')
                .append(escape(row.stabilityAfter?.toString().orEmpty())).append(',')
                .append(escape(row.dueAfterUtcMillis.toString())).append(',')
                .append(if (row.undone) '1' else '0').append(',')
                .append(escape(row.sessionId.orEmpty())).append("\r\n")
            if (buffer.length >= 32 * 1024) flush()
        }

        /** Returns the UTF-16 character count used in the existing export message. */
        fun finish(): Int {
            if (buffer.isNotEmpty()) flush()
            return written
        }

        private fun flush() {
            destination.append(buffer)
            written += buffer.length
            buffer.setLength(0)
        }
    }

    val json: Json = Json { prettyPrint = false; encodeDefaults = true }
}
