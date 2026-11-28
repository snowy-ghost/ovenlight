package com.snowyghost.ovenlight

import android.icu.text.Collator
import android.icu.text.RuleBasedCollator
import java.net.URI
import java.text.Normalizer
import java.time.Instant
import java.time.LocalDate
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters
import java.time.temporal.WeekFields
import java.util.Locale
import kotlin.math.abs
import kotlin.math.sign
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.descriptors.buildClassSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.longOrNull
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

// The owner's admin API on the connector: HTTPS on port 8443 of every app node, JSON, owner
// only (WhoIs), closed to guests by policy. Changes need `X-Ovenlight-Request: 1`. Types mirror
// the views in connector/wire.go (its testdata/wire files pin them). Only what identifies a
// record is required; the rest falls back, and each list decodes one record at a time, so a
// connector newer or older than this app still fills its screens.

/** One published app, as `GET /v1/apps` lists it. */
data class AdminApp(
    val slug: String,
    val name: String,
    val url: String? = null,
    /** The app answers on its local port. */
    val online: Boolean = false,
    val shareable: Boolean = false,
    val guests: Long = 0,
    /** Who keeps a Keep Warm copy of the app: `owner`, `everyone` or `off`, none from a connector that predates it. */
    val keepWarm: String? = null,
    /** The app node's Tailscale stable node ID ([TailnetStatus.Peer.id]), none while the app is stopped or starting. */
    val node: String? = null,
) {
    val id: String get() = slug

    /** Guests' phones keep a copy too. */
    val guestsKeepCopies: Boolean get() = keepWarm == "everyone"
    val host: String? get() = url?.let(::uri)?.bareHost?.let(Discovery::normalizedHost)

    companion object {
        /** A slug as the connector names one (`slugPattern`, connector/config.go). An app's tile falls back to an address built from it, so an app with another slug is left out. */
        val slugPattern = Regex("[a-z0-9]([a-z0-9-]{0,61}[a-z0-9])?")

        val decoder = ObjectDecoder("AdminApp") { fields ->
            AdminApp(
                slug = fields.requiredString("slug").takeIf(slugPattern::matches) ?: throw SerializationException("slug"),
                name = fields.requiredString("name"),
                // Only an address that names a host, which the tile opens.
                url = fields.string("url")?.takeIf { uri(it)?.host != null },
                online = fields.boolean("online") ?: false,
                shareable = fields.boolean("shareable") ?: false,
                guests = fields.int("guests") ?: 0,
                keepWarm = fields.string("keepWarm"),
                node = fields.string("node")?.takeIf { it.isNotEmpty() },
            )
        }
    }
}

data class AdminInvite(
    val id: String,
    /** Whom it's for, or a group invite's label ("Family chat"). */
    val to: String,
    /**
     * Who the invite admits; see [AdminGuest.person]. Empty for a group invite, which belongs to
     * no one: each who joins becomes their own person.
     */
    val person: String,
    val app: String,
    val state: String,
    val expires: Instant,
    /** Made with `ovenlight share --review` for Apple's App Review. */
    val review: Boolean? = null,
    /** One link for several phones ([places]), of which [joined] have joined. */
    val group: Boolean = false,
    val joined: Long = 0,
    val places: Long = 0,
    /** Why the connector canceled a group link itself, which lists until the link would have expired. */
    val canceledWhy: String? = null,
) {
    /**
     * When it expires, as people say it: "in 7 days", "tomorrow". Days rather than weeks, or a
     * new invite would expire "next week". Days are calendar dates in [zone], so a week that
     * gains an hour can end on the sixth date.
     */
    fun expiresIn(now: Instant = Instant.now(), zone: ZoneId = ZoneId.systemDefault()): String =
        RelativePhrase.relative(expires, now, zone, RelativePhrase.withoutWeeks)

    companion object {
        const val sent = "sent"

        val decoder = ObjectDecoder("AdminInvite") { fields ->
            AdminInvite(
                id = fields.requiredString("id"),
                app = fields.requiredString("app"),
                state = fields.requiredString("state"),
                expires = fields.requiredDate("expires"),
                to = fields.string("to") ?: "",
                person = fields.string("person") ?: "",
                review = fields.boolean("review"),
                group = fields.boolean("group") ?: false,
                joined = fields.int("joined") ?: 0,
                places = fields.int("places") ?: 0,
                canceledWhy = fields.string("canceledWhy")?.let(AdminAPI::connectorText),
            )
        }
    }
}

data class AdminGuest(
    val deviceId: String,
    /** The person the device belongs to, the same on every device and app of theirs. */
    val person: String,
    val name: String,
    val app: String,
    val claimedAt: Instant,
    val removedAt: Instant? = null,
    /**
     * The day this device last used the app, if it has since the list's `openedSince`: the
     * start of the day the connector names, on this phone's calendar.
     */
    val lastOpened: Instant? = null,
    /** The invite the device joined with. */
    val inviteId: String? = null,
    /** Joined through a review invite ([AdminInvite.review]), whatever its state now. */
    val review: Boolean = false,
) {
    val id: String get() = "$deviceId/$app"
    val isActive: Boolean get() = removedAt == null

    companion object {
        val decoder = ObjectDecoder("AdminGuest") { fields ->
            AdminGuest(
                deviceId = fields.requiredString("deviceId"),
                person = fields.requiredString("person"),
                app = fields.requiredString("app"),
                claimedAt = fields.requiredDate("claimedAt"),
                name = fields.string("name") ?: "",
                removedAt = fields.date("removedAt"),
                lastOpened = fields.string("lastOpened")?.let { AdminAPI.parseDay(it) },
                inviteId = fields.string("inviteId"),
                review = fields.boolean("review") ?: false,
            )
        }
    }
}

/** One person's active devices, for listing and removing guests together. */
data class GuestPerson(val id: String, val name: String, val guests: List<AdminGuest>) {
    /**
     * How many devices, each counted once whatever apps it has: "2 devices". Guest phones join
     * under random names, which would tell the owner nothing.
     */
    val devices: String
        get() {
            val count = guests.map { it.deviceId }.toSet().size
            return if (count == 1) "1 device" else "$count devices"
        }

    /** "2 devices · opened today": how many devices, and when they last opened the apps of [guests]. */
    fun summary(since: Instant?): String = "$devices · ${GuestActivity(guests, since).phrase()}"

