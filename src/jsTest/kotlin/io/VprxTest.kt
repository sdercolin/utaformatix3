package io

import core.exception.IllegalFileException
import core.external.JsZip
import core.model.ExportNotification
import core.model.ExportResult
import core.model.FeatureConfig
import core.model.Format
import core.model.ImportParams
import core.model.Pitch
import core.process.fillRests
import core.process.lyrics.LyricsMappingRequest
import core.process.lyrics.mapLyrics
import core.process.phonemes.mapPhonemes
import helpers.toFile
import helpers.zippedFile
import kotlinx.coroutines.DelicateCoroutinesApi
import kotlinx.coroutines.GlobalScope
import kotlinx.coroutines.await
import kotlinx.coroutines.promise
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(DelicateCoroutinesApi::class)
class VprxTest {
    private val params = ImportParams()
    private val pitchFeatures = listOf(FeatureConfig.ConvertPitch)

    @Test
    fun testParseNotesAndDirectPitch() =
        GlobalScope.promise {
            val file =
                zippedFile(
                    "sample.vprx",
                    "Project/sequence.json",
                    """
                    {"tracks":[
                      {"type":1,"name":"Audio","parts":[{"pos":0,"duration":null,"wav":{"name":"test.wav"}}]},
                      {"type":2,"name":"Voice","parts":[{"pos":480,"notes":[
                        {"pos":120,"duration":240,"number":60,"lyric":"la","phoneme":"l a","directPitches":[
                          {"pos":-1,"value":10.0},{"pos":12,"value":25.5},{"pos":36,"value":"ZeroPitch"}
                        ]}
                      ]}]}
                    ]}
                    """.trimIndent(),
                )
            val project = Format.Vprx.parser(listOf(file), params)
            val track = project.tracks.single()
            val note = track.notes.single()
            assertEquals(600L, note.tickOn)
            assertEquals("l a", note.phoneme)
            assertEquals(listOf(599L to 60.1, 612L to 60.255, 636L to null), track.pitch?.data)
            val simple = Format.Vprx.parser(listOf(file), ImportParams(simpleImport = true))
            assertNull(simple.tracks.single().pitch)
        }

    @Test
    fun testParseMergesPitchTransitionStoredOnBothNotes() =
        GlobalScope.promise {
            val file =
                zippedFile(
                    "transitions.vprx",
                    "Project/sequence.json",
                    """
                    {"tracks":[
                      {"type":2,"parts":[{"pos":0,"notes":[
                        {"pos":0,"duration":120,"number":65,"directPitches":[
                          {"pos":110,"value":699.5},{"pos":128,"value":625}
                        ]},
                        {"pos":120,"duration":120,"number":72,"directPitches":[
                          {"pos":-10,"value":-0.5},{"pos":8,"value":4},{"pos":25,"value":"ZeroPitch"}
                        ]}
                      ]}]}
                    ]}
                    """.trimIndent(),
                )
            val project = Format.Vprx.parser(listOf(file), params)
            val pitch = checkNotNull(project.tracks.single().pitch)
            assertEquals(listOf(110L, 119L, 120L, 128L, 145L), pitch.data.map { it.first })
            listOf(71.995, 72.0175, 72.02, 72.04).zip(pitch.data).forEach { (value, point) ->
                assertEquals(value, checkNotNull(point.second), absoluteTolerance = 0.00001)
            }
            assertNull(pitch.data.last().second)
        }

    @Test
    fun testParseGlobalTempoAndPitchBend() =
        GlobalScope.promise {
            val file =
                zippedFile(
                    "standard.vprx",
                    "Project/sequence.json",
                    """
                    {
                      "masterTrack":{"tempo":{"global":{"isEnabled":true,"value":13750},"events":[{"pos":0,"value":9000}]}},
                      "tracks":[{"type":0,"parts":[{"pos":240,"notes":[{"pos":0,"duration":120,"number":60}],"controllers":[
                        {"name":"pitchBend","events":[{"pos":24,"value":8191},{"pos":48,"value":8191}]},
                        {"name":"pitchBendSens","events":[{"pos":48,"value":12}]}
                      ]}]}]
                    }
                    """.trimIndent(),
                )
            val project = Format.Vprx.parser(listOf(file), params)

            assertEquals(137.5, project.tempos.single().bpm)
            assertEquals(0L, project.tempos.single().tickPosition)
            val pitch = checkNotNull(project.tracks.single().pitch)
            assertFalse(pitch.isAbsolute)
            assertEquals(listOf(264L to 2.0, 288L to 12.0), pitch.data)
        }

