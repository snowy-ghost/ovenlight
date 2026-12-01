package com.snowyghost.ovenlight

import java.io.File
import java.net.URI
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.security.SecureRandom
import java.time.Instant
import java.time.temporal.ChronoUnit
import java.util.UUID
import java.util.logging.Logger
import kotlin.math.roundToLong
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.DeserializationStrategy
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerializationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationStrategy
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.descriptors.buildClassSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonDecoder
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonEncoder
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.put

/**
 * Ovenlight's place in someone else's network: a guest device, one per owner whose invite was
 * accepted, with its own node, state directory and local proxy route. The owner's own network
 * is not a stored membership; it is always [ownerID].
 */
@Serializable(with = Membership.Serializer::class)
data class Membership(
    val id: String,
    /** The person who shared ("Riley"). */
    val ownerName: String,
    val controlURL: URI,
    /** The part of the app names after the first label; with the control URL it tells one owner's network from another. */
    val networkDomain: String,
    /**
     * This phone's person's name in the owner's network, as a claim answered or whoami says now.
     * Never an invite's `to`: a claim that hasn't landed names no one yet.
     */
    val guestName: String,
    val created: Instant,
    /**
     * The node registered with an invite key at least once. From then on it restarts from its
     * saved state, and losing its login means the owner removed it.
     */
    val joined: Boolean,
    /** Invites accepted but not claimed yet, with their keys. */
    val pendingClaims: List<PendingClaim>,
    /** This phone's name in the owner's network, its own per membership so owners who compare notes can't tell it's the same phone. */
    val hostName: String,
    /**
     * Left, or its last app removed, while a connector was still owed word of it: out of every
     * screen, and its node kept only until that word goes (see GuestManager.collectOrphans).
     */
    val leaving: Boolean = false,
    /** A trial server's network, from an invite's mark ([InviteLink.isTrial]). Once set, it stays. */
    val trial: Boolean = false,
) {
    constructor(invite: InviteLink, id: String = UUID.randomUUID().toString().uppercase(), created: Instant = savedNow()) : this(
        id = id, ownerName = invite.owner, controlURL = invite.control, networkDomain = invite.networkDomain,
        guestName = "", created = created, joined = false, pendingClaims = emptyList(), hostName = randomHostName(), trial = invite.isTrial,
    )

    fun matches(invite: InviteLink): Boolean =
        controlURL.toString() == invite.control.toString() && networkDomain == invite.networkDomain

    /** The key a node that hasn't joined yet registers with. */
    val joinKey: String? get() = if (joined) null else pendingClaims.firstOrNull()?.invite?.key

    companion object {
        /** The owner's own node. */
        const val ownerID = "owner"

        private val random = SecureRandom()

        /** `ovenlight-` plus a short random suffix. */
        fun randomHostName(): String {
            val alphabet = "abcdefghijklmnopqrstuvwxyz0123456789"
            return "ovenlight-" + (1..6).map { alphabet[random.nextInt(alphabet.length)] }.joinToString("")
        }
    }

    /**
     * Only what the node runs on is required; the rest falls back, so a file another version
     * wrote still loads.
     */
    object Serializer : KSerializer<Membership> {
        override val descriptor = buildClassSerialDescriptor("com.snowyghost.ovenlight.Membership")

        override fun deserialize(decoder: Decoder): Membership {
            val fields = (decoder as JsonDecoder).decodeJsonElement() as? JsonObject ?: throw SerializationException("not an object")
            val claims = fields["pendingClaims"]?.let {
                try {
                    EachDecoded.decode(it, PendingClaim.serializer()).elements
                } catch (_: Exception) {
                    null
                }
            }
            return Membership(
                id = fields.requiredString("id"),
                controlURL = uri(fields.requiredString("controlURL")) ?: throw SerializationException("controlURL"),
                networkDomain = fields.requiredString("networkDomain"),
                joined = fields.boolean("joined") ?: throw SerializationException("joined"),
                hostName = fields.requiredString("hostName"),
                ownerName = fields.string("ownerName") ?: "",
                guestName = fields.string("guestName") ?: "",
                created = fields["created"]?.let(SavedDate::decode) ?: SavedDate.distantPast,
                pendingClaims = claims ?: emptyList(),
                leaving = fields.boolean("leaving") ?: false,
                trial = fields.boolean("trial") ?: false,
            )
        }

        override fun serialize(encoder: Encoder, value: Membership) {
            val json = (encoder as JsonEncoder).json
            encoder.encodeJsonElement(
                buildJsonObject {
                    put("id", value.id)
                    put("ownerName", value.ownerName)
                    put("controlURL", value.controlURL.toString())
                    put("networkDomain", value.networkDomain)
                    put("guestName", value.guestName)
                    put("created", SavedDate.encode(value.created))
                    put("joined", value.joined)
                    put("pendingClaims", json.encodeToJsonElement(ListSerializer(PendingClaim.serializer()), value.pendingClaims))
                    put("hostName", value.hostName)
                    put("leaving", value.leaving)
                    put("trial", value.trial)
                },
            )
        }
    }
}