    companion object {
        /** Groups active guests by person, in order of who joined first. */
        fun all(guests: List<AdminGuest>): List<GuestPerson> {
            val out = mutableListOf<GuestPerson>()
            for (guest in guests.filter { it.isActive }) {
                val i = out.indexOfFirst { it.id == guest.person }
                if (i >= 0) {
                    out[i] = out[i].copy(name = guest.name, guests = out[i].guests + guest)
                } else {
                    out += GuestPerson(guest.person, guest.name, listOf(guest))
                }
            }
            return out
        }

        /** Everyone shared with or invited on a computer, any app, as the connector counts them when it checks a name. */
        fun everyone(list: AdminGuestList): List<GuestPerson> {
            val out = all(list.guests).toMutableList()
            for (invite in list.invites) {
                if (out.none { it.id == invite.person }) out += GuestPerson(invite.person, invite.to, emptyList())
            }
            return out
        }

        /**
         * Someone already shared with or invited who has the typed name, as the connector
         * compares it: a new person can't take it.
         */
        fun namesake(of: String, list: AdminGuestList): GuestPerson? =
            everyone(list).firstOrNull { sameName(it.name, of) }

        /**
         * The connector's `sameName`: `nameKey`s that are equal without case. Go's `strings.EqualFold`
         * folds each character on its own, by Unicode's simple case folding (ß stays ß, İ and ı
         * are no i), where Kotlin's `ignoreCase` folds UTF-16 units, so it treats İ and ı as an i
         * and misses the characters outside the BMP, the Deseret capitals among them.
         */
        fun sameName(a: String, b: String): Boolean {
            val left = nameKey(a).codePoints().map(::folded).toArray()
            val right = nameKey(b).codePoints().map(::folded).toArray()
            return left.contentEquals(right)
        }

        /**
         * A character's simple case fold: the lowercase of its uppercase, each when it is one
         * character. İ and ı fold to nothing, and three characters whose uppercase is several
         * fold to the ones they pair with.
         */
        private fun folded(c: Int): Int = when (c) {
            0x130, 0x131 -> c
            0x1FD3 -> 0x390
            0x1FE3 -> 0x3B0
            0xFB06 -> 0xFB05
            else -> Character.toLowerCase(Character.toUpperCase(c))
        }

        /**
         * A name as it reads, as the connector's `nameKey` has it, for comparing only: without the
         * characters that don't show (format characters, variation selectors, the other
         * default-ignorable ones such as the Hangul fillers), every run of spaces of any kind
         * (the Braille blank too) as one plain space, trimmed, and composed last.
         */
        fun nameKey(name: String): String {
            val words = mutableListOf<String>()
            val word = StringBuilder()
            name.codePoints().forEach { c ->
                when {
                    InviteLink.ignorable(c) -> {}
                    Character.isWhitespace(c) || Character.isSpaceChar(c) || c == 0x85 || c == 0x2800 -> {
                        if (word.isNotEmpty()) words += word.toString()
                        word.setLength(0)
                    }
                    else -> word.appendCodePoint(c)
                }
            }
            if (word.isNotEmpty()) words += word.toString()
            return Normalizer.normalize(words.joinToString(" "), Normalizer.Form.NFC)
        }

        /**
         * Those to offer for another invite: everyone but App Review while a review invite (made
         * in the terminal) is open. Once none is, App Review is a guest like any other, until the
         * review is over and it's revoked.
         */
        fun invitable(list: AdminGuestList): List<GuestPerson> {
            val review = list.invites.filter { it.review == true }.map { it.person }.toSet()
            return everyone(list).filter { it.id !in review }
        }

        /**
         * Everyone with a device in any app, those who opened one most recently first, so the
         * people who stopped gather at the end.
         */
        fun byActivity(list: AdminGuestList): List<GuestPerson> {
            fun last(person: GuestPerson): Instant = GuestActivity(person.guests, list.openedSince).lastOpened ?: Instant.MIN
            return all(list.guests).sortedWith(compareByDescending(::last).thenBy(standardOrder()) { it.name })
        }
    }
}

/**
 * When someone last opened an app, from their guest records: the day the connector noted, or
 * what its silence means given when it began noting (`openedSince`).
 */
sealed class GuestActivity {
    data class Opened(val date: Instant) : GuestActivity()

    /** They joined before the connector began noting, and haven't opened it since then. */
    data class NotSince(val date: Instant) : GuestActivity()

    data object NotYet : GuestActivity()

    /** From a connector that doesn't note opens: only when they joined. */
    data class Joined(val date: Instant) : GuestActivity()

    val lastOpened: Instant? get() = (this as? Opened)?.date

    /** "opened today", "not opened since Oct 14", "not opened yet", or "joined 3 days ago". */
    fun phrase(now: Instant = Instant.now(), zone: ZoneId = ZoneId.systemDefault()): String = when (this) {
        is Opened -> "opened ${day(date, now, zone)}"
        is NotSince -> {
            val sameYear = date.atZone(zone).year == now.atZone(zone).year
            // The app isn't localized, so the date is English like the rest of the phrase.
            val style = DateTimeFormatter.ofPattern(if (sameYear) "MMM d" else "MMM d, yyyy", Locale.US)
            "not opened since ${style.format(date.atZone(zone))}"
        }
        NotYet -> "not opened yet"
        is Joined -> "joined ${RelativePhrase.relative(date, now, zone, RelativePhrase.allUnits)}"
    }

    /** The phrase as a caption of its own: "Opened today". */
    val caption: String get() = phrase().replaceFirstChar { it.uppercase() }

    companion object {
        operator fun invoke(guests: List<AdminGuest>, since: Instant?): GuestActivity {
            val last = guests.mapNotNull { it.lastOpened }.maxOrNull()
            return when {
                last != null -> Opened(last)
                since != null -> if (guests.any { it.claimedAt < since }) NotSince(since) else NotYet
                else -> Joined(guests.minOfOrNull { it.claimedAt } ?: Instant.now())
            }
        }

        /**
         * A day as people say it: "today", "yesterday", "3 days ago", "last week". From midnight
         * to midnight, so it never gets down to hours, and in whole units cut down rather than
         * rounded, as iOS's RelativeDateTimeFormatter counts them.
         */
        fun day(date: Instant, now: Instant = Instant.now(), zone: ZoneId = ZoneId.systemDefault()): String {
            val day = date.atZone(zone).toLocalDate()
            val today = now.atZone(zone).toLocalDate()
            if (!day.isBefore(today)) return "today"
            for (unit in listOf(ChronoUnit.YEARS, ChronoUnit.MONTHS, ChronoUnit.WEEKS, ChronoUnit.DAYS)) {
                val count = today.until(day, unit)
                if (count != 0L) return RelativePhrase.named(count, unit)
            }
            return "today"
        }
    }
}

/**
 * The relative phrases iOS's named presentation writes in English ("tomorrow", "last week",
 * "in 3 months"), from calendar math in the phone's time zone.
 */
internal object RelativePhrase {
    val allUnits = listOf(ChronoUnit.YEARS, ChronoUnit.MONTHS, ChronoUnit.WEEKS, ChronoUnit.DAYS, ChronoUnit.HOURS, ChronoUnit.MINUTES, ChronoUnit.SECONDS)
    val withoutWeeks = allUnits - ChronoUnit.WEEKS

