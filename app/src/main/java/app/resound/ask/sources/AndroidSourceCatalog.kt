package app.resound.ask.sources

import app.resound.ask.core.*
import app.resound.ask.askHistory
import app.resound.capture.battery
import app.resound.capture.recordingCoverage
import app.resound.importer.imports
import app.resound.voiceprint.people
import app.resound.envsound.environment
import app.resound.location.footprints
import app.resound.marks.marks
import app.resound.night.sleep
import app.resound.review.reviews
import app.resound.screentime.screenSource
import app.resound.skills.skillCards
import app.resound.things.things
import app.resound.topic.topics
import app.resound.context.PlaceAt
import app.resound.data.CaptureDatabase
import kotlinx.datetime.TimeZone

internal fun androidSourceCatalog(
    db: CaptureDatabase, zone: TimeZone, legacy: LegacySearch, status: suspend (AskDataSource) -> AskPlanningStatus,
    screen: AskScreenToolsCore, stays: suspend (Long, Long) -> List<PlaceAt>, locationAccess: () -> MissingReason?,
    nightAccess: () -> MissingReason?, soundAccess: () -> MissingReason?,
    showSoundSummary: () -> Boolean = { true }, currentConversation: () -> Long? = { null },
    readMemory: LegacySearch = legacy,
): AskSourceCatalog = with(SourceDatabase(db, zone)) {
    AskSourceCatalog(memorySources(readMemory, status) + listOf(screenSource(screen, status), things(), sleep(nightAccess),
        footprints(locationAccess, stays), reviews(), skillCards(), topics(), marks(),
        battery(), recordingCoverage(), imports(), askHistory(currentConversation), people(),
        object : AskSourceProvider by environment(soundAccess) {
            override val includeInOverview get() = showSoundSummary()
        }), zone,
        AskDataSource.entries.associate { it.tool to it.name } + mapOf("get_day" to "events", "find_things" to "things"), legacy)
}
