package com.hazia.amicorum.domain

// Facts about a person (SPEC R47): a growing list of label and text, not a form to fill.

/** The labels offered as one-tap chips on the fact sheet; any other label can be typed. */
val FACT_LABELS = listOf("Job", "Company", "Lives in", "Partner", "Kids", "Pets", "Food", "Allergies", "Interests")

/** The label a fact typed without one is saved under. */
const val FACT_NO_LABEL = "Note"

/**
 * [f] with a new fact, and the fact. [label] and [text] are trimmed and a blank label reads as
 * [FACT_NO_LABEL]; null when [text] is blank, since a fact with nothing in it says nothing.
 */
fun withFact(f: Friend, label: String, text: String, today: String, id: String = uid()): Pair<Friend, Fact>? {
    val t = text.trim().ifEmpty { return null }
    val fact = Fact(id = id, label = label.trim().ifEmpty { FACT_NO_LABEL }, text = t, learned = today)
    return f.copy(facts = f.facts + fact) to fact
}

/**
 * [f] with fact [id] rewritten in place, its learned day moved to [today]; null when there is no
 * such fact, the text is blank, or nothing changed.
 */
fun withFactEdited(f: Friend, id: String, label: String, text: String, today: String): Friend? {
    val old = f.facts.firstOrNull { it.id == id } ?: return null
    val t = text.trim().ifEmpty { return null }
    val l = label.trim().ifEmpty { FACT_NO_LABEL }
    if (l == old.label && t == old.text) return null
    return f.copy(facts = f.facts.map { if (it.id == id) it.copy(label = l, text = t, learned = today) else it })
}

/** The facts as the page lists them: in the order they were added, so a person's page stays put. */
fun factsOf(f: Friend): List<Fact> = f.facts.filter { it.text.isNotBlank() }