    /**
     * [date] from [now] in the largest of [units] it is away, as iOS's `Date.RelativeFormatStyle`
     * names it. Hours, minutes and seconds round to the nearest, and one that rounds up to a whole
     * larger unit says that unit (23 hours and 40 minutes is "tomorrow"). Days and larger count
     * from the start of the current one, or its end for a date gone by: 1 day and 12 hours from
     * tonight is "in 2 days", 36 hours ago "yesterday".
     */
    fun relative(date: Instant, now: Instant, zone: ZoneId, units: List<ChronoUnit>): String {
        val to = date.atZone(zone)
        // To the whole second, as iOS measures, halves away from zero.
        val millis = now.toEpochMilli() - date.toEpochMilli()
        val from = date.plusMillis(millis.sign * Math.round(abs(millis) / 1000.0) * 1000).atZone(zone)
        val (unit, count) = largest(from, to, units) ?: return named(0, ChronoUnit.SECONDS)
        if (unit == ChronoUnit.HOURS || unit == ChronoUnit.MINUTES || unit == ChronoUnit.SECONDS) {
            val rest = from.plus(count, unit).until(to, if (unit == ChronoUnit.HOURS) ChronoUnit.MINUTES else ChronoUnit.SECONDS)
            val rounded = if (abs(rest) * 2 >= 60) count + (if (rest > 0) 1 else -1) else count
            val (larger, inLarger) = largest(to.minus(rounded, unit), to, units) ?: return named(rounded, unit)
            return if (larger != unit) named(inLarger, larger) else named(rounded, unit)
        }
        val start = startOf(from, unit)
        val base = if (from.isBefore(to)) start else start.plus(1, unit).minusSeconds(1)
        val (aligned, inAligned) = largest(base, to, units) ?: return named(count, unit)
        return named(inAligned, aligned)
    }

    /** The largest of [units] with a whole one between [from] and [to], and how many. */
    private fun largest(from: ZonedDateTime, to: ZonedDateTime, units: List<ChronoUnit>): Pair<ChronoUnit, Long>? =
        units.firstNotNullOfOrNull { unit -> count(from, to, unit).takeIf { it != 0L }?.let { unit to it } }

    /**
     * Whole [unit]s from [from] to [to]. Apple's calendar adds months and years clamped to the
     * month's end, so Feb 28 is a whole month after Jan 31, where java.time counts none.
     */
    private fun count(from: ZonedDateTime, to: ZonedDateTime, unit: ChronoUnit): Long {
        val whole = from.until(to, unit)
        val clamped = (unit == ChronoUnit.MONTHS || unit == ChronoUnit.YEARS) && from.isBefore(to) && !from.plus(whole + 1, unit).isAfter(to)
        return if (clamped) whole + 1 else whole
    }

    /** The start of the day, week (on the phone's first weekday), month or year [time] falls in. */
    private fun startOf(time: ZonedDateTime, unit: ChronoUnit): ZonedDateTime {
        val day = time.toLocalDate()
        val first = when (unit) {
            ChronoUnit.YEARS -> day.withDayOfYear(1)
            ChronoUnit.MONTHS -> day.withDayOfMonth(1)
            ChronoUnit.WEEKS -> day.with(TemporalAdjusters.previousOrSame(WeekFields.of(Locale.getDefault()).firstDayOfWeek))
            else -> day
        }
        return first.atStartOfDay(time.zone)
    }

    /** [count] of [unit] from now, by name where English has one: "yesterday", "next week", "now". */
    fun named(count: Long, unit: ChronoUnit): String {
        val word = when (unit) {
            ChronoUnit.YEARS -> "year"
            ChronoUnit.MONTHS -> "month"
            ChronoUnit.WEEKS -> "week"
            ChronoUnit.DAYS -> "day"
            ChronoUnit.HOURS -> "hour"
            ChronoUnit.MINUTES -> "minute"
            else -> "second"
        }
        val calendarUnit = unit == ChronoUnit.WEEKS || unit == ChronoUnit.MONTHS || unit == ChronoUnit.YEARS
        when {
            count == 0L && unit == ChronoUnit.DAYS -> return "today"
            count == 0L && unit == ChronoUnit.SECONDS -> return "now"
            count == 0L -> return "this $word"
            count == 1L && unit == ChronoUnit.DAYS -> return "tomorrow"
            count == -1L && unit == ChronoUnit.DAYS -> return "yesterday"
            count == 1L && calendarUnit -> return "next $word"
            count == -1L && calendarUnit -> return "last $word"
        }
        val amount = abs(count)
        val counted = if (amount == 1L) "1 $word" else "$amount ${word}s"
        return if (count > 0) "in $counted" else "$counted ago"
    }
}

/**
 * The tailnet's tagged devices, which Tailscale's plans count apart from people's own: the
 * connector's shareable apps and guest devices, and every tagged device.
 */
data class AdminTaggedDevices(val apps: Long, val guests: Long, val tailnet: Long) {
    companion object {
        val decoder = ObjectDecoder("AdminTaggedDevices") { fields ->
            AdminTaggedDevices(apps = fields.requiredInt("apps"), guests = fields.requiredInt("guests"), tailnet = fields.requiredInt("tailnet"))
        }
    }
}

data class AdminGuestList(
    val guests: List<AdminGuest> = emptyList(),
    val invites: List<AdminInvite> = emptyList(),
    /** Group links, apart from people's invites: open ones, and those the connector canceled. */
    val groupInvites: List<AdminInvite> = emptyList(),
    /** When the connector began noting when guests open apps; null from one that doesn't. */
    val openedSince: Instant? = null,
    /** As of the connector's last sync with the tailnet. */
    val taggedDevices: AdminTaggedDevices? = null,
    /**
     * What the connector can do that older ones can't: "group" invites, and "move" a device to
     * another person. An older connector lists nothing, and is offered neither.
     */
    val can: Set<String> = emptySet(),
) {
    val offersGroupInvites: Boolean get() = "group" in can
    val offersMove: Boolean get() = "move" in can

    /** Whether these guests' device can move to another person: not one that joined through a review invite, which the connector refuses. */
    fun canMove(guests: List<AdminGuest>): Boolean = offersMove && guests.none { it.review }

    /** The open group links these guests joined through, which removing them cancels. */
    fun openGroups(of: List<AdminGuest>): List<AdminInvite> {
        val used = of.mapNotNull { it.inviteId }.toSet()
        return groupInvites.filter { it.state == AdminInvite.sent && it.id in used }
    }

    /** Whether the person has an open invite, for [app] or any: removing them cancels those. */
    fun hasOpenInvites(person: String, app: String? = null, review: Boolean = false): Boolean =
        invites.any { it.person == person && it.state == AdminInvite.sent && (app == null || it.app == app) && (!review || it.review == true) }

    companion object {
        val decoder = ObjectDecoder("AdminGuestList") { fields ->
            AdminGuestList(
                guests = fields.each("guests", AdminGuest.decoder),
                invites = fields.each("invites", AdminInvite.decoder),
                groupInvites = fields.each("groupInvites", AdminInvite.decoder),
                openedSince = fields.date("openedSince"),
                taggedDevices = fields["taggedDevices"]?.let {
                    try {
                        ovenlightJSON.decodeFromJsonElement(AdminTaggedDevices.decoder, it)
                    } catch (_: Exception) {
                        null
                    }
                },
                can = fields.each("can", String.serializer()).toSet(),
            )
        }
    }
}

/** A minted invite. [link], the App Link to send, carries the key and is shown once. */
data class AdminShareResult(
    val invite: AdminInvite,
    val link: String? = null,
    /** The connector's wording of the message to send (its `message`), as `ovenlight share` words it. */
    val sentMessage: String? = null,
) {
    /** What the owner sends: the connector's message, or just the link without one. */
    val message: String get() = sentMessage?.takeIf { it.isNotEmpty() } ?: link ?: ""

    companion object {
        /** As iOS's synthesized decoder reads it: the invite required, the rest missing or null, but never of another type. */
        val decoder = ObjectDecoder("AdminShareResult") { fields ->
            AdminShareResult(
                invite = ovenlightJSON.decodeFromJsonElement(AdminInvite.decoder, fields["invite"] ?: throw SerializationException("invite")),
                link = fields.optionalString("link"),
                sentMessage = fields.optionalString("message"),
            )
        }
    }
}