    @Test
    fun testParseRejectsZipWithoutSequence() =
        GlobalScope.promise {
            val file = zippedFile("broken.vprx", "Project/other.json", "{}")
            assertFailsWith<IllegalFileException.IllegalVprxFile> {
                Format.Vprx.parser(listOf(file), params)
            }
        }

    @Test
    fun testGenerateRelativePitch() =
        GlobalScope.promise {
            val original = Format.Vprx.parser(listOf(twoNoteFile()), params)
            val track = original.tracks.single()
            val source =
                original.copy(
                    format = Format.UfData,
                    tracks = listOf(track.copy(pitch = Pitch(listOf(0L to 1.0, 300L to 0.0, 400L to null), false))),
                )
            val readBack = Format.Vprx.parser(listOf(Format.Vprx.generator(source, pitchFeatures).toFile()), params)
            val pitch = checkNotNull(readBack.tracks.single().pitch).data
            val ticks = listOf(239L, 240L, 299L, 300L, 399L, 400L)
            assertEquals(
                listOf(239L to 61.0, 240L to 63.0, 299L to 63.0, 300L to 62.0, 399L to 62.0, 400L to null),
                pitch.filter { it.first in ticks },
            )
        }

    @Test
    fun testGenerateKeepsOriginalTrackSettings() =
        GlobalScope.promise {
            val original = Format.Vprx.parser(listOf(originalSettingsFile()), params)
            val track = original.tracks.single()
            val source = original.copy(tracks = listOf(track.copy(notes = track.notes.map { it.copy(lyric = "u") })))
            val sequence = Format.Vprx.generator(source, pitchFeatures).sequence()
            val parts = sequence.tracks[0].parts
            val note = parts[0].notes[0]
            assertEquals("ORIGINALVOICE", sequence.voices[0].compID)
            assertEquals("Soft", sequence.tracks[0].styleName)
            assertEquals(listOf(120, 480), listOf(parts[0].duration, parts[1].duration))
            assertEquals(listOf("breathiness", "pitchBend"), controllerNames(parts[0]))
            assertEquals("u", note.lyric)
            assertEquals(true, note.isMuted)
            assertEquals(80, note.exp.accent)
            assertEquals("ZeroPitch", note.directPitches[1].value)
        }

    @Test
    fun testGenerateKeepsOriginalTrackSettingsWithoutPitch() =
        GlobalScope.promise {
            val source = Format.Vprx.parser(listOf(originalSettingsFile()), params)
            val sequence = Format.Vprx.generator(source, emptyList()).sequence()
            val part = sequence.tracks[0].parts[0]
            assertEquals("Soft", sequence.tracks[0].styleName)
            assertEquals(listOf("breathiness"), controllerNames(part))
            assertNull(part.notes[0].directPitches)
        }

    @Test
    fun testGenerateKeepsOriginalTrackSettingsAfterFillingRests() =
        GlobalScope.promise {
            val source = Format.Vprx.parser(listOf(originalSettingsFile()), params).fillRests(480)
            val sequence = Format.Vprx.generator(source, pitchFeatures).sequence()
            val parts = sequence.tracks[0].parts
            assertEquals("Soft", sequence.tracks[0].styleName)
            assertEquals(480, parts[0].notes[0].duration)
        }

    @Test
    fun testGenerateGivesEveryNoteAPhoneme() =
        GlobalScope.promise {
            val original = Format.Vprx.parser(listOf(twoNoteFile()), params)
            val track = original.tracks.single()
            val notes = listOf(track.notes[0].copy(phoneme = null), track.notes[1].copy(phoneme = "i"))
            val source = original.copy(format = Format.UfData, tracks = listOf(track.copy(notes = notes)))
            val output = Format.Vprx.generator(source, emptyList())
            val sequence = output.sequence()
            val exported = sequence.tracks[0].parts[0].notes
            assertEquals(listOf("a", "i"), listOf(exported[0].phoneme, exported[1].phoneme))
            assertEquals(listOf(false, true), listOf(exported[0].isProtected, exported[1].isProtected))
            assertFalse(ExportNotification.PhonemeResetRequiredV7 in output.notifications)

            val noPhonemes = source.copy(tracks = listOf(track.copy(notes = notes.map { it.copy(phoneme = null) })))
            val notifications = Format.Vprx.generator(noPhonemes, emptyList()).notifications
            assertTrue(ExportNotification.PhonemeResetRequiredV7 in notifications)
        }

