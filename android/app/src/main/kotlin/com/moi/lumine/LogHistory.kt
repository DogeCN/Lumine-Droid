package com.moi.lumine

/**
 * Join a persisted log suffix with the live ring without repeating records
 * written through both paths. Only the persisted tail can overlap the live
 * prefix: matching a live sequence in the middle of older history would
 * incorrectly discard newer live records.
 */
internal fun mergeLogHistory(persisted: List<String>, live: List<String>): List<String> {
    if (persisted.isEmpty()) return live
    if (live.isEmpty()) return persisted
    // A repeated restore can see the previous merged ring as the live side.
    // If the disk already starts with that complete ring, there is no new
    // live suffix to append (and appending would duplicate the whole ring).
    if (live.size <= persisted.size && persisted.take(live.size) == live) return persisted

    val maxOverlap = minOf(persisted.size, live.size)
    for (candidate in maxOverlap downTo 1) {
        val diskStart = persisted.size - candidate
        var matches = true
        for (index in 0 until candidate) {
            if (persisted[diskStart + index] != live[index]) {
                matches = false
                break
            }
        }
        if (matches) return persisted + live.drop(candidate)
    }
    return persisted + live
}

private val logTimestamp = Regex(
    """(\d{4}[-/]\d{2}[-/]\d{2} \d{2}:\d{2}:\d{2})(?:[.,](\d{1,6}))?"""
)

/**
 * Return records in stable oldest-first order. Lines without a timestamp are
 * kept with the preceding record so stack traces and continuation lines do
 * not become independent, incorrectly sorted rows. If an untimestamped record
 * cannot be placed safely, the original sequence is retained.
 */
internal fun chronologicalLogLines(lines: List<String>): List<String> {
    if (lines.size < 2) return lines

    val records = mutableListOf<Pair<String?, MutableList<String>>>()
    lines.forEach { line ->
        val match = logTimestamp.find(line)
        val key = match?.let { found ->
            val date = found.groupValues[1].replace('/', '-')
            val fraction = found.groupValues[2].padEnd(6, '0')
            "$date.$fraction"
        }
        if (key == null && records.isNotEmpty()) {
            records.last().second.add(line)
        } else {
            records.add(key to mutableListOf(line))
        }
    }

    // Do not guess where an untimestamped record belongs when timestamps are
    // incomplete. In particular, preserve old producers' original ordering.
    if (records.size < 2 || records.any { it.first == null }) return lines
    return records.sortedBy { it.first.orEmpty() }.flatMap { it.second }
}
