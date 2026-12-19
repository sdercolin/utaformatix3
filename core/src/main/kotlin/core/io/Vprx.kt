package core.io

import core.exception.IllegalFileException
import core.external.JsZip
import core.external.JsZipOption
import core.external.Resources
import core.model.ExportNotification
import core.model.ExportResult
import core.model.Feature
import core.model.FeatureConfig
import core.model.Format
import core.model.ImportParams
import core.model.ImportWarning
import core.model.Note
import core.model.Pitch
import core.model.Project
import core.model.Tempo
import core.model.TickCounter
import core.model.TimeSignature
import core.model.Track
import core.model.contains
import core.process.pitch.getAbsoluteData
import core.process.pitch.withNoteBoundaryPoints
import core.process.validateNotes
import core.util.extensionName
import core.util.nameWithoutExtension
import core.util.readAsArrayBuffer
import core.util.runCatchingCancellable
import kotlinx.coroutines.await
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.longOrNull
import org.w3c.files.Blob
import org.w3c.files.File
import kotlin.math.roundToInt

object Vprx {
    suspend fun parse(
        file: File,
        params: ImportParams,
    ): Project = parseSequence(file, params, readSequence(file))

    private suspend fun readSequence(file: File): String {
        val zip =
            runCatchingCancellable { JsZip().loadAsync(file.readAsArrayBuffer()).await() }
                .getOrElse { throw IllegalFileException.IllegalVprxFile() }
        val entry =
            possibleJsonPaths.firstNotNullOfOrNull { zip.file(it) }
                ?: throw IllegalFileException.IllegalVprxFile()
        return entry.async("string").await() as String
    }

    private fun parseSequence(
        file: File,
        params: ImportParams,
        text: String,
    ): Project {
        val content =
            runCatchingCancellable { json.decodeFromString(Sequence.serializer(), text) }
                .getOrElse { throw IllegalFileException.IllegalVprxFile() }
        val warnings = mutableListOf<ImportWarning>()
        val master = content.masterTrack
        val timeSignatures =
            master?.timeSig?.events.orEmpty().map { TimeSignature(it.bar, it.numer, it.denom) }.ifEmpty {
                warnings.add(ImportWarning.TimeSignatureNotFound)
                listOf(TimeSignature.default)
            }
        val tempoMap = master?.tempo
        val globalTempo = tempoMap?.global?.takeIf { it.isEnabled && it.value.isFinite() && it.value > 0 }
        val tempos =
            globalTempo?.let { listOf(Tempo(0, it.value / BPM_RATE)) }
                ?: tempoMap?.events.orEmpty().map { Tempo(it.pos, it.value / BPM_RATE) }.ifEmpty {
                    warnings.add(ImportWarning.TempoNotFound)
                    listOf(Tempo.default)
                }
        val tracks =
            content.tracks
                .filterNot { it.type == AUDIO_TRACK_TYPE }
                .mapIndexed { index, track -> track.parse(index, params) }
        return Project(
            format = Format.Vprx,
            inputFiles = listOf(file),
            name = content.title ?: file.nameWithoutExtension,
            tracks = tracks,
            timeSignatures = timeSignatures,
            tempos = tempos,
            measurePrefix = 0,
            importWarnings = warnings,
        )
    }

    private fun SequenceTrack.parse(
        index: Int,
        params: ImportParams,
    ): Track {
        val notes =
            parts
                .flatMap { part ->
                    part.notes.mapNotNull { note ->
                        val duration = note.duration ?: return@mapNotNull null
                        if (note.pos < 0 || duration <= 0) return@mapNotNull null
                        Note(
                            id = 0,
                            tickOn = part.pos + note.pos,
                            tickOff = part.pos + note.pos + duration,
                            key = note.number,
                            lyric = note.lyric.takeUnless { it.isNullOrBlank() } ?: params.defaultLyric,
                            phoneme = note.phoneme,
                        )
                    }
                }.validateNotes()
        return Track(
            id = index,
            name = name ?: "Track ${index + 1}",
            notes = notes,
            pitch = if (params.simpleImport) null else parsePitch(parts, notes),
        )
    }