    @Test
    fun testGenerateResetsClearedPhonemesInOriginalTracks() =
        GlobalScope.promise {
            val source = Format.Vprx.parser(listOf(twoNoteFile()), params).mapPhonemes(null)
            val output = Format.Vprx.generator(source, pitchFeatures)
            val sequence = output.sequence()
            val exported = sequence.tracks[0].parts[0].notes
            assertEquals(listOf("a", "a"), listOf(exported[0].phoneme, exported[1].phoneme))
            assertTrue(ExportNotification.PhonemeResetRequiredV7 in output.notifications)
        }

    @Test
    fun testGenerateUnprotectsPhonemesOfMappedLyrics() =
        GlobalScope.promise {
            val request = LyricsMappingRequest(mapText = "a=ka")
            val source = Format.Vprx.parser(listOf(twoNoteFile()), params).mapLyrics(request)
            val sequence = Format.Vprx.generator(source, pitchFeatures).sequence()
            val exported = sequence.tracks[0].parts[0].notes
            assertEquals(listOf(false, true), listOf(exported[0].isProtected, exported[1].isProtected))
        }

    @Test
    fun testGenerateWhenOriginalFileCannotBeRead() =
        GlobalScope.promise {
            val original = Format.Vprx.parser(listOf(twoNoteFile()), params)
            val source = original.copy(inputFiles = listOf(zippedFile("unavailable.vprx", "unrelated.json", "{}")))
            val readBack = Format.Vprx.parser(listOf(Format.Vprx.generator(source, pitchFeatures).toFile()), params)
            assertEquals(source.tracks, readBack.tracks)
        }

    private fun ExportResult.toFile() = blob.toFile(fileName)

    private suspend fun ExportResult.sequence(): dynamic {
        val zip = JsZip().loadAsync(blob).await()
        val text = zip.file("Project/sequence.json")!!.async("string").await() as String
        return JSON.parse(text)
    }

    private fun controllerNames(part: dynamic) = (part.controllers as Array<dynamic>).map { it.name as String }

    private suspend fun originalSettingsFile() =
        zippedFile(
            "parts.vprx",
            "Project/sequence.json",
            """
            {"voices":[{"compID":"ORIGINALVOICE","name":"original"}],
             "tracks":[{"type":2,"name":"Voice","styleName":"Soft","voice":{"compID":"ORIGINALVOICE"},"parts":[
              {"pos":240,"controllers":[
                {"name":"breathiness","events":[]},{"name":"pitchBend","events":[{"pos":0,"value":100}]}
              ],"notes":[
                {"pos":0,"duration":120,"number":60,"lyric":"a","isMuted":true,"exp":{"accent":80},
                 "directPitches":[
                  {"pos":0,"value":50},{"pos":120,"value":"ZeroPitch"}
                ]}
              ]},
              {"pos":720,"duration":480,"notes":[{"pos":0,"duration":120,"number":62,"lyric":"i"}]}
            ]}]}
            """.trimIndent(),
        )

    private suspend fun twoNoteFile() =
        zippedFile(
            "two-notes.vprx",
            "Project/sequence.json",
            """
            {"tracks":[{"type":2,"name":"Voice","parts":[{"pos":0,"notes":[
              {"pos":0,"duration":240,"number":60,"lyric":"a","phoneme":"a","isProtected":true,"directPitches":[
                {"pos":0,"value":0},{"pos":120,"value":35},{"pos":200,"value":"ZeroPitch"}
              ]},
              {"pos":240,"duration":240,"number":62,"lyric":"i","phoneme":"i","isProtected":true,"directPitches":[
                {"pos":0,"value":0},{"pos":100,"value":-25},{"pos":200,"value":"ZeroPitch"}
              ]}
            ]}]}]}
            """.trimIndent(),
        )
}