/** Where a guest device goes: someone new, by the name the owner types, or someone already shared with, by their person ID. */
sealed class AdminMoveTarget {
    data class New(val name: String) : AdminMoveTarget()
    data class Person(val id: String) : AdminMoveTarget()

    val body: Map<String, String>
        get() = when (this) {
            is New -> mapOf("to" to name)
            is Person -> mapOf("person" to id)
        }
}

/**
 * A device moved, and what didn't go as it should though it moved ([errors]), such as saving it
 * or retagging: all the phone reads, as it refreshes after.
 */
data class AdminMoveResult(val errors: List<String>? = null) {
    companion object {
        val decoder = ObjectDecoder("AdminMoveResult") { fields -> AdminMoveResult(fields.connectorErrors()) }
    }
}

/** An answer's `errors`, shown as the connector's words are but starting with a capital; null when there are none it can read. */
private fun JsonObject.connectorErrors(): List<String>? = this["errors"]?.let {
    try {
        ovenlightJSON.decodeFromJsonElement(ListSerializer(String.serializer()), it).map { error ->
            AdminAPI.connectorText(error).replaceFirstChar { it.uppercase() }
        }
    } catch (_: Exception) {
        null
    }
}

data class AdminRevokeResult(val removed: List<AdminGuest>, val errors: List<String>? = null) {
    companion object {
        val decoder = ObjectDecoder("AdminRevokeResult") { fields ->
            AdminRevokeResult(removed = fields.each("removed", AdminGuest.decoder), errors = fields.connectorErrors())
        }
    }
}

data class AdminFeedback(
    val id: String,
    val at: Instant,
    val app: String,
    val from: String,
    val role: String,
    val device: String? = null,
    val pageUrl: String? = null,
    val note: String,
    val screenshot: String? = null,
) {
    val hasScreenshot: Boolean get() = !screenshot.isNullOrEmpty()
    val isFromGuest: Boolean get() = role == "guest"

    companion object {
        val decoder = ObjectDecoder("AdminFeedback") { fields ->
            AdminFeedback(
                id = fields.requiredString("id"),
                at = fields.requiredDate("at"),
                app = fields.requiredString("app"),
                from = fields.string("from") ?: "",
                role = fields.string("role") ?: "",
                note = fields.string("note") ?: "",
                device = fields.string("device"),
                pageUrl = fields.string("pageUrl"),
                screenshot = fields.string("screenshot"),
            )
        }
    }
}

object AdminAPI {
    const val port = 8443
    const val header = "X-Ovenlight-Request"

    /** The instants [parseDate] takes, in seconds since 1970: years 0000 to 9999 and a day each side. */
    val EPOCH_SECONDS = -62_167_305_600L..253_402_387_199L

    /**
     * Go's time.Time JSON: RFC 3339 with up to nine fractional digits. A year outside 0000 to 9999,
     * which RFC 3339 has no digits for and Go never writes, is no date: java.time reads one, and
     * its age in milliseconds overflows a Long. The bound is on the instant, a day wider each side,
     * since Go checks the year in the time's own zone and this phone saves what it read in UTC.
     */
    fun parseDate(text: String): Instant? = try {
        OffsetDateTime.parse(text).toInstant().takeIf { it.epochSecond in EPOCH_SECONDS }
    } catch (_: DateTimeParseException) {
        null
    }

    /**
     * A day the connector names as 2026-10-13: its start on this phone's calendar (in [zone]), so
     * it reads as the same day whatever the time zones.
     */
    fun parseDay(text: String, zone: ZoneId = ZoneId.systemDefault()): Instant? {
        // Split as iOS splits it: empty parts dropped, and parts that aren't numbers ignored.
        val parts = text.split('-').filter { it.isNotEmpty() }.mapNotNull { it.toIntOrNull() }
        if (parts.size != 3) return null
        return try {
            LocalDate.of(parts[0], parts[1], parts[2]).atStartOfDay(zone).toInstant()
        } catch (_: Exception) {
            null
        }
    }

    /** Decodes a reply; the decoders read dates with [parseDate]. */
    fun <T> decode(decoder: DeserializationStrategy<T>, data: ByteArray): T = decodeJSON(decoder, data)

    /** Decodes a list reply one record at a time (see [EachDecoded]). */
    fun <T> decodeEach(decoder: DeserializationStrategy<T>, data: ByteArray): EachDecoded<T> =
        EachDecoded.decode(parseJSON(data), decoder)

    fun url(host: String, path: String): URI? = uri("https://$host:$port$path")

    /**
     * Builds a request. Anything that changes something carries the header the connector
     * requires, which a web page can't add without a CORS preflight.
     */
    fun request(host: String, method: String, path: String, body: Map<String, String>? = null): Request? =
        request(host, method, path, body?.let { ovenlightJSON.encodeToString(MapSerializer(String.serializer(), String.serializer()), it).toByteArray() })

    /** A request whose body is any JSON. */
    fun request(host: String, method: String, path: String, body: JsonObject): Request? = request(host, method, path, body.toString().toByteArray())

    private fun request(host: String, method: String, path: String, bytes: ByteArray?): Request? {
        val url = url(host, path) ?: return null
        return runCatching {
            val request = Request.Builder().url(url.toString()).method(method, bytes?.toRequestBody())
            if (method != "GET") request.header(header, "1")
            if (bytes != null) request.header("Content-Type", "application/json")
            request.build()
        }.getOrNull()
    }

    /** [base] plus [component] percent-encoded as one path segment, its `/` escaped too. */
    fun path(base: String, component: String): String = base + percentEncoded(component, PATH_ALLOWED)

    /** What iOS's `urlPathAllowed` keeps besides ASCII letters and digits, less `/`. */
    private const val PATH_ALLOWED = "!$&'()*+,-.:;=@_~"

    /**
     * The `{"error": "...", "code": "..."}` the connector answers with. One longer than a connector
     * writes, which a sharer's could send to stall the phone drawing it, is left for the caller's own words.
     */
    fun errorMessage(data: ByteArray): String? = errorBody(data)?.error?.takeIf { it.length <= 1000 }?.let(::connectorText)

    /** A message the connector wrote, which marks commands with backticks as a terminal reads them: the phone leaves them out. */
    fun connectorText(text: String): String = text.replace("`", "")

    internal fun errorBody(data: ByteArray): ErrorBody? = try {
        decodeJSON(ErrorBody.serializer(), data)
    } catch (_: Exception) {
        null
    }
}

/** The connector's JSON error: its words, and the code to act on. */
@Serializable
internal class ErrorBody(val error: String? = null, val code: String? = null)

/**
 * What went wrong, as the connector names it: `code` in its JSON errors, or the
 * `Ovenlight-Error` header. Only a code this version knows acts; anything else is an unknown
 * failure that never ends access or deletes anything.
 */