    private fun parsePitch(
        parts: List<Part>,
        notes: List<Note>,
    ): Pitch? {
        val orderedParts = parts.sortedBy { it.pos }
        val directByPart = orderedParts.map { it.directPitchData() }
        val isAbsolute = directByPart.any { it.isNotEmpty() }
        val points = mutableMapOf<Long, Double?>()
        for ((part, direct) in orderedParts.zip(directByPart)) {
            val data =
                direct.ifEmpty {
                    val relative = part.controllerPitchData()
                    if (isAbsolute) Pitch(relative, false).getAbsoluteData(notes).orEmpty() else relative
                }
            points.putAll(data)
        }
        if (points.isEmpty()) return null
        return Pitch(points.toList().sortedBy { it.first }, isAbsolute).withNoteBoundaryPoints(notes)
    }

    private fun Part.directPitchData(): List<Pair<Long, Double?>> {
        val samples = mutableMapOf<Long, Pair<Double, Long>>()
        val resets = mutableSetOf<Long>()
        for (note in notes) {
            val duration = note.duration ?: continue
            if (note.pos < 0 || duration <= 0) continue
            for (point in note.directPitches.orEmpty()) {
                val tick = pos + note.pos + point.pos
                val value = point.value ?: continue
                if (tick < 0) continue
                val distanceToNote = maxOf(0L, -point.pos, point.pos - duration + 1)
                if (value.content == ZERO_PITCH && distanceToNote == 0L) resets.add(tick)
                val offset = value.doubleOrNull?.takeIf { it.isFinite() } ?: continue

                // Adjacent locked notes can store the same transition with offsets from different keys.
                val previous = samples[tick]
                if (previous == null || distanceToNote < previous.second) {
                    samples[tick] = (note.number + offset / CENTS_PER_KEY) to distanceToNote
                }
            }
        }
        if (samples.isEmpty()) return emptyList()
        return samples.map { (tick, sample) -> tick to sample.first } +
            (resets - samples.keys).map { it to null }
    }

    private fun Part.controllerPitchData(): List<Pair<Long, Double>> {
        val bends = controllerEvents(PITCH_BEND_NAME)
        val sensitivities = controllerEvents(PITCH_BEND_SENSITIVITY_NAME)
        var index = 0
        var sensitivity = DEFAULT_PITCH_BEND_SENSITIVITY
        return bends.map { (tick, value) ->
            while (index < sensitivities.size && sensitivities[index].first <= tick) {
                sensitivity = sensitivities[index++].second
            }
            (pos + tick) to (value * sensitivity / PITCH_BEND_MAX)
        }
    }

    private fun Part.controllerEvents(name: String): List<Pair<Long, Double>> {
        val controller = controllers?.firstOrNull { it.name == name } ?: return emptyList()
        return controller.events
            .mapNotNull { event ->
                val value = event.value?.doubleOrNull ?: return@mapNotNull null
                if (value.isFinite()) event.pos to value else null
            }.sortedBy { it.first }
    }

    suspend fun generate(
        project: Project,
        features: List<FeatureConfig>,
    ): ExportResult {
        val convertPitch = features.contains(Feature.ConvertPitch)
        val native = project.nativeSource(convertPitch)
        val zip = JsZip()
        zip.file(possibleJsonPaths.first(), generateContent(project, convertPitch, native).toString())
        val option =
            JsZipOption().also {
                it.type = "blob"
                it.mimeType = "application/octet-stream"
            }
        return ExportResult(
            zip.generateAsync(option).await() as Blob,
            Format.Vprx.getFileName(project.name),
            listOfNotNull(
                if (project.hasXSampaData) null else ExportNotification.PhonemeResetRequiredV7,
                ExportNotification.PitchDataExported.takeIf { convertPitch },
            ),
        )
    }

