package com.fitcompanion.core

/** What a coach question is about, so the app only gathers what's relevant to it. */
enum class Topic { PUSHUPS, TRIP, WORKOUT, SLEEP, HEART, CHALLENGE, GENERAL }

object QuestionTopic {
    private fun has(t: String, vararg words: String) = words.any { Regex("\\b$it").containsMatchIn(t) }

    fun of(question: String): Set<Topic> {
        val t = question.lowercase()
        val out = mutableSetOf<Topic>()
        if (has(t, "push-?ups?", "push ups?", "press-?ups?")) out += Topic.PUSHUPS
        // A trip needs a place to go to: "from X to Y", "I'm at X ... to Y", or "walk/run/head (over) to Y".
        val trip = Regex("\\b(from|i'm at|i am at|i'm in|i am in)\\b.{3,}\\bto\\b\\s+\\S").containsMatchIn(t) ||
            Regex("\\b(walk|walking|run|running|jog|jogging|head|heading|go|going|get)\\s+(over\\s+|down\\s+|up\\s+|back\\s+)?to\\s+(the\\s+)?[a-z0-9]").containsMatchIn(t)
        if (trip && Topic.PUSHUPS !in out) out += Topic.TRIP
        if (Topic.PUSHUPS !in out && has(t, "run", "walk", "jog", "workout", "pace", "hill", "splits?", "km\\b", "distance", "exercise", "training"))
            out += Topic.WORKOUT
        if (has(t, "sleep", "slept", "bed", "tired", "rest\\b")) out += Topic.SLEEP
        if (has(t, "heart", "hrv", "bpm", "resting", "recovery", "readiness", "stress")) out += Topic.HEART
        if (has(t, "challenge", "everest", "journey", "goal", "noosa", "ocean road", "milestone")) out += Topic.CHALLENGE
        if (out.isEmpty()) out += Topic.GENERAL
        return out
    }
}
