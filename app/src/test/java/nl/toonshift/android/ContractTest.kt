package nl.toonshift.android

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class ContractTest {
    @Test fun nasAlternateRoutesKeepTheExistingPinAndToken() {
        val primary = "https://192.168.1.4:5001/toonshift-home/"
        val alternate = "https://100.103.152.23:5001/toonshift-home/"
        val pin = "f".repeat(64)
        val key = "a".repeat(64)
        val addresses = org.json.JSONArray(listOf(primary, alternate,
            "https://203.0.113.1:5001/toonshift-home/", "https://100.103.152.23:5001/"))
        val configs = AlertConfig(primary,key,pin).stored(addresses)
        assertEquals(listOf(primary, alternate), configs.map { it.host })
        assertTrue(configs.all { it.pin == pin && it.token == key })
        assertEquals(listOf(primary), AlertConfig(primary,key,"").stored(addresses).map { it.host })
    }

    @Test fun geminiWavUsesItsOwnRateAndChannelCount() {
        for ((rate, channels) in listOf(24000 to 1, 48000 to 2)) {
            val wave = java.nio.ByteBuffer.allocate(52).order(java.nio.ByteOrder.LITTLE_ENDIAN)
            wave.put("RIFF".toByteArray()).putInt(44).put("WAVE".toByteArray())
            wave.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(channels.toShort())
            wave.putInt(rate).putInt(rate * channels * 2).putShort((channels * 2).toShort()).putShort(16)
            wave.put("data".toByteArray()).putInt(8).putLong(0)
            val pcm = GeminiVoice.pcm(wave.array(), "audio/wav")
            assertEquals(rate, pcm.rate)
            assertEquals(channels, pcm.channels)
            assertArrayEquals(ByteArray(8), pcm.bytes)
        }
    }

    @Test fun dutchVoiceListIncludesMultilingualVoicesAndGender() {
        val dutch = GeminiCatalogVoice("nl-nl-advisor-1", "nl-NL", "female", "Advisor")
        val shared = GeminiCatalogVoice("kore", "en-US", "female", "Kore")
        val english = GeminiCatalogVoice("en-us-advisor-1", "en-US", "male", "Advisor")
        assertEquals(listOf(dutch, shared), GeminiVoice.voicesForLanguage(listOf(shared, english, dutch), "nl-NL"))
        assertEquals("female", dutch.gender)
    }

    @Test fun offlineRecognitionNeverSubstitutesAnUnsupportedLanguage() {
        assertTrue(OfflineSpeechModel.supports(GeminiVoice.replyLanguage("nl-NL")))
        assertTrue(OfflineSpeechModel.supports(GeminiVoice.replyLanguage("en-GB")))
        assertFalse(OfflineSpeechModel.supports(GeminiVoice.replyLanguage("de-DE")))
        assertFalse(OfflineSpeechModel.supports(GeminiVoice.replyLanguage("fr-FR")))
    }

    @Test fun selectedLanguageFiltersVoicesAndMatchesHomeReplyContract() {
        val voices = listOf(GeminiCatalogVoice("dutch", "nl-NL"), GeminiCatalogVoice("english", "en-US"))
        assertEquals(listOf(voices[0]), GeminiVoice.voicesForLanguage(voices, "nl-NL"))
        assertEquals(listOf(voices[0]), GeminiVoice.voicesForLanguage(voices, "NL-nl"))
        assertTrue(GeminiVoice.voicesForLanguage(voices, "de-DE").isEmpty())
        assertEquals("nl", GeminiVoice.replyLanguage("nl-NL"))
        assertEquals("en", GeminiVoice.replyLanguage("en-GB"))
    }

    @Test fun missingSentenceAudioHasAnActionableFailure() {
        val failure = runCatching {
            GeminiVoice.audioData(JSONObject("""{"candidates":[{"finishReason":"OTHER"}]}"""))
        }.exceptionOrNull()
        assertEquals("Gemini returned no speech audio. Try again.", failure?.message)
        assertEquals("AAAA", GeminiVoice.audioData(JSONObject("""{
            "candidates":[{"content":{"parts":[{"text":"metadata"},{"inlineData":{"mimeType":"audio/L16;codec=pcm;rate=24000","data":"AAAA"}}]}}]
        }""")).data)
    }

    @Test fun geminiSendsTheCompleteReplyInOneRequest() {
        val reply = "Hallo. De temperatuur is 20,5 graden. Wil je verwarmen?"
        val request = GeminiVoice.audio("fixture-key", reply, "nl-nl-advisor-1", "nl-NL").request()
        val body = okio.Buffer()
        request.body!!.writeTo(body)
        val json = JSONObject(body.readUtf8())
        assertEquals("Read aloud in nl-NL: " + reply,
            json.getJSONArray("contents").getJSONObject(0).getJSONArray("parts").getJSONObject(0).getString("text"))
    }

    @Test fun missingRecentGasFallsBackToRateAndPreservesNegativeWatts() {
        val body = JSONObject("""{
            "electricity": {"value": -180, "unit": "W", "age_seconds": 4},
            "gas": {"value": 25, "unit": "L/h", "age_seconds": 3},
            "gas_recent": null
        }""")
        val live = UsageSnapshot.parse(body, 100)
        assertEquals(LiveEnergy(-180.0, "W", 96), live.electricity)
        assertEquals(LiveEnergy(25.0, "L/h", 97), live.gas)

        body.put("gas_recent", JSONObject("""{"value": 0, "unit": "L", "age_seconds": 1}"""))
        assertEquals(LiveEnergy(0.0, "L", 99), UsageSnapshot.parse(body, 100).gas)
    }

    @Test fun hourlyElectricityChartsKeepSignedSamples() {
        val body = JSONObject("""{
            "bars": [-180, 0, null, 50],
            "partial_bars": [false, false, true, false],
            "unit": "W", "total": null, "partial": true, "from": 0, "to": 3600
        }""")
        assertEquals(listOf(-180.0, 0.0, null, 50.0), EnergyChart.parse(body).bars)
    }

    @Test fun intervalCostRequiresTotalsAndAFlatTariff() {
        val chart = EnergyChart(
            bars = listOf(2.0, 0.0, null), partialBars = listOf(false, false, true),
            unit = "kWh", total = 2.0, partial = true, from = 0, to = 3600,
            estimatedCost = 0.48, unitPrice = 0.24
        )
        assertEquals(0.48, chart.intervalCost(0)!!, 0.000001)
        assertEquals(0.0, chart.intervalCost(1)!!, 0.0)
        assertNull(chart.intervalCost(2))
        assertNull(chart.copy(unit = "W").intervalCost(0))
        assertNull(chart.copy(unitPrice = null).intervalCost(0))
    }

    @Test fun privateHostsExcludeLoopbackAndNoncanonicalAddresses() {
        listOf("10.0.0.2", "192.168.1.9", "172.31.0.1").forEach { assertTrue(privateAddress(it)) }
        listOf("127.0.0.1", "192.168.1.009", "172.32.0.1", "8.8.8.8",
            "192.168.1.9:8000", "192.168.1.9@example.com").forEach { assertFalse(privateAddress(it)) }
    }
    @Test fun verifierMatchesTheToonHexTokenContract() {
        assertEquals("e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
            sha256(byteArrayOf()))
        val token = newSecret()
        assertTrue(Regex("[0-9a-f]{64}").matches(token))
        assertNotEquals(token, newSecret())
    }
}
