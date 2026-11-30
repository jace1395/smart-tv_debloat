package com.gathin.tvhome;

import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

public class FootballScheduleServiceTest {

    @Test
    public void tierPriorityClassification() {
        assertEquals(FootballScheduleService.TIER_ISL, FootballScheduleService.classifyTier(
                FootballScheduleService.TIER_ISL, "Mohun Bagan Super Giant", "Kerala Blasters",
                "Mohun Bagan Super Giant vs Kerala Blasters", "ind.1", ""));

        assertEquals(FootballScheduleService.TIER_ISL, FootballScheduleService.classifyTier(
                0, "East Bengal FC", "Bengaluru FC",
                "East Bengal FC vs Bengaluru FC", "", ""));

        assertEquals(FootballScheduleService.TIER_ILEAGUE, FootballScheduleService.classifyTier(
                FootballScheduleService.TIER_ILEAGUE, "Gokulam Kerala FC", "Churchill Brothers",
                "Gokulam Kerala FC vs Churchill Brothers", "ind.2", ""));

        assertEquals(FootballScheduleService.TIER_ILEAGUE, FootballScheduleService.classifyTier(
                0, "Rajasthan United FC", "Chanmari FC",
                "Rajasthan United FC vs Chanmari FC", "regular-season", "s:600~l:18505~e:401930691"));

        // Crucial bug fix verification: Mohammedan SC in an I-League competition (l:18505 or ind.2)
        // MUST be classified as TIER_ILEAGUE (Tier 2), NEVER TIER_ISL (Tier 1)!
        assertEquals(FootballScheduleService.TIER_ILEAGUE, FootballScheduleService.classifyTier(
                0, "Gokulam Kerala FC", "Mohammedan SC",
                "Gokulam Kerala FC at Mohammedan SC", "regular-season", "s:600~l:18505~e:401930690"));

        assertEquals(FootballScheduleService.TIER_ILEAGUE, FootballScheduleService.classifyTier(
                0, "Mohammedan SC", "Real Kashmir FC",
                "Mohammedan SC vs Real Kashmir FC", "ind.2", ""));

        // When Mohammedan SC plays in ISL (ind.1 or l:18504/18506), it is TIER_ISL (Tier 1)
        assertEquals(FootballScheduleService.TIER_ISL, FootballScheduleService.classifyTier(
                0, "Mohammedan SC", "Mumbai City FC",
                "Mohammedan SC vs Mumbai City FC", "ind.1", "s:600~l:18504~e:401930100"));

        assertEquals(FootballScheduleService.TIER_ISL, FootballScheduleService.classifyTier(
                0, "Bengaluru FC", "Mumbai City FC",
                "Bengaluru FC vs Mumbai City FC", "ind.1", "s:600~l:18504~e:401930101"));

        assertEquals(FootballScheduleService.TIER_INDIA, FootballScheduleService.classifyTier(
                0, "India", "Maldives",
                "India vs Maldives", "group-stage", "s:600~l:18914~e:401932726"));

        assertEquals(FootballScheduleService.TIER_INDIA, FootballScheduleService.classifyTier(
                0, "New Zealand", "India",
                "New Zealand vs India", "2026-international-friendly", ""));

        assertEquals(FootballScheduleService.TIER_OTHER_FOOTBALL, FootballScheduleService.classifyTier(
                0, "Bangladesh", "Sri Lanka",
                "Bangladesh vs Sri Lanka", "group-stage", "s:600~l:18914~e:401932727"));

        assertEquals(FootballScheduleService.TIER_OTHER_FOOTBALL, FootballScheduleService.classifyTier(
                0, "Real Madrid", "Barcelona",
                "Real Madrid vs Barcelona", "la-liga", ""));
    }

    @Test
    public void substringFalsePositivesExcluded() {
        assertFalse(FootballScheduleService.isIndiaTeam("Independiente Petrolero"));
        assertFalse(FootballScheduleService.isIndiaTeam("Indiana Hoosiers"));
        assertTrue(FootballScheduleService.isIndiaTeam("India"));
        assertTrue(FootballScheduleService.isIndiaTeam("Indian"));
        assertTrue(FootballScheduleService.isIndiaTeam("Indian Football Team"));
        assertTrue(FootballScheduleService.isIndiaTeam("India Women"));

        assertFalse(FootballScheduleService.isIslText("Carlisle United vs Isle of Man"));
        assertFalse(FootballScheduleService.isIslText("Iceland vs Israel"));
        assertTrue(FootballScheduleService.isIslText("Football || ISL Live"));
        assertTrue(FootballScheduleService.isIslText("Mumbai City vs FC Goa"));

        assertFalse(FootballScheduleService.isILeagueText("Real Madrid vs Manchester City"));
        assertTrue(FootballScheduleService.isILeagueText("Gokulam Kerala FC vs Rajasthan United"));
        assertTrue(FootballScheduleService.isILeagueText("Churchill Brothers vs Dempo SC"));
    }

    @Test
    public void kickoffWindowOnlyMatchesLiveOrActivePre() {
        long kickoff = 1_700_000_000_000L;
        FootballScheduleService.FootballMatch preIndia = new FootballScheduleService.FootballMatch(
                "1", "India vs Maldives", "India", "Maldives", "group-stage",
                kickoff, "pre", FootballScheduleService.TIER_INDIA, 4);

        assertFalse(preIndia.isEligibleToStream(kickoff - 30 * 60_000L)); // 30 min early: DO NOT launch/switch
        assertFalse(preIndia.isEligibleToStream(kickoff - 6 * 60_000L));  // 6 min early: not eligible yet
        assertTrue(preIndia.isEligibleToStream(kickoff - 5 * 60_000L));   // Exactly 5 min early: ELIGIBLE!
        assertTrue(preIndia.isEligibleToStream(kickoff - 3 * 60_000L));   // 3 min early: eligible
        assertTrue(preIndia.isEligibleToStream(kickoff + 120_000L));       // 2 min after kickoff: eligible
        assertTrue(preIndia.isEligibleToStream(kickoff + 120 * 60_000L)); // 120 min later (late 2nd half / stoppage): STILL eligible
        assertFalse(preIndia.isEligibleToStream(kickoff + 150 * 60_000L)); // 150 min later: match cycle over (145m limit)

        FootballScheduleService.FootballMatch postIndia = new FootballScheduleService.FootballMatch(
                "1", "India vs Maldives", "India", "Maldives", "group-stage",
                kickoff, "post", FootballScheduleService.TIER_INDIA, 4);
        assertFalse(postIndia.isEligibleToStream(kickoff + 120_000L));
    }

    @Test
    public void parseIsoTimeSupportsMinutePrecisionAndOffsets() {
        long tShort = FootballScheduleService.parseIsoTime("2026-11-11T09:30Z");
        long tFull = FootballScheduleService.parseIsoTime("2026-11-11T09:30:00Z");
        long tIst = FootballScheduleService.parseIsoTime("2026-11-11T15:00:00+05:30");
        assertTrue(tShort > 0L);
        assertEquals(tFull, tShort);
        assertEquals(tFull, tIst);
        assertEquals(0L, FootballScheduleService.parseIsoTime("invalid"));
    }
}