enum class ConnectorError(val code: String) {
    NotInvited("not_invited"),
    UsedElsewhere("used_elsewhere"),
    OtherPerson("other_person"),
    OwnerOnly("owner_only"),
    NotFound("not_found"),
    BadRequest("bad_request"),
    NameTaken("name_taken"),
    RateLimited("rate_limited"),
    TooLarge("too_large"),
    Unavailable("unavailable"),
    UnknownCaller("unknown_caller"),
    OtherNode("other_node"),
    ;

    companion object {
        const val header = "Ovenlight-Error"

        /** The code in a JSON error body, else the header's. */
        operator fun invoke(header: String?, body: ByteArray): ConnectorError? {
            val code = AdminAPI.errorBody(body)?.code ?: header ?: return null
            val trimmed = code.trimmingWhitespace()
            return entries.firstOrNull { it.code == trimmed }
        }
    }
}

sealed class AdminError : Exception() {
    data object NotOwner : AdminError()

    data object Unreachable : AdminError()

    data class Failed(val reason: String) : AdminError()

    override val message: String
        get() = when (this) {
            NotOwner -> "The Ovenlight connector on this computer is set up for another owner. To make it yours, run ovenlight setup-sharing --owner with your login there."
            Unreachable -> "Couldn’t reach the computer. It may be asleep or offline."
            is Failed -> reason.replaceFirstChar { it.uppercase() }
        }
}

/** Talks to one connector's admin API through the owner's own node. */
class AdminClient(val host: String, private val session: Send) {
    /** Sends a request and reads its answer with [decode]. */
    private suspend fun <T> send(method: String, path: String, body: Map<String, String>? = null, decode: (ByteArray) -> T): T {
        val data = raw(method, path, body)
        return try {
            decode(data)
        } catch (_: Exception) {
            throw AdminError.Failed(UNREADABLE)
        }
    }

    /** What the connector's error answer says, as [raw] throws it. */
    private fun refusal(response: FetchResponse): AdminError = when {
        response.status == 403 && ConnectorError(response.header(ConnectorError.header), response.body) == ConnectorError.OwnerOnly -> AdminError.NotOwner
        else -> AdminError.Failed(
            AdminAPI.errorMessage(response.body) ?: "The Ovenlight connector on this computer returned an error (${response.status}). Run ovenlight doctor there.",
        )
    }

    /**
     * Sends a request. A lost first WireGuard handshake shows up as no answer, which a GET asks
     * again after, though not after a timeout: a computer that didn't answer in the request's time
     * won't the next. No answer can't say whether a change reached the computer, so a change is
     * never sent twice.
     */
    suspend fun raw(method: String, path: String, body: Map<String, String>? = null): ByteArray = answer(method, path, body).body

    /** As [raw], with the whole answer. */
    private suspend fun answer(method: String, path: String, body: Map<String, String>? = null): FetchResponse {
        val request = AdminAPI.request(host, method, path, body) ?: throw AdminError.Unreachable
        var attempt = 0
        while (true) {
            attempt += 1
            val sent = TimeSource.Monotonic.markNow()
            val response = session(request)
            if (response == null) {
                // Sooner than any request's time, past the 8 s the proxy holds one for a node.
                if (method == "GET" && attempt < 3 && sent.elapsedNow() < 10.seconds) {
                    delay(600L * attempt)
                    continue
                }
                throw AdminError.Unreachable
            }
            if (response.status == 200) return response
            throw refusal(response)
        }
    }

    /**
     * `GET /v1/pilot-light`, or with [proof] `PUT`, which hands the computer a purchase: its
     * Pilot Light as it answers. A connector from before Pilot Light answers 404 `not_found`.
     */
    suspend fun pilotLight(proof: String? = null): PilotLightAnswer =
        pilotLight(AdminAPI.request(host, if (proof == null) "GET" else "PUT", "/v1/pilot-light", proof?.let { mapOf("proof" to it) }))

    /** `PUT /v1/pilot-light/alerts`: one change to the computer's Offline Alert, answered with its Pilot Light as `GET` does. */
    suspend fun pilotLightAlerts(change: SleepAlertChange): PilotLightAnswer = pilotLight(change.body?.let { AdminAPI.request(host, "PUT", "/v1/pilot-light/alerts", it) })

    private suspend fun pilotLight(request: Request?): PilotLightAnswer {
        val response = session(request ?: return PilotLightAnswer.Failed) ?: return PilotLightAnswer.Failed
        return when {
            response.status == 200 -> runCatching { PilotLightAnswer.Status(PilotLightStatus.decode(response.body).copy(answered = Instant.now())) }.getOrDefault(PilotLightAnswer.Refused(UNREADABLE))
            response.status == 404 && ConnectorError(response.header(ConnectorError.header), response.body) == ConnectorError.NotFound ->
                PilotLightAnswer.TooOld(PilotLightComputer.TooOld.updatesItself(response.header(CONNECTOR_VERSION)))
            else -> PilotLightAnswer.Refused(refusal(response).message)
        }
    }

    /** `GET /v1/apps`, with the computer the answer states. */
    suspend fun apps(): OwnerSharing.Answer {
        val response = answer("GET", "/v1/apps")
        val apps = try {
            AdminAPI.decodeEach(AdminApp.decoder, response.body)
        } catch (_: Exception) {
            throw AdminError.Failed(UNREADABLE)
        }
        return OwnerSharing.Answer(OwnerSharing.computerCode(response.header(OwnerSharing.COMPUTER_HEADER)), apps)
    }
    suspend fun guests(): AdminGuestList = send("GET", "/v1/guests") { AdminAPI.decode(AdminGuestList.decoder, it) }
    suspend fun feedback(limit: Int = 100): List<AdminFeedback> = send("GET", "/v1/feedback?limit=$limit") { AdminAPI.decodeEach(AdminFeedback.decoder, it).elements }
    suspend fun screenshot(id: String): ByteArray = raw("GET", AdminAPI.path("/v1/feedback/", id) + "/screenshot")
    suspend fun createInvite(to: String, app: String): AdminShareResult = send("POST", "/v1/invites", mapOf("to" to to, "app" to app), ::shareResult)

    /** An invite for someone already shared with: another app, or another device. */
    suspend fun createInvite(person: GuestPerson, app: String): AdminShareResult = send("POST", "/v1/invites", mapOf("person" to person.id, "app" to app), ::shareResult)

    /** One link for a group chat: each who joins types their name and becomes their own person. */
    suspend fun createGroupInvite(label: String, app: String): AdminShareResult = send("POST", "/v1/invites", mapOf("group" to label, "app" to app), ::shareResult)

    suspend fun cancelInvite(id: String): AdminInvite = send("DELETE", AdminAPI.path("/v1/invites/", id)) { AdminAPI.decode(AdminInvite.decoder, it) }

    /** Removes a person from one app, every device of theirs. */
    suspend fun removeGuest(person: GuestPerson, app: String): AdminRevokeResult = revoke(AdminAPI.path("/v1/guests/", person.id) + "?app=$app&by=person")

    /** Removes a person from every app: all their devices, and their unused invites. */
    suspend fun removePerson(id: String): AdminRevokeResult = revoke(AdminAPI.path("/v1/guests/", id) + "?by=person")

