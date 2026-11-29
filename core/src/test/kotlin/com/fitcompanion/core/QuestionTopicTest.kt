package com.fitcompanion.core

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class QuestionTopicTest {
    @Test fun pushupQuestionIsOnlyPushups() {
        val q = "I just did 25 push-ups in 41 seconds (counted by the phone, camera, front-on). Form checks: Depth: GOOD; Tempo: WORK_ON (slowed down towards the end). How is my form, what should I fix first, and how should I build on this?"
        val t = QuestionTopic.of(q)
        assertTrue(Topic.PUSHUPS in t)
        assertFalse(t.toString(), Topic.TRIP in t)
        assertFalse(t.toString(), Topic.WORKOUT in t)
    }

    @Test fun tripIsTrip() {
        assertTrue(Topic.TRIP in QuestionTopic.of("I'm at 83 Burleigh Street Spring Hill and want to walk to Woolworths at the end of Queen Street"))
        assertTrue(Topic.TRIP in QuestionTopic.of("how long to walk to the top of Mount Coot-tha?"))
    }

    @Test fun runQuestionIsWorkout() {
        val t = QuestionTopic.of("How did my run go this morning?")
        assertTrue(Topic.WORKOUT in t); assertFalse(Topic.TRIP in t)
    }

    @Test fun vagueIsGeneral() { assertEquals(setOf(Topic.GENERAL), QuestionTopic.of("How am I doing?")) }
}
