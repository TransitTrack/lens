package eu.transittrack.avl.ingest

import java.time.Clock
import java.time.Instant
import java.time.OffsetDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeFormatterBuilder
import java.time.format.DateTimeParseException
import java.util.concurrent.ConcurrentHashMap

import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.SerialDescriptor
import kotlinx.serialization.descriptors.nullable
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import okhttp3.CacheControl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Component

import eu.transittrack.avl.AvlProperties
import eu.transittrack.avl.feed.Payload
import eu.transittrack.util.knotsToMps

@Serializable
private data class TraccarPosition(
    val deviceId: Long,
    @Serializable(with = TraccarFixTimeSerializer::class)
    val fixTime: Instant? = null,
    val latitude: Double,
    val longitude: Double,
    val speed: Double? = null,
    val course: Double? = null,
    private val valid: Boolean = true,
    private val outdated: Boolean = false,
) {
    fun isUsable(cutoff: Instant) = valid && !outdated && fixTime != null && !fixTime.isBefore(cutoff)
}

/**
 * Decodes a Traccar `GET /api/positions` response (a JSON array of the latest position per
 * device). Traccar carries no trip/route descriptors, so these feeds run with `FULL_INFERENCE`.
 * `vehicleId` is the Traccar `deviceId`; the device name, from [TraccarDeviceDirectory], is the
 * label. Speed is knots.
 *
 * Dropped here rather than failing the poll: invalid (`valid = false`) and `outdated` positions, a
 * position whose `fixTime` doesn't parse ([TraccarFixTimeSerializer] gives `null`; logged), and — quietly — positions older than
 * `transittrack.avl.ingest.max-report-age-hours`. Traccar returns the last known position of
 * *every* device, so parked vehicles and offline trackers show up on every poll; leaving them to
 * [AvlIngestService]'s stale guard would log a warning and count them as stale on every poll,
 * around the clock.
 */
@Component
class TraccarVehiclePositionDecoder(
    private val json: Json,
    private val devices: TraccarDeviceDirectory,
    private val props: AvlProperties,
) : AvlFeedDecoder {
    private val log = LoggerFactory.getLogger(javaClass)

    override val format: AvlFormat
        get() = AvlFormat.TRACCAR

    override fun decode(
        payload: Payload,
        feed: FeedDescriptor,
    ): List<AvlReport> {
        val cutoff = payload.fetchedAt.minus(props.ingest.maxReportAgeHours)
        val positions = json
            .decodeFromString<List<TraccarPosition>>(payload.bytes.toString(Charsets.UTF_8))
            .filter { it.isUsable(cutoff) }
        if (positions.isEmpty()) return emptyList()

        val names = devices.namesFor(feed)

        return positions.map { p ->
            AvlReport(
                vehicleId = p.deviceId.toString(),
                vehicleLabel = names[p.deviceId],
                ts = p.fixTime!!,
                lat = p.latitude,
                lon = p.longitude,
                bearing = p.course,
                speedMps = p.speed?.knotsToMps(),
            )
        }
    }
}

@Serializable
private data class TraccarDevice(
    val id: Long,
    val name: String,
)

/**
 * Per-feed `deviceId -> name` map for [AvlFormat.TRACCAR] feeds, loaded from the Traccar
 * `/api/devices` endpoint that sits next to the feed's `/api/positions` URL and sent with the feed's
 * headers. Reloaded lazily once older than `transittrack.avl.traccar.device-refresh`. A failed load
 * keeps the previous map (or an empty one) until the next interval, so it never fails a poll.
 */
@Component
class TraccarDeviceDirectory(
    private val client: OkHttpClient,
    private val json: Json,
    private val props: AvlProperties,
    private val clock: Clock = Clock.systemUTC(),
) {
    private class Entry(
        val names: Map<Long, String>,
        val loadedAt: Instant,
    )

    private val log = LoggerFactory.getLogger(javaClass)
    private val entries = ConcurrentHashMap<String, Entry>()

    fun namesFor(feed: FeedDescriptor): Map<Long, String> {
        val now = clock.instant()
        val cached = entries[feed.code]
        if (cached != null && cached.loadedAt.plus(props.traccar.deviceRefresh).isAfter(now)) {
            return cached.names
        }
        val names =
            runCatching { load(feed) }
                .getOrElse {
                    log.warn("traccar devices load for feed '{}' failed; keeping previous names", feed.code, it)
                    cached?.names ?: emptyMap()
                }
        entries[feed.code] = Entry(names, now)
        return names
    }

    private fun load(feed: FeedDescriptor): Map<Long, String> {
        val url = requireNotNull(feed.url.toHttpUrl().resolve("devices")) { "cannot resolve devices url from ${feed.url}" }
        val builder = Request
            .Builder()
            .get()
            .url(url)
            .cacheControl(CacheControl.FORCE_NETWORK)
        feed.headers?.forEach { (k, v) -> builder.header(k, v) }
        client.newCall(builder.build()).execute().use { response ->
            check(response.isSuccessful) { "GET $url returned HTTP ${response.code}" }
            return json
                .decodeFromString<List<TraccarDevice>>(response.body.string())
                .associate { it.id to it.name }
        }
    }
}

/**
 * Traccar timestamps (`fixTime`, `deviceTime`, `serverTime`): ISO-8601 with an offset written
 * `+00:00`, `+0000` (older Traccar builds) or `Z`. A value that doesn't parse — or a JSON `null` —
 * decodes to `null` instead of failing the whole payload, so the decoder can skip just that position.
 * Encodes as an ISO instant (`2026-12-06T10:15:30Z`).
 */
@OptIn(ExperimentalSerializationApi::class)
object TraccarFixTimeSerializer : KSerializer<Instant?> {
    private val FORMAT: DateTimeFormatter =
        DateTimeFormatterBuilder()
            .append(DateTimeFormatter.ISO_LOCAL_DATE_TIME)
            .optionalStart()
            .appendOffset("+HH:MM", "Z")
            .optionalEnd()
            .optionalStart()
            .appendOffset("+HHMM", "Z")
            .optionalEnd()
            .toFormatter()

    override val descriptor: SerialDescriptor =
        PrimitiveSerialDescriptor("eu.transittrack.avl.ingest.TraccarFixTime", PrimitiveKind.STRING).nullable

    override fun deserialize(decoder: Decoder): Instant? {
        if (!decoder.decodeNotNullMark()) return decoder.decodeNull()
        val raw = decoder.decodeString()
        return try {
            OffsetDateTime.parse(raw, FORMAT).toInstant()
        } catch (_: DateTimeParseException) {
            null
        }
    }

    override fun serialize(
        encoder: Encoder,
        value: Instant?,
    ) {
        if (value == null) encoder.encodeNull() else encoder.encodeString(value.toString())
    }
}