    private fun generateContent(
        project: Project,
        convertPitch: Boolean,
        native: NativeSource?,
    ): JsonObject {
        val nativeTracks = native?.tracks.orEmpty()
        val tracks = project.tracks.map { nativeTracks[it.id] ?: generateTrack(it, project.format, convertPitch) }
        val templateVoices = template.getValue("voices").jsonArray
        val voices =
            when {
                native == null || nativeTracks.isEmpty() -> templateVoices
                nativeTracks.size == project.tracks.size -> native.voices
                else -> JsonArray((native.voices + templateVoices).distinctBy { it.jsonObject["compID"] })
            }
        val tickCounter = TickCounter()
        val timeSignatures =
            project.timeSignatures.map {
                tickCounter.goToMeasure(it)
                eventOf(
                    "bar" to it.measurePosition,
                    "numer" to it.numerator,
                    "denom" to it.denominator,
                )
            }
        val tempos =
            project.tempos.map { eventOf("pos" to it.tickPosition, "value" to (it.bpm * BPM_RATE).roundToInt()) }
        val endTick =
            maxOf(
                tickCounter.outputTick,
                project.tempos.maxOfOrNull { it.tickPosition } ?: 0L,
                project.tracks.maxOfOrNull { it.notes.lastOrNull()?.tickOff ?: 0L } ?: 0L,
            )
        val master = template.getValue("masterTrack").jsonObject
        val loop = JsonObject(master.getValue("loop").jsonObject + ("end" to JsonPrimitive(endTick)))
        return JsonObject(
            template +
                mapOf(
                    "title" to JsonPrimitive(project.name),
                    "masterTrack" to
                        JsonObject(
                            master +
                                mapOf(
                                    "loop" to loop,
                                    "tempo" to withEvents(master, "tempo", tempos),
                                    "timeSig" to withEvents(master, "timeSig", timeSignatures),
                                ),
                        ),
                    "voices" to voices,
                    "tracks" to JsonArray(tracks),
                ),
        )
    }

    private fun generateTrack(
        track: Track,
        sourceFormat: Format,
        convertPitch: Boolean,
    ): JsonObject {
        val pitch = if (convertPitch) track.exportPitchData(sourceFormat) else emptyList()
        val notes = track.notes.map { note -> generateNote(note, note.tickOn, JsonArray(pitch.forNote(note))) }
        val parts =
            track.notes
                .lastOrNull()
                ?.let { note ->
                    listOf(
                        JsonObject(
                            partTemplate +
                                mapOf(
                                    "duration" to JsonPrimitive(note.tickOff),
                                    "notes" to JsonArray(notes),
                                ),
                        ),
                    )
                }.orEmpty()
        return JsonObject(trackTemplate + mapOf("name" to JsonPrimitive(track.name), "parts" to JsonArray(parts)))
    }

    private fun generateNote(
        note: Note,
        position: Long,
        pitch: JsonArray?,
    ): JsonObject {
        val properties =
            noteTemplate.toMutableMap().apply {
                put("pos", JsonPrimitive(position))
                put("duration", JsonPrimitive(note.length))
                put("number", JsonPrimitive(note.key))
                if (!pitch.isNullOrEmpty()) put("directPitches", pitch)
            }
        return JsonObject(properties).withLyricAndPhoneme(note)
    }

    private fun JsonObject.withLyricAndPhoneme(note: Note): JsonObject {
        val phoneme = note.phoneme?.takeIf { it.isNotBlank() }
        val properties = toMutableMap()
        properties["lyric"] = JsonPrimitive(note.lyric)
        when {
            phoneme == null -> {
                properties["phoneme"] = noteTemplate.getValue("phoneme")
                properties["isProtected"] = JsonPrimitive(false)
            }
            phoneme != this["phoneme"]?.jsonPrimitive?.contentOrNull -> {
                properties["phoneme"] = JsonPrimitive(phoneme)
                properties["isProtected"] = JsonPrimitive(true)
            }
            note.lyric != this["lyric"]?.jsonPrimitive?.contentOrNull -> {
                properties["isProtected"] = JsonPrimitive(false)
            }
        }
        return JsonObject(properties)
    }

    private class NativeSource(
        val tracks: Map<Int, JsonObject>,
        val voices: JsonArray,
    )

    // Reusing the original tracks keeps voices, expressions and pitch details the shared project model can't hold.
    private suspend fun Project.nativeSource(keepPitch: Boolean): NativeSource? {
        if (format != Format.Vprx) return null
        val file = inputFiles.singleOrNull()?.takeIf { it.extensionName == Format.Vprx.extension } ?: return null
        val (originalTracks, sequence) =
            runCatchingCancellable {
                val text = readSequence(file)
                parseSequence(file, ImportParams(), text).tracks to Json.parseToJsonElement(text).jsonObject
            }.getOrNull() ?: return null
        val rawTracks =
            (sequence["tracks"] as? JsonArray)
                .orEmpty()
                .map { it.jsonObject }
                .filter { it["type"]?.jsonPrimitive?.intOrNull != AUDIO_TRACK_TYPE }
        val nativeTracks =
            tracks
                .mapNotNull { track ->
                    val original = originalTracks.getOrNull(track.id) ?: return@mapNotNull null
                    if (keepPitch && track.pitch != original.pitch) return@mapNotNull null
                    val raw = rawTracks.getOrNull(track.id) ?: return@mapNotNull null
                    val parts =
                        (raw["parts"] as? JsonArray)?.let { track.rebuildNativeParts(it, keepPitch) }
                            ?: return@mapNotNull null
                    track.id to JsonObject(raw + mapOf("name" to JsonPrimitive(track.name), "parts" to parts))
                }.toMap()
        if (nativeTracks.isEmpty()) return null
        return NativeSource(nativeTracks, sequence["voices"] as? JsonArray ?: JsonArray(emptyList()))
    }

