package com.hazia.amicorum.domain

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

// SPEC:R47: facts about a person, a free list of label and text.
class FactsTest {
    private val ana = Friend(id = "ana", name = "Ana")

    @Test fun aFactIsTrimmedDatedAndABlankLabelReadsAsNote() {
        val (f, fact) = withFact(ana, "  Pets ", " A cat, Miso ", "2026-12-14", id = "f1")!!
        assertEquals(Fact("f1", "Pets", "A cat, Miso", "2026-12-14"), fact)
        assertEquals(listOf(fact), f.facts)
        assertEquals(FACT_NO_LABEL, withFact(ana, " ", "Likes figs", "2026-12-14")!!.second.label)
    }

    @Test fun aFactWithNoTextIsNotAFact() {
        assertNull(withFact(ana, "Job", "   ", "2026-12-14"))
    }

    @Test fun editingRewritesInPlaceAndMovesTheLearnedDay() {
        val f = ana.copy(facts = listOf(Fact("f1", "Job", "Baker", "2025-01-01"), Fact("f2", "Pets", "Cat", "2025-01-01")))
        val edited = withFactEdited(f, "f1", "Job", "Head baker", "2026-12-14")!!
        assertEquals(listOf(Fact("f1", "Job", "Head baker", "2026-12-14"), f.facts[1]), edited.facts)
        assertNull("nothing changed", withFactEdited(f, "f1", " Job", "Baker ", "2026-12-14"))
        assertNull("blank text", withFactEdited(f, "f1", "Job", " ", "2026-12-14"))
        assertNull("no such fact", withFactEdited(f, "nope", "Job", "x", "2026-12-14"))
    }

    @Test fun factsAreWrittenEvenWhenEmptyAndAnOldRecordReadsWithNone() {
        // Empty is written out, so a save that removes the last fact replaces the stored list.
        val plain = DomainJson.encodeToString(Friend.serializer(), ana)
        assertTrue(plain.contains(""""facts":[]"""))
        val withOne = ana.copy(facts = listOf(Fact("f1", "Job", "Baker", "2026-12-14")))
        val text = DomainJson.encodeToString(Friend.serializer(), withOne)
        assertTrue(text.contains(""""facts":[{"id":"f1","label":"Job","text":"Baker","learned":"2026-12-14"}]"""))
        assertEquals(withOne, DomainJson.decodeFromString(Friend.serializer(), text))
        // A forgetmenot record has no facts field at all.
        assertEquals(emptyList<Fact>(), DomainJson.decodeFromString(Friend.serializer(), """{"id":"ana","name":"Ana"}""").facts)
    }

    @Test fun aConflictKeepsTheFactsOfBothSidesAndTheWinnersWording() {
        val winner = ana.copy(facts = listOf(Fact("f1", "Job", "Head baker"), Fact("f2", "Pets", "Cat")))
        val other = ana.copy(facts = listOf(Fact("f1", "Job", "Baker"), Fact("f3", "Food", "No coriander")))
        val m = mergeFriendLogs(winner, other)
        assertEquals(listOf("Head baker", "Cat", "No coriander"), m.facts.map { it.text })
        assertTrue(logsDiffer(m, winner))
        assertFalse(logsDiffer(mergeFriendLogs(winner, winner), winner))
    }

    @Test fun aFactRewordedLaterOnTheLosingPhoneKeepsTheNewerWording() {
        val winner = ana.copy(facts = listOf(Fact("f1", "Job", "Baker", "2026-11-01")))
        val other = ana.copy(facts = listOf(Fact("f1", "Job", "Head baker", "2026-12-10")))
        val m = mergeFriendLogs(winner, other)
        assertEquals(listOf("Head baker"), m.facts.map { it.text })
        assertTrue(logsDiffer(m, winner))
        // On the same day, the winner's wording stays.
        val sameDay = mergeFriendLogs(winner, ana.copy(facts = listOf(Fact("f1", "Job", "Chef", "2026-11-01"))))
        assertEquals(listOf("Baker"), sameDay.facts.map { it.text })
    }

    @Test fun aBackupDropsBrokenFactsAndKeepsTheRest() {
        val rec = """{"id":"ana","name":"Ana","facts":[""" +
            """{"id":"f1","label":"Job","text":"Baker","learned":"2026-12-14"},""" +
            """{"id":"f2","label":"Pets","text":"  "},""" + // no text
            """{"id":"../x","label":"Bad id","text":"x"},""" +
            """"just a string",""" +
            """{"id":"f3","label":7,"text":"Likes figs","learned":"last spring"}]}"""
        val out = validateBackupData(mapOf("fm_friend:ana" to rec), listOf("fm_friend:ana"))!!
        val facts = (out.getValue("fm_friend:ana") as JsonObject)["facts"] as JsonArray
        assertEquals(listOf("f1", "f3"), facts.map { (it as JsonObject)["id"]!!.jsonPrimitive.content })
        val f3 = facts[1] as JsonObject
        assertFalse("a label that is not text is dropped", "label" in f3)
        assertFalse("a learned day that is not a day is dropped", "learned" in f3)
        val decoded = DomainJson.decodeFromJsonElement(Friend.serializer(), out.getValue("fm_friend:ana"))
        assertEquals(Fact("f3", "", "Likes figs", null), decoded.facts[1])
    }

    @Test fun aBackupWhoseFactsAreNotAListIsRefused() {
        assertNull(validateBackupData(mapOf("fm_friend:ana" to """{"id":"ana","facts":"Baker"}"""), listOf("fm_friend:ana")))
    }
}
