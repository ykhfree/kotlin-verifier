package kv.sidecar

/**
 * A `reviewed` note that [restamped] changed: [what] names its subject, [line] is its line, [old] the fingerprint it
 * recorded, [new] the one its subject has now. With an [old] the note was cleared, without one it was stamped.
 */
data class Restamp(
    val what: String,
    val line: Int,
    val old: String?,
    val new: String,
) {
    val cleared: Boolean get() = old != null
}

/** A `reviewed` note with its fingerprint, if any. The parser allows neither a line break nor an escape in a string. */
private val NOTE = Regex("""reviewed\s*"[^"\n]*"(\s*sha256\s*"[^"\n]*")?""")

/**
 * Sidecar [text] with its `reviewed` notes brought in line with their subjects, and the notes that changed. Subjects:
 * each intent clause (its text and source lines), the vocabulary (DESIGN-E 12.3), each `scope` and `exclude`
 * (DESIGN-C.md 10.10). If a subject changed after its note was stamped, the note is cleared: its person did not read
 * the text as it is now. Its line breaks stay, so that positions do not move. A note without a fingerprint gets one: a
 * person writes the note first, then this function. Trusted declarations and key parts keep theirs: their unit
 * includes Kotlin text, which only `kv resolve` reads. Throws [SidecarException] if [text] does not parse.
 */
fun restamped(
    file: String,
    text: String,
): Pair<String, List<Restamp>> {
    val s = parseSidecar(file, text)
    val lineStarts = text.split("\n").runningFold(0) { at, line -> at + line.length + 1 }
    val changed = mutableListOf<Restamp>()
    val edits = mutableListOf<Pair<IntRange, String>>()
    fun stamp(
        what: String,
        at: SPos,
        recorded: String?,
        reviewed: String,
    ) {
        val now = reviewFingerprint(reviewed)
        if (now == recorded) return
        val note = NOTE.matchAt(text, lineStarts[at.line - 1] + at.col - 1)!!
        edits += note.range to if (recorded == null) "${note.value} sha256 \"$now\"" else note.value.filter { it == '\n' }
        changed += Restamp(what, at.line, recorded, now)
    }
    for ((what, item) in s.intentClauses()) item.reviewPos?.let { stamp(what, it, item.sha256, item.reviewedText) }
    s.vocabularyReviews.forEach { v -> v.reviewPos?.let { stamp("the vocabulary", it, v.sha256, s.vocabularyText) } }
    s.scopes.forEach { d -> d.reviewPos?.let { stamp("scope \"${d.target}\"", it, d.sha256, d.unit) } }
    s.excludes.forEach { d -> d.reviewPos?.let { stamp("exclude \"${d.anchor}\"", it, d.sha256, d.unit) } }
    return edits.sortedByDescending { it.first.first }.fold(text) { t, (range, new) -> t.replaceRange(range, new) } to changed
}
