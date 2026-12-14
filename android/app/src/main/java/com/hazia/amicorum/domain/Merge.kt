package com.hazia.amicorum.domain

// Port of www/js/lib/merge.js: merging two copies of a friend (SPEC §3 "Resolving a record conflict").
//
// contacts, notes, dates, gifts and facts grow by one entry at a time, each with its own id: a
// reach-out logged on one phone and a note written on another are both worth keeping, whichever
// copy wins the other fields. A fact on both sides keeps the copy written on the later day; on the
// same day, the winner's. The app runs this on the raw JSON (data/Conflicts.kt); keep the two alike.

/**
 * [winner]'s fields, plus every entry of [other]'s logs that winner lacks (matched by id, and
 * only entries that have one). An entry removed on one side and still present on the other
 * comes back: there is no record of removals, and keeping a logged reach-out beats losing one.
 */
fun mergeFriendLogs(winner: Friend, other: Friend?): Friend {
    if (other == null) return winner
    return winner.copy(
        contacts = union(winner.contacts, other.contacts) { it.id },
        notes = union(winner.notes, other.notes) { it.id },
        dates = union(winner.dates, other.dates) { it.id },
        gifts = union(winner.gifts, other.gifts) { it.id },
        facts = union(newerFacts(winner.facts, other.facts), other.facts) { it.id },
    )
}

/** [mine], each fact replaced by [theirs]' copy when that one was written on a later day. */
private fun newerFacts(mine: List<Fact>, theirs: List<Fact>): List<Fact> {
    val byId = theirs.associateBy { it.id }
    return mine.map { f -> byId[f.id]?.takeIf { (it.learned ?: "") > (f.learned ?: "") } ?: f }
}

private inline fun <T> union(mine: List<T>, theirs: List<T>, id: (T) -> String): List<T> {
    val have = mine.mapTo(HashSet(), id)
    val extra = theirs.filter { id(it).isNotEmpty() && id(it) !in have }
    return if (extra.isEmpty()) mine else mine + extra
}

/** True when merging added something, so the merged copy has to be written. */
fun logsDiffer(a: Friend, b: Friend): Boolean =
    a.contacts.size != b.contacts.size || a.notes.size != b.notes.size ||
        a.dates.size != b.dates.size || a.gifts.size != b.gifts.size || a.facts != b.facts