    /** Puts a device, with every app it has, under another person. */
    suspend fun moveDevice(id: String, to: AdminMoveTarget): AdminMoveResult =
        send("POST", AdminAPI.path("/v1/guests/", id) + "/move", to.body) { AdminAPI.decode(AdminMoveResult.decoder, it) }

    /** Removes one device from every app. */
    suspend fun removeDevice(id: String): AdminRevokeResult = revoke(AdminAPI.path("/v1/guests/", id))

    private fun shareResult(data: ByteArray) = AdminAPI.decode(AdminShareResult.decoder, data)

    private suspend fun revoke(path: String) = send("DELETE", path) { AdminAPI.decode(AdminRevokeResult.decoder, it) }

    private companion object {
        const val UNREADABLE = "The Ovenlight connector on this computer sent a reply this version of the app doesn’t understand. Update both to the latest version."

        /** The connector's version on every reply, connector/main.go's versionHeader. */
        const val CONNECTOR_VERSION = "Ovenlight-Connector-Version"
    }
}

/**
 * What the owner's connectors report, for People & sharing and the menus' Share. One connector
 * serves the same admin API on each of its app nodes, so Ovenlight asks one node per computer
 * once it knows which hosts share a computer (see [load]). Its state belongs to [scope]'s
 * dispatcher, the main thread in the app.
 */
