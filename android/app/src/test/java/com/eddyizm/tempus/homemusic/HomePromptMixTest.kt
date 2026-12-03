package com.eddyizm.tempus.homemusic

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class HomePromptMixTest {
    @Test
    fun parsesPromptMixOutAndMapsLibraryAndCatalogTracksToQueue() {
        val raw = """
            {
              "prompt": "ночной синтвейв для дороги",
              "status": "ok",
              "message": "Подобрал 2 трека под ночную поездку.",
              "model_status": "llm",
              "model_note": "Gemini Flash",
              "history_status": "personalized",
              "tracks": [
                {
                  "ref": "nd:song-42",
                  "nd_song_id": "song-42",
                  "owned": true,
                  "title": "Nightcall",
                  "artist": "Kavinsky",
                  "album": "OutRun",
                  "duration_s": 258.4,
                  "genre": "Synthwave",
                  "year": 2010,
                  "score": 0.94,
                  "prompt_score": 0.92,
                  "taste_score": 0.88,
                  "familiar": true,
                  "reason": "плотный ночной синт"
                },
                {
                  "ref": "dz:9001",
                  "nd_song_id": null,
                  "owned": false,
                  "title": "Resonance",
                  "artist": "HOME",
                  "duration_s": 212.0,
                  "familiar": false,
                  "reason": "атмосфера ночной трассы"
                }
              ],
              "comparison": {
                "baseline_count": 20,
                "overlap_count": 3,
                "unique_to_prompt": 17,
                "summary": "17 новых совпадений под запрос"
              },
              "cost_usd": 0.0004
            }
        """.trimIndent()

        val parsed = HubClient.gson.fromJson(raw, HubPromptMix::class.java)
        assertEquals("ok", parsed.status)
        assertEquals("llm", parsed.modelStatus)
        assertEquals(2, parsed.tracks.size)
        assertTrue(parsed.tracks[0].familiar)
        assertFalse(parsed.tracks[1].familiar)

        val queue = PromptMixLogic.toQueueItems(parsed)
        assertEquals(2, queue.size)
        assertEquals("song-42", queue[0].songId)
        assertEquals("nd:song-42", queue[0].ref)
        assertEquals("assistant:recommend", queue[0].context)

        assertNull(queue[1].songId)
        assertEquals("dz:9001", queue[1].ref)
        assertEquals("assistant:recommend", queue[1].context)

        assertEquals(
            "ИИ + история вкусов · Gemini Flash · 17 новых совпадений под запрос",
            PromptMixLogic.buildMetaText(parsed, "ИИ + история вкусов", "Умный локальный разбор"),
        )
    }

    @Test
    fun formatsDurationsAndFallbackMetaCleanly() {
        assertEquals("4:18", PromptMixLogic.formatDuration(258.4))
        assertEquals("0:09", PromptMixLogic.formatDuration(9.0))
        assertEquals("", PromptMixLogic.formatDuration(null))
        assertEquals("", PromptMixLogic.formatDuration(0.0))

        val fallback = HubPromptMix().apply {
            status = "no_matches"
            modelStatus = "local_fallback"
            message = "Точных совпадений не нашлось"
        }
        assertEquals(
            "Умный локальный разбор",
            PromptMixLogic.buildMetaText(fallback, "ИИ + история вкусов", "Умный локальный разбор"),
        )

        val track = HubPromptMixTrack().apply {
            familiar = true
            reason = "жанр Synthwave"
        }
        assertEquals(
            "Знакомый вкус · жанр Synthwave",
            PromptMixLogic.trackReasonText(track, "Знакомый вкус"),
        )
    }
}