/**
 * An accepted invite waiting for its claim at the owner's connector. [registeredNode]: this
 * invite's key registered the node, so the owner's network took the link, and only then may its
 * starter copy open ([Mailbox.openStarter]).
 */
@Serializable
data class PendingClaim(
    val invite: InviteLink,
    val registeredNode: Boolean? = null,
    /** The name typed for a group invite, which its claim sends. */
    val name: String? = null,
    /** The connector refused [name] as taken: the claim waits for another, after a relaunch too (GuestManager.rename). */
    val nameTaken: Boolean? = null,
    /**
     * When this claim first found its computer out of reach, with a network, where a starter copy
     * would open (GuestManager.openStarter): its wait counts from here.
     */
    @Serializable(with = SavedDate::class) val outOfReach: Instant? = null,
)

/**
 * The guest memberships, saved as JSON in [directory] (the app's `files/Ovenlight`). Main thread
 * only. Android keeps them out of backups and device transfer by the manifest's rules, as it
 * does every file.
 */
class MembershipStore(directory: File) {
    private val state = MutableStateFlow<List<Membership>>(emptyList())

    /** The memberships, for screens to observe: none that's [Membership.leaving]. */
    val membershipsFlow: StateFlow<List<Membership>> = state
    val memberships: List<Membership> get() = state.value

    /** Every membership, the leaving ones too, whose nodes stay until they go. */
    var all: List<Membership> = emptyList()
        private set(value) {
            field = value
            state.value = value.filter { !it.leaving }
            onChange()
        }

    val leaving: List<Membership> get() = all.filter { it.leaving }

    /** Runs after every change to [all]: the node manager makes the nodes of new ones. */
    var onChange: () -> Unit = {}

    private val saved = SavedList(File(directory, "memberships.json"), Membership.serializer(), "memberships")

    /** The file is there but couldn't be read: nothing may clean up after the empty list until a reload reads it. */
    val loadFailed: Boolean get() = saved.loadFailed

    /** Every saved membership was read, so cleaning up after the list deletes only what it means to. */
    val readInFull: Boolean get() = saved.readInFull

    init {
        directory.mkdirs()
        load()
    }

    /** Reads the file again if it couldn't be read before. */
    fun reloadIfFailed() {
        if (loadFailed) load()
    }

    private fun load() {
        saved.load()?.let { all = it }
    }

    operator fun get(id: String): Membership? = all.firstOrNull { it.id == id }

    fun membership(invite: InviteLink): Membership? = memberships.firstOrNull { it.matches(invite) }

    fun upsert(membership: Membership) {
        val index = all.indexOfFirst { it.id == membership.id }
        all = if (index >= 0) all.toMutableList().apply { set(index, membership) } else all + membership
        save()
    }

    fun update(id: String, change: (Membership) -> Membership) {
        val index = all.indexOfFirst { it.id == id }
        if (index < 0) return
        all = all.toMutableList().apply { set(index, change(get(index))) }
        save()
    }

    fun delete(id: String) {
        all = all.filter { it.id != id }
        save()
    }

    private fun save() = saved.save(all)
}

/**
 * One saved list, in [file]. A file that is there but can't be read or decoded sets [loadFailed],
 * and nothing is saved over it until a load reads it. Entries this version can't read are kept
 * and written back (see [SavedJSON.List]).
 */
class SavedList<Element>(private val file: File, private val serializer: KSerializer<Element>, private val label: String) {
    var loadFailed = false
        private set

    private var unread: List<JsonElement> = emptyList()

    init {
        file.parentFile?.let { CopyStore.sweepTemporaries(it, "${file.name}.") }
    }

    /** Every entry was read, so cleaning up after the list deletes only what it means to. */
    val readInFull: Boolean get() = !loadFailed && unread.isEmpty()

    /** The list as saved, empty without a file; null when the file couldn't be read. */
    fun load(): List<Element>? = try {
        val list = SavedJSON.read(serializer, file) ?: SavedJSON.List()
        unread = list.unread
        loadFailed = false
        if (unread.isNotEmpty()) SavedJSON.problem("$label: kept ${unread.size} this version can't read")
        list.elements
    } catch (e: Throwable) {
        // An Error too, as an OutOfMemoryError from an oversized file, which would end the process at launch.
        loadFailed = true
        SavedJSON.problem("$label: couldn't read: $e")
        null
    }