class OwnerSharing(
    private val nodes: NodeManager,
    /** Where each computer's last listing outlives a restart ([LastListing]). */
    private val store: KeyValueStore,
    private val scope: CoroutineScope,
    /** Milliseconds on a clock that counts while the phone sleeps. */
    private val now: () -> Long,
    private val log: (String) -> Unit,
) {
    data class Machine(
        /** The app node Ovenlight talks to. */
        val adminHost: String,
        val apps: List<AdminApp>,
        val guests: AdminGuestList = AdminGuestList(),
        val feedback: List<AdminFeedback> = emptyList(),
        /** Why the last pass couldn't list it, when it kept what the pass before listed. */
        val problem: String? = null,
    ) {
        val id: String get() = adminHost
        val hosts: List<String> get() = listOf(adminHost) + apps.mapNotNull { it.host }

        /**
         * What a screen with several computers heads this one with, as Pilot Light names it
         * ([PilotLightCopy.computerFirst]): the name the connector gave, else its apps, never
         * the app node's MagicDNS name.
         */
        fun title(computers: Map<String, PilotLightComputer>): String =
            PilotLightCopy.computerFirst((computers[adminHost] as? PilotLightComputer.Status)?.status?.computer, apps.map { it.name })
    }

    /** One computer's listing, as [vouched] keeps it. */
    data class Listing(val apps: List<AdminApp>, val covered: Set<String>)

    /** One computer's answer to `GET /v1/apps`: the code it states ([COMPUTER_HEADER]), none from an older connector, and its apps. */
    data class Answer(val computer: String?, val apps: EachDecoded<AdminApp>)

    /**
     * What a computer listed the last time it answered, kept on the phone by the code it states
     * so [unpublished] compares with it after a restart too.
     */
    @Serializable
    data class LastListing(val apps: List<ListedApp>) {
        /** A stopped app is listed with no address, by its slug, and keeps the address and node it last had. */
        @Serializable
        data class ListedApp(val slug: String, val host: String? = null, val node: String? = null)

        val nodes: Set<String> get() = apps.mapNotNull { it.node }.toSet()
    }

    /** One pass's apps to take off this phone, and each computer's [LastListing] after it. */
    data class Unpublished(val gone: List<WebApp>, val listings: Map<String, LastListing>)

    /** Each computer's [LastListing] by its code, kept until Sign Out ([forget]). */
    private var lastListings: Map<String, LastListing>
        get() = listings(store.getString(LISTINGS_KEY))
        set(value) = if (value.isEmpty()) store.remove(LISTINGS_KEY) else store.putString(LISTINGS_KEY, json.encodeToString(value))

    private val mutableMachines = MutableStateFlow<List<Machine>>(emptyList())
    val machines: StateFlow<List<Machine>> = mutableMachines
    private val mutableLoading = MutableStateFlow(false)
    val isLoading: StateFlow<Boolean> = mutableLoading
    private val mutableProblem = MutableStateFlow<String?>(null)
    val problem: StateFlow<String?> = mutableProblem
    private var lastRefresh: Long? = null

    /** The refresh under way, and whether someone asked for another while it ran. */
    private var loading: Job? = null
    private var again = false
    private var latestApps = emptyList<WebApp>()

    /** The admin API goes over the owner's node, so it needs the owner connected. */
    val isAvailable: Boolean get() = nodes.ownerIsConnected

    /** The owner's apps a pass found their computer no longer publishes ([unpublished]), to take off this phone. */
    var onUnpublished: (List<WebApp>) -> Unit = {}

    /** A client for [machine]'s admin API, through the owner's node. */
    fun client(machine: Machine): AdminClient? = client(machine.adminHost)

    fun client(adminHost: String): AdminClient? = nodes.owner.makeSession(timeoutMillis = 30_000)?.let { AdminClient(adminHost, it) }

    /** The connector's view of one of the owner's apps, by host. */
    fun info(app: WebApp): Pair<Machine, AdminApp>? {
        if (app.isShared) return null
        val host = Discovery.normalizedHost(app.host)
        for (machine in mutableMachines.value) {
            machine.apps.firstOrNull { it.host == host }?.let { return machine to it }
        }
        return null
    }

    /**
     * Lists every computer's apps, guests and feedback. Asked while a refresh runs (after a
     * change, say), it runs once more after that one, for everyone who asked meanwhile. The
     * refresh belongs to [scope], so a screen that closes doesn't cut it short.
     */
    suspend fun refresh(apps: List<WebApp>) {
        if (!isAvailable) return
        latestApps = apps
        loading?.let {
            again = true
            return it.join()
        }
        val job = scope.launch {
            do {
                again = false
                load(latestApps)
            } while (again)
            loading = null
            mutableLoading.value = false
        }
        loading = job
        mutableLoading.value = true
        job.join()
    }

    /** Everything, unless it was read in the last few seconds or is being read: for the launcher's menus and an open app's Share. */
    suspend fun refreshIfStale(apps: List<WebApp>) {
        loading?.let { return it.join() }
        lastRefresh?.let { if (now() - it < 15_000) return }
        refresh(apps)
    }

    /**
     * One pass over the owner's online computers, all at once. A connector lists all its apps on
     * each app node, so after [firstRound] only hosts no answer listed are asked, those a
     * computer that didn't answer had listed last time.
     */
    private suspend fun load(apps: List<WebApp>) {
        val session = nodes.owner.makeSession(timeoutMillis = 15_000) ?: return
        val owners = nodes.ownersHosts
        val candidates = candidateHosts(apps, nodes.owner.discovered.value, nodes.ownersOnlineHosts, Discovery.taggedHosts(nodes.owner.status.value))
        val found = mutableListOf<Machine>()
        val covered = mutableSetOf<String>()
        val asked = mutableSetOf<String>()
        val failures = mutableListOf<String>()
        val failedHosts = mutableMapOf<String, AdminError>()
        val answers = mutableMapOf<String, Answer>()
        fun failed(host: String, error: AdminError) {
            log("admin $host: $error")
            failures += error.message
            failedHosts[host] = error
        }
        var round = firstRound(candidates, mutableMachines.value)
        while (round.isNotEmpty()) {
            asked += round
            val listings = ask(round) { AdminClient(it, session).apps() }
            val listed = mutableListOf<Machine>()
            for (host in round) {
                if (host in covered) continue
                listings[host]?.fold(
                    onSuccess = { answer ->
                        answers[host] = answer
                        val listing = vouched(answer.apps.elements, owners)
                        covered += host
                        covered += listing.covered
                        listed += Machine(adminHost = host, apps = listing.apps)
                    },
                    onFailure = { failed(host, it as AdminError) },
                )
            }
            val details = ask(listed.map { it.adminHost }) { host ->
                coroutineScope {
                    val client = AdminClient(host, session)
                    val guests = async { client.guests() }
                    val feedback = async { client.feedback() }
                    guests.await() to feedback.await()
                }
            }
            for (machine in listed) {
                details[machine.adminHost]?.fold(
                    onSuccess = { (guests, feedback) -> found += machine.copy(guests = guests, feedback = feedback) },
                    onFailure = { error ->
                        // Its listing answered, so it stays, with its people and feedback as they were, and why.
                        failed(machine.adminHost, error as AdminError)
                        val before = mutableMachines.value.firstOrNull { it.adminHost == machine.adminHost }
                        found += machine.copy(guests = before?.guests ?: machine.guests, feedback = before?.feedback ?: machine.feedback, problem = error.message)
                    },
                )
            }
            round = candidates.filter { it !in covered && it !in asked }
        }
        // The map as it is after the answers, not as last polled: an app that moved in the
        // meantime shows at its new node.
        val status = if (answers.isEmpty()) null else nodes.owner.readStatus()
        // A Sign Out while the map was read ended the pass: nothing it found is kept or removed.
        // A read from the node already ends a cancelled pass on its return; this also covers one
        // that returns without suspending.
        currentCoroutineContext().ensureActive()
        val removed = unpublished(lastListings, answers, status, apps, owners)
        // A computer whose admin host failed this pass, with any error, keeps what it said last
        // and shows why, so its pages and menus don't empty out meanwhile; its apps show offline
        // only when it couldn't be reached. So does one asleep, the owner's but listed offline,
        // which was asked nothing, while no answer covers any of its apps: one app node can stay
        // offline after its app is unpublished while the computer answers on another. One that
        // answered on another host doesn't, nor one no longer among the owner's computers.
        val asleep = owners - nodes.ownersOnlineHosts
        val answered = found.flatMap { it.hosts }.toSet()
        val kept = mutableMachines.value.mapNotNull { machine ->
            val isAsleep = machine.adminHost in asleep && machine.apps.none { it.host in answered }
            val error = (failedHosts[machine.adminHost] ?: AdminError.Unreachable.takeIf { isAsleep })
                ?.takeIf { machine.adminHost !in answered } ?: return@mapNotNull null
            val apps = if (error == AdminError.Unreachable) machine.apps.map { it.copy(online = false) } else machine.apps
            machine.copy(apps = apps, problem = error.message)
        }
        mutableMachines.value = found + kept
        lastListings = removed.listings
        if (removed.gone.isNotEmpty()) onUnpublished(removed.gone)
        // A pass that only failed doesn't count as fresh: the next menu asks again.
        if (found.isNotEmpty() || failures.isEmpty()) lastRefresh = now()
        mutableProblem.value = when {
            found.isNotEmpty() -> null
            // On a node Tailnet Lock keeps out, the lock is why nothing answered, asked or not.
            nodes.owner.isLockedOut -> ConnectionCopy.lockedOutDetail
            else -> failures.firstOrNull()
        }
    }

    /** Sends one request to each host at once; a failure is always an [AdminError]. */
    private suspend fun <T> ask(hosts: List<String>, request: suspend (String) -> T): Map<String, Result<T>> = coroutineScope {
        hosts.map { host ->
            async {
                host to try {
                    Result.success(request(host))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    Result.failure(e as? AdminError ?: AdminError.Unreachable)
                }
            }
        }.awaitAll().toMap()
    }

    /** The owner signed out: nothing their connectors said stays, and a refresh under way stops. */
    fun forget() {
        loading?.cancel()
        loading = null
        again = false
        lastRefresh = null
        mutableLoading.value = false
        mutableMachines.value = emptyList()
        lastListings = emptyMap()
        mutableProblem.value = null
    }

    /** Debug builds' `sharingFixture`: what a connector would report, for screenshots without one. */
    fun useFixture(fixture: List<Machine>) {
        mutableMachines.value = fixture
    }

    companion object {
        /** The preferences key for [lastListings]. */
        const val LISTINGS_KEY = "ownerComputerListings"

        /** The computer's one-way code on each admin answer of an owner's (connector/admin.go's computerHeader). */
        const val COMPUTER_HEADER = "Ovenlight-Computer"

        private val json = Json { ignoreUnknownKeys = true }
        private val codePattern = Regex("[0-9a-f]{4}(-[0-9a-f]{4}){4}")

        /** The code in a [COMPUTER_HEADER], or none for a missing or misshapen one. */
        fun computerCode(header: String?): String? = header?.takeIf(codePattern::matches)

        /** The listings saved under [LISTINGS_KEY]. One kept before computers stated codes reads as none. */
        fun listings(saved: String?): Map<String, LastListing> =
            saved?.let { runCatching { json.decodeFromString<Map<String, LastListing>>(it) }.getOrNull() }.orEmpty()

        /**
         * Candidate hosts: the owner's apps found through connectors, and the [tagged] app nodes,
         * which a probe may have missed, only among [ownersHosts] (the ones online now).
         */
        fun candidateHosts(apps: List<WebApp>, discovered: List<DiscoveredApp>, ownersHosts: Set<String>, tagged: Set<String> = emptySet()): List<String> {
            val hosts = apps.filter { !it.isShared && it.discovered }.map { Discovery.normalizedHost(it.host) } +
                discovered.map { Discovery.normalizedHost(it.host) } + tagged
            return hosts.toSet().filter { it in ownersHosts }.sorted()
        }

        /**
         * One computer's listing, without apps on hosts it can't vouch for (any but the owner's own
         * computers: a connector can list any name), and the hosts it covers so no other computer is
         * asked about them.
         */
        fun vouched(listed: List<AdminApp>, ownersHosts: Set<String>): Listing {
            val covered = listed.mapNotNull { it.host }.toSet().intersect(ownersHosts)
            return Listing(listed.filter { app -> app.host?.let { it in covered } ?: true }, covered)
        }

        /**
         * The owner's apps that this pass's [answers], by the host each came from, show
         * unpublished, and each computer's listing after it. App H of the computer stating code C
         * goes only when C answered once this pass, continuing its listing in [before] (it states
         * a node that listing states), every entry of every answer read, C's answer no longer
         * lists H by host or slug, no other answer names H (one stating no code included), and
         * [status], read after the answers and loaded, shows H's name at the node C stated for H,
         * offline: an unpublished app's node is closed. Online, the map may predate a move, so H
         * is carried. Another node at the name means it moved, and none (a shareable app's,
         * deleted) can't tell. Only apps found on the owner's computers, never one shared with
         * this phone or added by its address ([WebApp.addedByAddress]).
         *
         * A listing is replaced by its computer's answer, and kept as it was only with no answer,
         * two stating one code or an unread entry. An answer that continues nothing (a copy of
         * the computer's state elsewhere, or every node rebuilt) is taken as a first, so it
         * removes nothing. An app it no longer lists stays in it while that can't be told yet: no
         * loaded map, or an answer stating no code lists it. A listing goes once another code
         * states one of its nodes. An answer stating no code stores nothing. [ownersHosts]
         * vouches for every app kept, carried ones and a stopped one's last address too, as
         * [vouched] does: one with no address stays.
         */
        fun unpublished(before: Map<String, LastListing>, answers: Map<String, Answer>, status: TailnetStatus?, apps: List<WebApp>, ownersHosts: Set<String>): Unpublished {
            if (answers.values.any { it.apps.skipped.isNotEmpty() }) return Unpublished(emptyList(), before)
            fun hostsIn(answers: Map<String, Answer>) = answers.flatMap { (host, answer) -> answer.apps.elements.mapNotNull { it.host } + host }.toSet()
            val unstated = hostsIn(answers.filterValues { it.computer == null })
            val peerAt = status?.takeIf { NodePins.isLoaded(it) }?.peers?.associateBy { Discovery.normalizedHost(it.dnsName) }
            val byCode = answers.entries.mapNotNull { entry -> entry.value.computer?.let { it to entry } }.groupBy({ it.first }, { it.second })
            val gone = mutableSetOf<String>()
            val listings = before.toMutableMap()
            for ((code, stating) in byCode) {
                val (from, answer) = stating.singleOrNull() ?: continue
                val now = answer.apps.elements
                // Only the other answers name an app: an unpublished app's own node can answer for
                // a moment after its config changed, without listing itself.
                val listed = hostsIn(answers - from)
                // An answer that continues nothing (no node it states is among the listing's, as
                // with a listing that states none) is a first: it replaces the listing and removes nothing.
                val last = before[code]?.takeIf { listing -> now.any { it.node != null && it.node in listing.nodes } }
                val hosts = now.mapNotNull { it.host }.toSet()
                val slugs = now.map { it.slug }.toSet()
                val carried = last?.apps.orEmpty().filter { app ->
                    val host = app.host ?: return@filter false
                    when {
                        app.slug in slugs || host in hosts -> false
                        host in unstated -> true
                        host in listed -> false
                        peerAt == null -> true
                        app.node == null || peerAt[host]?.id != app.node -> false
                        peerAt[host]?.online == true -> true
                        else -> {
                            gone += host
                            false
                        }
                    }
                }
                val kept = now.map { app ->
                    val stopped = if (app.host == null) last?.apps?.firstOrNull { it.slug == app.slug } else null
                    LastListing.ListedApp(app.slug, app.host ?: stopped?.host, app.node ?: stopped?.node)
                }
                // Vouched after a stopped app takes its last address, so that address is checked too.
                listings[code] = LastListing((kept + carried).filter { app -> app.host?.let { it in ownersHosts } ?: true })
            }
            val stated = byCode.mapValues { (_, answers) -> answers.flatMap { answer -> answer.value.apps.elements.mapNotNull { it.node } }.toSet() }
            val taken = listings.filter { (code, listing) -> stated.any { (other, nodes) -> other != code && listing.nodes.any(nodes::contains) } }.keys
            // The last app on a computer never goes this way: with no app left there, nothing there answers.
            return Unpublished(apps.filter { !it.isShared && it.discovered && !it.addedByAddress && Discovery.normalizedHost(it.host) in gone }, listings - taken)
        }

        /**
         * The hosts to ask first: each computer that answered last time, through the host it answered
         * on, then every host none of those listed. Answers are taken in this order, so a computer
         * keeps its admin host (and the screens showing it) while that answers.
         */
        fun firstRound(candidates: List<String>, known: List<Machine>): List<String> {
            val hosts = candidates.toSet()
            val kept = known.filter { it.adminHost in hosts }
            val listed = kept.flatMap { it.hosts }.toSet()
            return kept.map { it.adminHost }.sorted() + candidates.filter { it !in listed }
        }
    }
}

