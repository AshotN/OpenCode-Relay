package com.ashotn.opencode.relay.toolwindow

import com.ashotn.opencode.relay.api.session.SessionFileChange
import com.intellij.diff.comparison.ComparisonManager
import com.intellij.diff.comparison.ComparisonPolicy
import com.intellij.diff.comparison.DiffTooBigException
import com.intellij.diff.comparison.iterables.DiffIterableUtil
import com.intellij.diff.tools.util.text.LineOffsetsUtil
import com.intellij.diff.util.Range
import com.intellij.openapi.progress.EmptyProgressIndicator
import com.intellij.openapi.util.TextRange
import com.intellij.openapi.util.text.StringUtil

internal data class InlineFileDiff(val after: String, val hunks: List<InlineHunk>) {
    fun mapTo(current: String): InlineReview? {
        val fragments = try {
            ComparisonManager.getInstance()
                .compareLines(after, current, ComparisonPolicy.TRIM_WHITESPACES, EmptyProgressIndicator())
        } catch (_: DiffTooBigException) {
            return null
        }
        val changes = fragments.map { line ->
            Range(line.startLine1, line.endLine1, line.startLine2, line.endLine2)
        }
        val afterLines = LineOffsetsUtil.create(after)
        val currentLines = LineOffsetsUtil.create(current)
        fun offset(line: Int) = if (line >= currentLines.lineCount) current.length else currentLines.getLineStart(line)

        val additions = mutableListOf<TextRange>()
        // Whole-line matches prevent shared words in different rows from inheriting recorded green.
        for (equal in DiffIterableUtil.create(changes, afterLines.lineCount, currentLines.lineCount)
            .iterateUnchanged()) {
            for ((startLine, endLine) in hunks) {
                val start = maxOf(startLine, equal.start1)
                val end = minOf(endLine, equal.end1)
                if (start < end) additions.add(
                    TextRange(
                        offset(start + equal.start2 - equal.start1),
                        offset(end + equal.start2 - equal.start1)
                    )
                )
            }
        }
        val deletions = hunks.filter { it.removedText.isNotEmpty() }.map { hunk ->
            val originalLine = hunk.startLine
            var mappedLine = originalLine
            for (change in changes) {
                if (originalLine < change.start1) break
                if (originalLine < change.end1) {
                    mappedLine = change.start2
                    break
                }
                mappedLine = originalLine + change.end2 - change.end1
            }
            InlineHunk(mappedLine, mappedLine, hunk.removedText)
        }
        return InlineReview(additions, deletions)
    }

    companion object {
        fun from(change: SessionFileChange): InlineFileDiff? {
            val recorded = SessionChangeDiff.from(change) ?: return null
            val before = StringUtil.convertLineSeparators(recorded.before)
            val after = StringUtil.convertLineSeparators(recorded.after)
            val fragments = try {
                ComparisonManager.getInstance()
                    .compareLines(before, after, ComparisonPolicy.DEFAULT, EmptyProgressIndicator())
            } catch (_: DiffTooBigException) {
                return null
            }
            return InlineFileDiff(after, fragments.map { fragment ->
                InlineHunk(
                    fragment.startLine2,
                    fragment.endLine2,
                    before.substring(fragment.startOffset1, fragment.endOffset1),
                )
            })
        }
    }
}

internal data class InlineHunk(val startLine: Int, val endLine: Int, val removedText: String)

internal data class InlineReview(val additions: List<TextRange>, val deletions: List<InlineHunk>)