    /** Whether the list is on disk now: not after a failed load, which holds every save back, or a failed write. */
    fun save(elements: List<Element>): Boolean {
        if (loadFailed) return false
        return try {
            SavedJSON.write(SavedJSON.encode(serializer, elements, unread), file)
            true
        } catch (e: Exception) {
            SavedJSON.problem("$label: couldn't save: $e")
            false
        }
    }
}

/**
 * Ovenlight's saved lists. A missing file is an empty list; a file that is there but can't be
 * read or decoded throws, and must never be taken for an empty one: the next save would write
 * that over it.
 */
object SavedJSON {
    private val log: Logger = Logger.getLogger("com.snowyghost.ovenlight.storage")

    /**
     * A problem with a saved list, in debug builds only: Android hands java.util.logging to the
     * system log, and a decoding error quotes the file it couldn't read, names and keys included.
     */
    fun problem(line: String) {
        if (BuildConfig.DEBUG) log.severe(line)
    }

    /** A saved list as read. */
    class List<Element>(
        val elements: kotlin.collections.List<Element> = emptyList(),
        /**
         * Entries this version can't read (another build wrote them), as they were. A save writes
         * them back, and while there are any, nothing that deletes what the list doesn't name may
         * run: it would delete what they name.
         */
        val unread: kotlin.collections.List<JsonElement> = emptyList(),
    )

    fun <Element> read(element: DeserializationStrategy<Element>, file: File): List<Element>? {
        val text = read(file) ?: return null
        val raw = ovenlightJSON.parseToJsonElement(text)
        val decoded = EachDecoded.decode(raw, element)
        if (decoded.skipped.isEmpty()) return List(decoded.elements)
        val entries = raw as JsonArray
        // One that can't be written back, as -1e999 read as infinity, would fail every save.
        val unread = decoded.skipped.filter(entries.indices::contains).map(entries::get)
        return List(decoded.elements, unread.filter { runCatching { ovenlightJSON.encodeToString(JsonElement.serializer(), it) }.isSuccess })
    }

    /** [elements], then the [unread] entries as they were read. */
    fun <Element> encode(element: SerializationStrategy<Element>, elements: kotlin.collections.List<Element>, unread: kotlin.collections.List<JsonElement>): String {
        val written = elements.map { ovenlightJSON.encodeToJsonElement(element, it) }
        return ovenlightJSON.encodeToString(JsonArray.serializer(), JsonArray(written + unread))
    }

    /** The file's text, or null when there is no file. Any other failure throws. */
    fun read(file: File): String? = try {
        strictUTF8(Files.readAllBytes(file.toPath()))
    } catch (_: NoSuchFileException) {
        null
    }

    /**
     * Replaces the file in one step, so a reader sees the old list or the new one, never part of
     * one. The new one is on the disk before the move, so a power loss can't leave it empty.
     */
    fun write(text: String, file: File) = CopyStore.write(file, text.toByteArray())
}

/**
 * A JSON array decoded one element at a time: an entry this version can't read is skipped rather
 * than costing the rest. Anything but an array still fails.
 */
class EachDecoded<Element>(
    val elements: List<Element> = emptyList(),
    /** The positions of the entries skipped. */
    val skipped: List<Int> = emptyList(),
) {
    companion object {
        fun <Element> decode(json: JsonElement, element: DeserializationStrategy<Element>): EachDecoded<Element> {
            val array = json as? JsonArray ?: throw SerializationException("not an array")
            val elements = mutableListOf<Element>()
            val skipped = mutableListOf<Int>()
            array.forEachIndexed { index, entry ->
                try {
                    elements += ovenlightJSON.decodeFromJsonElement(element, entry)
                } catch (_: Exception) {
                    skipped += index
                }
            }
            return EachDecoded(elements, skipped)
        }
    }
}

/**
 * JSON as Ovenlight reads it: unknown keys ignored, and a null or missing optional taken as its
 * default, as iOS's `decodeIfPresent` does.
 */
internal val ovenlightJSON = Json {
    ignoreUnknownKeys = true
    coerceInputValues = true
}

/**
 * The deepest JSON from outside the app may nest. No Ovenlight format or web manifest comes
 * close, and kotlinx parses arrays, and walks a parsed tree, by recursion: on a 1 MB thread a
 * tree a thousand deep overflows the stack, and a StackOverflowError gets past every
 * `catch (_: Exception)`.
 */
internal const val MAX_JSON_DEPTH = 64

/**
 * Decodes JSON from outside the app (a computer, a relay, a push or a page) with [ovenlightJSON].
 * Nested deeper than [maxDepth] it is malformed, and throws a [SerializationException].
 */