/** Decodes a JSON object with [decode]: the admin API's records, which Ovenlight reads but never writes. */
class ObjectDecoder<T>(name: String, private val decode: (JsonObject) -> T) : DeserializationStrategy<T> {
    override val descriptor = buildClassSerialDescriptor("com.snowyghost.ovenlight.$name")

    override fun deserialize(decoder: Decoder): T {
        val fields = (decoder as JsonDecoder).decodeJsonElement() as? JsonObject ?: throw SerializationException("not an object")
        return decode(fields)
    }
}

/**
 * An integer field, 64 bits as iOS's Int, or null when it's missing, null or another type. A
 * whole number written as 1.0 counts, as iOS reads it.
 */
internal fun JsonObject.int(key: String): Long? {
    val value = (this[key] as? JsonPrimitive)?.takeIf { !it.isString } ?: return null
    value.longOrNull?.let { return it }
    val number = value.doubleOrNull ?: return null
    return if (number % 1.0 == 0.0 && number >= Long.MIN_VALUE.toDouble() && number < Long.MAX_VALUE.toDouble()) number.toLong() else null
}

/** An integer field that must be there and be one. */
internal fun JsonObject.requiredInt(key: String): Long = int(key) ?: throw SerializationException(key)

/** A date field as [AdminAPI.parseDate] reads it, or null when it's missing, null or not a date. */
internal fun JsonObject.date(key: String): Instant? = string(key)?.let(AdminAPI::parseDate)

/** A date field that must be there and be a date. */
internal fun JsonObject.requiredDate(key: String): Instant = date(key) ?: throw SerializationException(key)

/** A string field that may be missing or null, but fails as another type. */
private fun JsonObject.optionalString(key: String): String? {
    val value = this[key]
    if (value == null || value == JsonNull) return null
    return string(key) ?: throw SerializationException(key)
}

/** A list field decoded one record at a time; empty when it's missing or not a list. */
private fun <T> JsonObject.each(key: String, decoder: DeserializationStrategy<T>): List<T> {
    val list = this[key] ?: return emptyList()
    return try {
        EachDecoded.decode(list, decoder).elements
    } catch (_: Exception) {
        emptyList()
    }
}

/**
 * Names as iOS's localizedStandardCompare orders them, with the phone's own ICU: in its
 * language, numbers by their value ("Guest 2" before "Guest 10"), case only when nothing else
 * differs ("sam" before "Sam"), and of names ICU calls equal the shorter first ("1" before "01").
 */
internal fun standardOrder(): Comparator<String> {
    val collator = (Collator.getInstance() as RuleBasedCollator).apply {
        numericCollation = true
        strength = Collator.TERTIARY
    }
    return Comparator { a, b -> collator.compare(a, b).takeIf { it != 0 } ?: a.length.compareTo(b.length).takeIf { it != 0 } ?: a.compareTo(b) }
}
