/*
 * Copyright (C) 2026 The AlphaDroid Project
 *
 * Licensed under the Apache License, Version 2.0 (the "License");
 * you may not use this file except in compliance with the License.
 * You may obtain a copy of the License at
 *
 *      http://www.apache.org/licenses/LICENSE-2.0
 *
 * Unless required by applicable law or agreed to in writing, software
 * distributed under the License is distributed on an "AS IS" BASIS,
 * WITHOUT WARRANTIES OR CONDITIONS OF ANY KIND, either express or implied.
 * See the License for the specific language governing permissions and
 * limitations under the License.
 */

package com.android.axion.quicklook

/**
 * Whether a sports payload is shaped like a scoreboard.
 *
 * Smartspace's `FEATURE_SPORTS` covers at least five shapes and only one of them — two teams
 * with two scores — fits a score/team-column UI. The rest are live-stat snapshots, matchup
 * previews and "see more" call-to-actions, which render as `54 min, 2 shots` versus
 * `See more st…` if they reach that layout. Third-party sports notifications reach the same
 * layout by a different route and are not screened at all upstream.
 *
 * This lives in the client library because both sides of that split need the same answer:
 * QuickLook decides whether a Smartspace target becomes a sports target at all, and SystemUI
 * decides which card to draw for an event that already exists. Two copies of this rule drift.
 */
object SportsShape {

    /**
     * Tokens that a stat line, period marker or call-to-action contains and a club name does
     * not. Matched on word boundaries, so `Cardinals` survives `card` and `Reds` survives a
     * hypothetical `red`.
     *
     * Colour words are deliberately absent: `red` would be matched inside Red Sox, Red Wings,
     * Red Bulls and Red Bull Salzburg, and the only stat it appears in is a red card, which
     * `card` already catches.
     */
    private val NON_TEAM_TOKENS =
        Regex(
            """\b(vs|min|mins|minute|minutes|shot|shots|goal|goals|assist|assists|possession|""" +
                """corner|corners|pass|passes|yard|yards|foul|fouls|offside|offsides|save|""" +
                """saves|card|cards|yellow|rebound|rebounds|hits|hit|inning|innings|period|""" +
                """periods|quarter|quarters|set|sets|game|games|match|matches|fixture|stat|""" +
                """stats|see more|see full|kick off|kick-off|kickoff|matchup|preview|""" +
                """highlights|summary|live score|latest score|formation|lineup|tackle|tackles|""" +
                """touchdown|field goal|extra point|safety|sack|interception|era|rbi|""" +
                """strikeout|walk|double|triple|homerun|home run|at bat|innings pitched)\b""",
            RegexOption.IGNORE_CASE,
        )

    /**
     * True when [s] reads like a team, club or athlete name rather than a stat line or CTA.
     *
     * Digits are allowed. Rejecting every string containing one is tempting and wrong: it
     * throws away the 76ers, the 49ers, Schalke 04, Hannover 96 and 1. FC Köln. The token list
     * above already rejects every stat line those digits were meant to catch — a number is only
     * ever a stat *next to* a unit, and the unit is a token. All a name has to prove here is
     * that it contains a letter at all.
     */
    fun isLikelyTeamName(s: String?): Boolean {
        if (s.isNullOrBlank()) return false
        val t = s.trim()
        if (t.length < 2 || t.length > 40) return false
        if (t.none { it.isLetter() }) return false
        return !NON_TEAM_TOKENS.containsMatchIn(t)
    }

    /** True for a plausible score: 1–3 digits, optionally with a shootout total in parens. */
    fun isPlausibleScore(s: String?): Boolean {
        if (s.isNullOrBlank()) return false
        val t = s.trim()
        if (t.length > 8) return false
        return t.matches(Regex("""\d{1,3}(\s*\(\d{1,2}\))?"""))
    }

    /**
     * The single question both call sites ask. Two shapes qualify:
     *  - a live or final scoreboard: two team names and two scores;
     *  - a pre-game preview: two team names and no scores yet.
     *
     * A half-filled payload — one score, one team, scores without names — is not a scoreboard.
     * Drawing it as one is the bug this exists to prevent.
     */
    fun isScoreboard(team1: String?, team2: String?, score1: String?, score2: String?): Boolean {
        if (!isLikelyTeamName(team1) || !isLikelyTeamName(team2)) return false
        if (isPlausibleScore(score1) && isPlausibleScore(score2)) return true
        return score1.isNullOrBlank() && score2.isNullOrBlank()
    }
}