internal fun <T> decodeJSON(decoder: DeserializationStrategy<T>, text: String, maxDepth: Int = MAX_JSON_DEPTH): T {
    var depth = 0
    var inString = false
    var escaped = false
    for (c in text) {
        when {
            escaped -> escaped = false
            inString && c == '\\' -> escaped = true
            c == '"' -> inString = !inString
            inString -> {}
            c == '[' || c == '{' -> if (++depth > maxDepth) throw SerializationException("nested deeper than $maxDepth")
            c == ']' || c == '}' -> depth--
        }
    }
    return ovenlightJSON.decodeFromString(decoder, text)
}

/** [decodeJSON] of bytes, which must be UTF-8 ([strictUTF8]). */
internal fun <T> decodeJSON(decoder: DeserializationStrategy<T>, data: ByteArray): T = decodeJSON(decoder, strictUTF8(data))

/** [decodeJSON] to a tree. */
internal fun parseJSON(text: String): JsonElement = decodeJSON(JsonElement.serializer(), text)

/** [decodeJSON] of bytes to a tree. */
internal fun parseJSON(data: ByteArray, maxDepth: Int = MAX_JSON_DEPTH): JsonElement = decodeJSON(JsonElement.serializer(), strictUTF8(data), maxDepth)

/**
 * Whether each number in a parsed tree is spelled as JSON spells one and is finite as a double.
 * kotlinx keeps a number's text as it came, so this refuses one that isn't (-1e999, NaN), which
 * the iPhone's JSON reader takes as infinity or refuses.
 */
internal fun JsonElement.numbersFitDoubles(): Boolean = when (this) {
    is JsonObject -> values.all { it.numbersFitDoubles() }
    is JsonArray -> all { it.numbersFitDoubles() }
    is JsonNull -> true
    is JsonPrimitive -> isString || content == "true" || content == "false" || (jsonNumber.matches(content) && content.toDouble().isFinite())
}

private val jsonNumber = Regex("""-?(0|[1-9][0-9]*)(\.[0-9]+)?([eE][+-]?[0-9]+)?""")

/**
 * A date as iOS saves one: seconds since 2001-01-01 UTC, as a double. A double carries today's
 * dates to the microsecond exactly, so dates are read to the microsecond and [savedNow] is one.
 */
object SavedDate : KSerializer<Instant> {
    private val reference: Instant = Instant.parse("2001-01-01T00:00:00Z")

    /** iOS's `Date.distantPast`, for a membership saved without its date. */
    val distantPast: Instant = reference.minusSeconds(63_114_076_800)

    override val descriptor = PrimitiveSerialDescriptor("com.snowyghost.ovenlight.SavedDate", PrimitiveKind.DOUBLE)

    fun encode(instant: Instant): Double = ChronoUnit.MICROS.between(reference, instant) / 1_000_000.0

    fun decode(json: JsonElement): Instant? =
        (json as? JsonPrimitive)?.takeIf { !it.isString }?.doubleOrNull?.let { reference.plus((it * 1_000_000).roundToLong(), ChronoUnit.MICROS) }

    override fun serialize(encoder: Encoder, value: Instant) = encoder.encodeDouble(encode(value))

    override fun deserialize(decoder: Decoder): Instant =
        reference.plus((decoder.decodeDouble() * 1_000_000).roundToLong(), ChronoUnit.MICROS)
}

/** Now, to the microsecond a saved date keeps. */
internal fun savedNow(): Instant = Instant.now().truncatedTo(ChronoUnit.MICROS)

/** A string field, or null when it's missing, null or another type. */
internal fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

/** A string field that must be there: missing, null or another type fails, as iOS's `decode` does. */
internal fun JsonObject.requiredString(key: String): String = string(key) ?: throw SerializationException(key)

/** A boolean field, or null when it's missing, null or another type. */
internal fun JsonObject.boolean(key: String): Boolean? =
    (this[key] as? JsonPrimitive)?.takeIf { !it.isString && it !is JsonNull }?.booleanOrNull

/** What to clean up when access ends. Pure, so the rules are tested apart from the web view. */
object GuestCleanup {
    /** Memberships with no app left and no invite waiting: their node leaves. */
    fun orphans(memberships: List<Membership>, apps: List<WebApp>): List<String> =
        memberships.filter { m -> m.pendingClaims.isEmpty() && apps.none { it.membershipID == m.id } }.map { it.id }

    /**
     * The apps to take away after a membership's probe: those whose connector answered "not
     * invited". Hosts still being claimed are left alone; before the claim every guest is "not
     * invited".
     */
    fun revokedApps(membership: Membership, apps: List<WebApp>, notInvited: Set<String>): List<WebApp> {
        val claiming = membership.pendingClaims.map { Discovery.normalizedHost(it.invite.host) }.toSet()
        return apps.filter {
            val host = Discovery.normalizedHost(it.host)
            it.membershipID == membership.id && host in notInvited && host !in claiming
        }
    }
}