    private fun Track.rebuildNativeParts(
        parts: JsonArray,
        keepPitch: Boolean,
    ): JsonArray? {
        val notesByTick = notes.associateBy { it.tickOn }.toMutableMap()
        val result =
            parts.map { raw ->
                val part = raw.jsonObject
                val start = part.getValue("pos").jsonPrimitive.long
                var end = 0L
                val exportedNotes =
                    part["notes"]?.jsonArray.orEmpty().map { rawNote ->
                        val original = rawNote.jsonObject
                        val pos = original.getValue("pos").jsonPrimitive.long
                        val note = notesByTick.remove(start + pos) ?: return null
                        if (original["number"]?.jsonPrimitive?.intOrNull != note.key) return null
                        end = maxOf(end, pos + note.length)
                        val exported = original.withLyricAndPhoneme(note).toMutableMap()
                        exported["duration"] = JsonPrimitive(note.length)
                        if (!keepPitch) exported.remove("directPitches")
                        JsonObject(exported)
                    }
                val duration = maxOf((part["duration"] as? JsonPrimitive)?.longOrNull ?: 0L, end)
                val properties = part.toMutableMap()
                properties["duration"] = JsonPrimitive(duration)
                properties["notes"] = JsonArray(exportedNotes)
                if (!keepPitch) {
                    part["controllers"]?.jsonArray?.let { controllers ->
                        properties["controllers"] = JsonArray(controllers.filterNot { it.isPitchController() })
                    }
                }
                JsonObject(properties)
            }
        return if (notesByTick.isEmpty()) JsonArray(result) else null
    }

    private fun JsonElement.isPitchController() =
        jsonObject["name"]?.jsonPrimitive?.contentOrNull in pitchControllerNames

    private fun Track.exportPitchData(sourceFormat: Format): List<Pair<Long, Double?>> {
        val pitch = pitch ?: return emptyList()
        val end = notes.lastOrNull()?.tickOff ?: return emptyList()
        val points =
            pitch.data
                .filter { (tick, value) -> tick in 0..end && (value == null || value.isFinite()) }
                .associate { it }
                .toMutableMap()
        if (points.isEmpty()) return emptyList()
        if (pitch.isAbsolute && sourceFormat == Format.Vprx) return points.toList().sortedBy { it.first }

        val original = points.toList().sortedBy { it.first }
        if (!pitch.isAbsolute) {
            for (note in notes) {
                val index = original.indexAtOrAfter(note.tickOn)
                val previous = original.getOrNull(index - 1)?.second ?: continue
                if (note.tickOn !in points) points[note.tickOn] = previous
            }
        }
        if (end !in points && end - 1 !in points) points[end - 1] = original.last().second
        val samples = points.toList().sortedBy { it.first }
        val absolute = if (pitch.isAbsolute) samples else toAbsoluteKeys(samples)
        return absolute.holdUntilNextSample()
    }

    private fun Track.toAbsoluteKeys(samples: List<Pair<Long, Double?>>): List<Pair<Long, Double?>> {
        var noteIndex = 0
        return samples.map { (tick, value) ->
            while (noteIndex < notes.lastIndex && notes[noteIndex + 1].tickOn <= tick) noteIndex++
            tick to value?.plus(notes[noteIndex].key)
        }
    }

    // The project model holds each value until the next sample, but VOCALOID 7 interpolates between them.
    private fun List<Pair<Long, Double?>>.holdUntilNextSample(): List<Pair<Long, Double?>> =
        zipWithNext()
            .flatMap { (previous, next) ->
                if (previous.second != null && next.first - previous.first > 1 && previous.second != next.second) {
                    listOf(previous, (next.first - 1) to previous.second)
                } else {
                    listOf(previous)
                }
            }.plus(last())

    // Includes the nearest sample on each side of the note so strokes continue across notes.
    private fun List<Pair<Long, Double?>>.forNote(note: Note): List<JsonObject> {
        val first = indexAtOrAfter(note.tickOn)
        val end = indexAtOrAfter(note.tickOff)
        val start = if (first > 0 && first < size && this[first - 1].second != null) first - 1 else first
        val limit = if (end > start && end < size && this[end - 1].second != null) end + 1 else end
        return subList(start, limit)
            .takeIf { points -> points.any { it.second != null } }
            .orEmpty()
            .map { (tick, value) ->
                val offset = value?.let { JsonPrimitive((it - note.key) * CENTS_PER_KEY) } ?: JsonPrimitive(ZERO_PITCH)
                JsonObject(mapOf("pos" to JsonPrimitive(tick - note.tickOn), "value" to offset))
            }
    }

    private fun List<Pair<Long, Double?>>.indexAtOrAfter(tick: Long): Int {
        val index = binarySearchBy(tick) { it.first }
        return if (index >= 0) index else -index - 1
    }

    private fun withEvents(
        master: JsonObject,
        key: String,
        events: List<JsonObject>,
    ) = JsonObject(master.getValue(key).jsonObject + ("events" to JsonArray(events)))

    private fun eventOf(vararg fields: Pair<String, Number>) =
        JsonObject(fields.associate { it.first to JsonPrimitive(it.second) })

    private val json = Json { ignoreUnknownKeys = true }

    private const val BPM_RATE = 100.0
    private const val CENTS_PER_KEY = 100.0
    private const val PITCH_BEND_MAX = 8191.0
    private const val DEFAULT_PITCH_BEND_SENSITIVITY = 2.0
    private const val AUDIO_TRACK_TYPE = 1
    private const val ZERO_PITCH = "ZeroPitch"
    private const val PITCH_BEND_NAME = "pitchBend"
    private const val PITCH_BEND_SENSITIVITY_NAME = "pitchBendSens"
    private val pitchControllerNames = setOf(PITCH_BEND_NAME, PITCH_BEND_SENSITIVITY_NAME)
    private val possibleJsonPaths =
        listOf(
            "Project/sequence.json",
            "Project\\sequence.json",
        )

    private val template by lazy { Json.parseToJsonElement(Resources.vprxTemplate).jsonObject }
    private val trackTemplate by lazy {
        template
            .getValue("tracks")
            .jsonArray
            .first()
            .jsonObject
    }
    private val partTemplate by lazy {
        trackTemplate
            .getValue("parts")
            .jsonArray
            .first()
            .jsonObject
    }
    private val noteTemplate by lazy {
        partTemplate
            .getValue("notes")
            .jsonArray
            .first()
            .jsonObject
    }

    @Serializable
    private data class Sequence(
        val title: String? = null,
        val masterTrack: MasterTrack? = null,
        val tracks: List<SequenceTrack> = emptyList(),
    )

    @Serializable
    private data class MasterTrack(
        val tempo: TempoMap? = null,
        val timeSig: MeterMap? = null,
    )

    @Serializable
    private data class TempoMap(
        val global: GlobalTempo? = null,
        val events: List<TempoEvent> = emptyList(),
    )

    @Serializable
    private data class GlobalTempo(
        val isEnabled: Boolean = false,
        val value: Double = 0.0,
    )

    @Serializable
    private data class TempoEvent(
        val pos: Long,
        val value: Double,
    )

    @Serializable
    private data class MeterMap(
        val events: List<MeterEvent> = emptyList(),
    )

    @Serializable
    private data class MeterEvent(
        val bar: Int,
        val numer: Int,
        val denom: Int,
    )

    @Serializable
    private data class SequenceTrack(
        val name: String? = null,
        val type: Int? = null,
        val parts: List<Part> = emptyList(),
    )

    @Serializable
    private data class Part(
        val pos: Long,
        val notes: List<SequenceNote> = emptyList(),
        val controllers: List<Controller>? = null,
    )

    @Serializable
    private data class SequenceNote(
        val pos: Long,
        val duration: Long? = null,
        val number: Int,
        val lyric: String? = null,
        val phoneme: String? = null,
        val directPitches: List<PitchPoint>? = null,
    )

    @Serializable
    private data class Controller(
        val name: String? = null,
        val events: List<PitchPoint> = emptyList(),
    )

    @Serializable
    private data class PitchPoint(
        val pos: Long,
        val value: JsonPrimitive? = null,
    )
}
