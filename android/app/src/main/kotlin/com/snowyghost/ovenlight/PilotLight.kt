package com.snowyghost.ovenlight

import android.app.Activity
import android.content.Context
import android.content.Intent
import androidx.core.net.toUri
import java.security.SecureRandom
import java.time.Duration
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.Period
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.Base64
import java.util.Locale
import kotlin.coroutines.coroutineContext
import kotlin.time.Duration.Companion.seconds
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

/**
 * A connector's Pilot Light, as `GET /v1/pilot-light` answers (connector/pilot.go): whether it
 * sends, and what each app missed. [proof]: the purchase it holds, where the connector shows
 * it, which this phone hands to the owner's computers that have none, whatever store sold it.
 */
data class PilotLightStatus(
    val active: Boolean = false,
    /** The relay turned the purchase there down, the last time it was asked. */
    val refused: Boolean = false,
    /** Why, while [refused]: none for an ended subscription, or a code this version doesn't know, which reads as one. */
    val refusedFor: RefusedFor? = null,
    val proof: String? = null,
    val apps: List<AppCounts> = emptyList(),
    /** When the purchase stops counting, as the relay last told the connector: none before its first answer. */
    val expires: Instant? = null,
    /** The computer's Offline Alert: none for a computer remembered from an earlier launch, which hasn't answered in this one. */
    val sleepAlert: SleepAlert? = null,
    /** The computer's name, as its Offline Alert names it. */
    val computer: String? = null,
    /** When the relay last took a check-in that watches the computer for the Offline Alert: none while it isn't watching, as `ovenlight status` says. */
    val checkedIn: Instant? = null,
    /** Whether another purchase's watch covers the computer instead, as `ovenlight status` says. */
    val watchedElsewhere: Boolean = false,
    /** How many of the owner's phones the Offline Alert can't reach, past the relay's line, as of the last check-in. */
    val sleepPhoneLimit: Int = 0,
    /** Until when the mailbox holds copies back, and the relay's code for why: none while it doesn't. */
    val mailboxHeldUntil: Instant? = null,
    val mailboxHeldFor: String? = null,
    /** When it answered, which an answer with no expiry lapses from: stamped as it arrives. */
    val answered: Instant? = null,
    /**
     * For a computer remembered from an earlier launch, which keeps no proof: the hex SHA-256 of
     * the proof it held ([PilotLightStore.sum]), which tells a held purchase of this account.
     */
    val purchase: String? = null,
) {
    /** Whether the relay is watching the computer for the Offline Alert, through this purchase or another. */
    val watched: Boolean get() = checkedIn != null || watchedElsewhere

    /**
     * The relay's codes for refusing a purchase that hasn't ended: the computers it already covers
     * are as many as one subscription takes, or support closed it to the ones it names.
     */
    enum class RefusedFor(val code: String) { TooManyConnectors("too_many_connectors"), Closed("closed") }

    /** What one published app missed for want of Pilot Light, over 7 days. */
    @Serializable
    data class AppCounts(
        val slug: String,
        /** Notifications the relay refused. */
        val refused: Int = 0,
        /** Notifications the relay held back, past the computer’s phone line. */
        val phoneLimit: Int = 0,
        /** Claims that waited for the computer. */
        val waits: List<Wait> = emptyList(),
        /** Openings with no copy, or an old one, for people the app keeps copies for. */
        val missing: Int = 0,
        val old: Int = 0,
        /** Openings that found no copy because the app keeps none for that person. */
        val copiesOff: Int = 0,
        /** The mailbox skips the app: its copies pass 64 MiB or would fill the mailbox past its 155,000 files. */
        val tooLarge: Boolean = false,
    ) {
        @Serializable
        data class Wait(val name: String, val seconds: Int) {
            companion object {
                /** The longest wait the connector counts (`maxWait`, connector/pilot_counts.go): a longer one reads as it, as on the iPhone. */
                const val MAX_SECONDS = 8 * 24 * 60 * 60

                val decoder = ObjectDecoder("PilotLightWait") { fields ->
                    Wait(fields.requiredString("name"), fields.requiredInt("seconds").coerceIn(0L, MAX_SECONDS.toLong()).toInt())
                }
            }
        }

        /** Whether Pilot Light would have helped: what the card and the screen speak of. */
        val missed: Boolean get() = refused > 0 || waits.isNotEmpty() || missing > 0

        companion object {
            /** The most a count reads as, with one below none as none: a ceiling for showing, so a sum can't wrap. */
            const val MAX_COUNT = 1_000_000L
        }
    }

    companion object {
        /** Each field read on its own, and each app and wait too, so one this version can't read is left out, as iOS's EachDecoded does. */
        fun decode(data: ByteArray): PilotLightStatus = decode(parseJSON(data))

        fun decode(json: JsonElement): PilotLightStatus {
            val fields = json.jsonObject
            fun flag(key: String) = (fields[key] as? JsonPrimitive)?.content == "true"
            fun bool(key: String) = (fields[key] as? JsonPrimitive)?.takeIf { !it.isString }?.booleanOrNull
            val apps = runCatching { EachDecoded.decode(fields.getValue("apps"), AppEntry).elements }.getOrDefault(emptyList())
            return PilotLightStatus(
                flag("active"), flag("refused"), fields.string("refusedFor")?.let { code -> RefusedFor.entries.find { it.code == code } },
                fields.string("proof")?.takeIf { it.isNotEmpty() }, apps,
                expires = runCatching { fields.date("expires") }.getOrNull(),
                sleepAlert = bool("alerts")?.let { on ->
                    SleepAlert(
                        on, byDefault = bool("alertsDefault") ?: false, quiet = QuietHours.decode(fields["quiet"]),
                        // Within a day either way, in minutes: another can't be a zone, and the zone label prints it.
                        utcOffset = runCatching { fields.int("utcOffset")?.takeIf { it in -1440..1440 }?.toInt() }.getOrNull(),
                    )
                },
                computer = fields.string("computer")?.takeIf { it.isNotBlank() },
                checkedIn = runCatching { fields.date("checkedIn") }.getOrNull(),
                watchedElsewhere = bool("sleepWatchedElsewhere") ?: false,
                sleepPhoneLimit = runCatching { fields.int("sleepPhoneLimit")?.coerceIn(0L, AppCounts.MAX_COUNT)?.toInt() }.getOrNull() ?: 0,
                mailboxHeldUntil = runCatching { fields.date("mailboxHeldUntil") }.getOrNull(),
                mailboxHeldFor = fields.string("mailboxHeldFor"),
            )
        }

        /** An app's counts, with its waits read one by one. */
        private val AppEntry = ObjectDecoder("PilotLightAppCounts") { fields ->
            fun count(key: String) = runCatching { fields.int(key)?.coerceIn(0L, AppCounts.MAX_COUNT)?.toInt() }.getOrNull() ?: 0
            AppCounts(
                slug = fields.string("slug") ?: throw kotlinx.serialization.SerializationException("slug"),
                refused = count("refused"),
                phoneLimit = count("phoneLimit"),
                waits = fields["waits"]?.let { runCatching { EachDecoded.decode(it, AppCounts.Wait.decoder).elements }.getOrNull() }.orEmpty(),
                missing = count("missing"),
                old = count("old"),
                copiesOff = count("copiesOff"),
                tooLarge = (fields["tooLarge"] as? JsonPrimitive)?.content == "true",
            )
        }
    }
}

/**
 * A computer's Offline Alert, as `GET /v1/pilot-light` shows it: [on] now, and [byDefault] when
 * the owner never set it, so it follows the battery rule (off on a laptop that sleeps with its
 * lid). [quiet]: the daily window it never sounds in, in the computer's own time, whose offset
 * from UTC is [utcOffset] minutes. Named before its rename, it's `sleep` on the wire (a
 * registration's field, and the connector's `sleep…` fields) and `SleepAlert` or `sleepAlert` in
 * identifiers.
 */
data class SleepAlert(
    val on: Boolean,
    val byDefault: Boolean = false,
    val quiet: QuietHours? = null,
    val utcOffset: Int? = null,
)

/** Quiet hours: one daily window, which may cross midnight. */
data class QuietHours(val from: LocalTime, val to: LocalTime) {
    /** Why the connector would refuse the window, which then isn't sent. */
    val problem: String? get() {
        val minutes = Math.floorMod(Duration.between(from, to).toMinutes(), 24 * 60L)
        return when {
            minutes == 0L -> PilotLightCopy.QUIET_SAME_TIME
            minutes > 23 * 60 -> PilotLightCopy.QUIET_TOO_LONG
            else -> null
        }
    }

    val json: JsonObject get() = JsonObject(mapOf("from" to JsonPrimitive(wire(from)), "to" to JsonPrimitive(wire(to))))

    companion object {
        /** What the switch turns on: a night's sleep. */
        val NIGHT = QuietHours(LocalTime.of(23, 0), LocalTime.of(7, 0))

        /** `{"from": "23:00", "to": "07:00"}`, or null for anything else, a window of no length included. */
        fun decode(json: JsonElement?): QuietHours? {
            val fields = json as? JsonObject ?: return null
            val from = fields.string("from")?.let(::time) ?: return null
            val to = fields.string("to")?.let(::time) ?: return null
            return QuietHours(from, to).takeIf { from != to }
        }

        private fun time(text: String): LocalTime? =
            Regex("([01][0-9]|2[0-3]):([0-5][0-9])").matchEntire(text)?.let { LocalTime.of(it.groupValues[1].toInt(), it.groupValues[2].toInt()) }

        private fun wire(time: LocalTime) = String.format(Locale.ROOT, "%02d:%02d", time.hour, time.minute)
    }
}

/** Why an Offline Alert change didn't take: the connector's words, or no answer. */
sealed interface AlertProblem {
    data class Refused(val message: String) : AlertProblem
    data object Unanswered : AlertProblem
}

/**
 * A change to a computer's Offline Alert, which `PUT /v1/pilot-light/alerts` takes: what differs
 * between [from], its last answer, and [to], the settings wanted. The rest stays as it is there.
 */
data class SleepAlertChange(val from: SleepAlert, val to: SleepAlert) {
    /** The request's body: only what differs, or null when nothing does, or the window is one the connector refuses. */
    val body: JsonObject? get() {
        val fields = buildMap {
            // The sheet pins the switch and never resets it, so a default [to] (an edit made before another phone pinned it) leaves it alone.
            if (!to.byDefault && (to.on != from.on || from.byDefault)) put("on", JsonPrimitive(to.on))
            if (to.quiet != from.quiet && to.quiet?.problem == null) put("quiet", to.quiet?.json ?: JsonNull)
        }
        return if (fields.isEmpty()) null else JsonObject(fields)
    }
}

/** One of the owner's computers, for Pilot Light. */
sealed interface PilotLightComputer {
    data class Status(val status: PilotLightStatus) : PilotLightComputer

    /**
     * Its connector predates Pilot Light: every released connector before it answers 404
     * `not_found`. [updatesItself]: its version is one that usually updates itself
     * ([Companion.updatesItself]), else the latest has to be installed there.
     */
    data class TooOld(val updatesItself: Boolean) : PilotLightComputer {
        companion object {
            /**
             * Whether a connector of [version], its `Ovenlight-Connector-Version`, usually updates
             * itself: a plain release number from 1.1.0 on, as connector/update.go's `semver`
             * reads one. Below it, a pre-release, a build from source or no version never does.
             */
            fun updatesItself(version: String?): Boolean {
                val parts = version?.split('.')?.takeIf { it.size == 3 } ?: return false
                val numbers = parts.map { part -> part.toIntOrNull()?.takeIf { it >= 0 && it.toString() == part } ?: return false }
                return numbers[0] > 1 || numbers[0] == 1 && numbers[1] >= 1
            }
        }
    }
}

/** How a computer answered `GET` or `PUT /v1/pilot-light`. */
sealed interface PilotLightAnswer {
    data class Status(val status: PilotLightStatus) : PilotLightAnswer

    /** As [PilotLightComputer.TooOld] says. */
    data class TooOld(val updatesItself: Boolean) : PilotLightAnswer

    /** The computer answered with an error, or a reply this version can't read: [message] says so, as the app shows a connector's words. */
    data class Refused(val message: String) : PilotLightAnswer

    /** Not reached. */
    data object Failed : PilotLightAnswer
}

/** The owner's computers, as Pilot Light reaches them: behind a seam the JVM tests fake (AppModel's goes through OwnerSharing). */
interface PilotLightComputers {
    /** The online hosts that may run one of the owner's connectors, with the owner connected: null while they aren't. */
    suspend fun hosts(apps: List<WebApp>): List<String>?

    /** The admin host of the computer Sharing's listing names [host] for: null while none does. */
    fun admin(host: String): String? = host

    /** `GET /v1/pilot-light`, or `PUT` with [proof]. */
    suspend fun pilotLight(host: String, proof: String? = null): PilotLightAnswer

    /** `PUT /v1/pilot-light/alerts`, which answers as `GET` does. */
    suspend fun alerts(host: String, change: SleepAlertChange): PilotLightAnswer

    /** Every host of the owner's computers the tailnet lists now, asleep ones too, or null while that isn't known. */
    fun owned(): Set<String>? = null

    /** The owner's hosts online now, which a purchase is handed to: none while the owner isn't connected. */
    fun online(): Set<String>
}

/**
 * The app's seam: each online host tagged as a connector's app node, or of an app found on the
 * owner's computers, read straight over the owner's node, with no listing ahead of it.
 */
class OwnerComputers(private val nodes: NodeManager, private val sharing: OwnerSharing) : PilotLightComputers {
    override suspend fun hosts(apps: List<WebApp>): List<String>? {
        if (!nodes.ownerIsConnected) return null
        val online = nodes.ownersOnlineHosts
        val candidates = OwnerSharing.candidateHosts(apps, nodes.owner.discovered.value, online, Discovery.taggedHosts(nodes.owner.status.value))
        // A computer whose admin host is asleep answers on its other app nodes.
        return candidates.map { host -> admin(host)?.takeIf { it in online } ?: host }.distinct()
    }

    override fun admin(host: String) = sharing.machines.value.firstOrNull { host in it.hosts }?.adminHost
    override suspend fun pilotLight(host: String, proof: String?) = sharing.client(host)?.pilotLight(proof) ?: PilotLightAnswer.Failed
    override suspend fun alerts(host: String, change: SleepAlertChange) = sharing.client(host)?.pilotLightAlerts(change) ?: PilotLightAnswer.Failed

    // An empty list says only that the tailnet status isn't in yet.
    override fun owned() = nodes.ownersHosts.takeIf { nodes.ownerIsConnected && it.isNotEmpty() }

    override fun online() = if (nodes.ownerIsConnected) nodes.ownersOnlineHosts else emptySet()
}

/** A plan Google Play offers for Pilot Light, as its ProductDetails say: nothing about it is written here. */
data class PilotLightPlan(
    /** `yearly` or `monthly`, the base plan's ID in Play Console. */
    val basePlan: String,
    /** What each period costs, as Play formats it. */
    val price: String,
    /** The period it renews by, as ISO 8601 (`P1Y`, `P1M`). */
    val period: String,
    /** The free trial's length, as ISO 8601, when this account can have one. */
    val trial: String?,
    /** Play's token for the offer bought: the trial's when there is one, else the base plan's. */
    val offerToken: String,
)

/** Pilot Light's plans from Play's offers for it, one for each base plan. */
object PilotLightPlans {
    data class Phase(val price: String, val micros: Long, val period: String)

    /** One of Play's offers: a base plan's own ([id] null), or one such as `free-month` this account can have. */
    data class Offer(val basePlan: String, val id: String?, val token: String, val phases: List<Phase>)

    /**
     * Monthly first, then yearly, then any other. A base plan with an offer this account can
     * have shows that offer, whose free phase is the trial; its last phase is what it renews at.
     */
    fun from(offers: List<Offer>): List<PilotLightPlan> = offers.groupBy { it.basePlan }.mapNotNull { (basePlan, all) ->
        val offer = all.firstOrNull { it.id != null && it.phases.any { phase -> phase.micros == 0L } } ?: all.firstOrNull { it.id == null } ?: return@mapNotNull null
        val renews = offer.phases.lastOrNull() ?: return@mapNotNull null
        PilotLightPlan(basePlan, renews.price, renews.period, offer.phases.firstOrNull { it.micros == 0L }?.period, offer.token)
    }.sortedBy { listOf("monthly", "yearly").indexOf(it.basePlan).let { index -> if (index < 0) 2 else index } }

    /** What Play's [offers] come to: with no plan this account can have, Pilot Light isn't sold here. */
    fun answer(offers: List<Offer>): PlayPlans =
        from(offers).takeIf { it.isNotEmpty() }?.let(PlayPlans::Found) ?: PlayPlans.Failed(BillingProblem.NotSold)
}

/** What covers the owner, as the Pilot Light screen shows it. */
enum class Coverage {
    /** The screen offers Manage subscription, Play's page for it. */
    Own,

    /** The screen shows Pilot Light on, with no offer and no Manage: the store it was bought from manages it. */
    Elsewhere,

    /** The screen offers the subscription. */
    None,
}

/** A subscription as Play's purchases say it. */
data class PlayPurchase(
    val token: String,
    val products: List<String>,
    val state: State,
    val acknowledged: Boolean,
    val autoRenewing: Boolean,
    /** Play's order ID, which a refund request carries: null for a pending purchase. Held in memory only, never saved, handed to a computer or logged. */
    val order: String? = null,
    /** When Play says it was bought, in milliseconds: what tells the free month this phone bought from another purchase ([PilotLightReminder.Record]). */
    val time: Long? = null,
) {
    /** [OnHold]: Play suspended it for a payment it couldn't take (account hold) or a pause, which the relay doesn't count. */
    enum class State { Purchased, Pending, OnHold, Other }
}

/** What Play said about a purchase it was asked for, or found on its own. */
sealed interface PurchaseUpdate {
    data class Purchases(val purchases: List<PlayPurchase>) : PurchaseUpdate

    data object Canceled : PurchaseUpdate

    /** This Play account has it already: a restore finds it. */
    data object Owned : PurchaseUpdate

    data class Failed(val problem: BillingProblem) : PurchaseUpdate
}

/** Why Play couldn't, in the words the purchase screen shows. */
enum class BillingProblem(val message: String) {
    Unavailable("Google Play can’t take payments on your phone right now."),
    /** Play answered with no product or no plan this account can have. */
    NotSold(PilotLightCopy.NOT_SOLD),
    Offline("Couldn’t reach Google Play. Check your connection and try again."),
    Failed("Google Play couldn’t finish the purchase. Try again in a moment."),
}

/** Play's plans for Pilot Light, or why it couldn't give them. */
sealed interface PlayPlans {
    data class Found(val plans: List<PilotLightPlan>) : PlayPlans

    data class Failed(val problem: BillingProblem) : PlayPlans
}

/** The subscriptions this Play account has, or why Play couldn't say. */
sealed interface PlayPurchases {
    data class Found(val purchases: List<PlayPurchase>) : PlayPurchases

    data class Failed(val problem: BillingProblem) : PlayPurchases
}

/**
 * Google Play's billing, behind a seam the JVM tests fake (PlayBilling is the phone's). Made only
 * for an owner's phone or one that bought (see [PilotLightStore.cameToFront]), and connected on first use.
 */
interface Billing {
    /** The plans for Pilot Light, monthly first. */
    suspend fun plans(): PlayPlans

    /** The subscriptions this Play account has, or why Play couldn't say. */
    suspend fun purchases(): PlayPurchases

    /** Shows Play's purchase sheet over [activity]: null once it shows, and what it buys comes as a [PurchaseUpdate]. */
    fun buy(plan: PilotLightPlan, activity: Activity?): BillingProblem?

    /** Tells Play the purchase was taken, which it refunds after 3 days without. */
    suspend fun acknowledge(token: String): Boolean
}

/**
 * The owner's Pilot Light, bought with Google Play: the phone that buys hands `play:<token>`
 * to each of the owner's computers (`PUT /v1/pilot-light`), whose connector shows it to the
 * relay with every request, as the iPhone hands an `apple:` proof. A computer without one gets
 * whatever proof another computer has, whatever store sold it. Main thread only; [scope] runs
 * on it.
 */
class PilotLightStore(
    private val preferences: KeyValueStore,
    private val computers: PilotLightComputers,
    /** Makes the billing client, handing it where Play's purchases go: only when it's first needed. */
    private val makeBilling: (updated: (PurchaseUpdate) -> Unit) -> Billing,
    private val scope: CoroutineScope,
    /** Sends the test notification for a purchase unless it went already (see [PilotLightTest.sendIfDue]), [on] when some computer has taken a purchase by then: false while it's owed, with no address yet, say. */
    private val sendTest: suspend (proof: String, on: Boolean) -> Boolean = { _, _ -> true },
    /** Deletes the key only the test is sealed to ([PushKeys.SELF_HOST]), once this phone holds no purchase. */
    private val forgetTestKey: suspend () -> Unit = {},
    /** Android shows Ovenlight's notifications: on Android 13 and later only once the person allowed them. */
    private val notificationsAllowed: () -> Boolean = { true },
    /**
     * A purchase this phone handed on turned a computer's Pilot Light on, or the sheet turned its
     * Offline Alert on: this phone registers again, so the connectors that now have something to
     * send say so, and push starts.
     */
    private val turnedOn: () -> Unit = {},
    /** Opens Play's page for the subscription (see [openManage]). */
    private val openManage: () -> Unit = {},
    /** Has [settle] run in the background once there's a network, with Ovenlight closed too. */
    private val settleLater: () -> Unit = {},
    private val now: () -> Long = System::currentTimeMillis,
    /** The time of day, for a remembered computer's expiry and how long a purchase sheet is waited on ([buying]), which a reboot doesn't restart. */
    private val clock: () -> Instant = Instant::now,
    private val log: (String) -> Unit = {},
    /** Request a refund: the relay's answer (see [PilotLightRefund.post]). */
    private val requestRefund: suspend (proof: String, order: String) -> String? = { _, _ -> null },
    /**
     * This phone is signed in to the owner's own computers, so each return asks Play (see
     * [cameToFront]). A guest's phone never is: guests never pay.
     */
    private val signedIn: () -> Boolean = { false },
    /** Has the free month's reminder [slot] ([PilotLightReminder.DAYS_BEFORE]) come at [at], with Ovenlight closed too: nothing changes for one already waiting for that time. */
    private val remindAt: (slot: Int, at: Instant) -> Unit = { _, _ -> },
    /** Takes back both of the free month's reminders. */
    private val remindNone: () -> Unit = {},
    /** Shows the free month's reminder where Pilot Light's notifications show, if they do. */
    private val postReminder: (title: String, body: String) -> Unit = { _, _ -> },
    /** Takes back the free month's reminder from the shade, if it's still there. */
    private val takeBackReminder: () -> Unit = {},
    /** The phone's time zone, which the free month's days are counted in. */
    private val zone: () -> ZoneId = ZoneId::systemDefault,
) {
    private var billing: Billing? = null

    /** Whether Billing was made: tests hold it to rule 6. */
    val billingStarted: Boolean get() = billing != null

    private val mutablePlans = MutableStateFlow<List<PilotLightPlan>?>(null)
    val plans: StateFlow<List<PilotLightPlan>?> = mutablePlans

    private val mutablePlansProblem = MutableStateFlow<BillingProblem?>(null)

    /** Why the plans couldn't be read: Play can't take payments on this phone, or can't be reached. */
    val plansProblem: StateFlow<BillingProblem?> = mutablePlansProblem

    private val mutablePurchase = MutableStateFlow<PlayPurchase?>(null)

    /** This phone's Play subscription, as Play last said. */
    val purchase: StateFlow<PlayPurchase?> = mutablePurchase

    private val mutablePending = MutableStateFlow(false)

    /** A purchase waits for its payment (cash, say): nothing is handed over until Play confirms it. */
    val pending: StateFlow<Boolean> = mutablePending

    private val mutableOnHold = MutableStateFlow(false)

    /** This account's held or paused purchases, as the [sum]s of the proofs a computer would show for them: what [coverage] leaves out. */
    private var heldPurchases = emptySet<String>()

    /** This account's subscription is on hold or in a pause, as Play last said: it covers nothing until it's resumed or the payment is fixed in Google Play. */
    val onHold: StateFlow<Boolean> = mutableOnHold

    /** Each computer's last answer, by the host it answered on (see [setComputers]). */
    private var answers = remembered(preferences.getString(ACTIVE_KEY), clock())

    private val mutableComputers = MutableStateFlow(shown(answers))

    /**
     * Each computer Sharing lists, once, by its admin host, as `GET /v1/pilot-light` last
     * answered: what the screen draws. A computer no listing names counts only for coverage, as
     * one remembered from an earlier launch does.
     */
    val computerStates: StateFlow<Map<String, PilotLightComputer>> = mutableComputers

    private val mutableAway = MutableStateFlow<Set<String>>(emptySet())

    /**
     * The computers in [computerStates] that didn't answer at the last look: what they show is
     * from before, and their settings can't change, since the connector holds them.
     */
    val away: StateFlow<Set<String>> = mutableAway

    private val mutableProblem = MutableStateFlow<String?>(null)

    /** Why a purchase couldn't go through, while the screen shows it. */
    val problem: StateFlow<String?> = mutableProblem

    private val mutableRefunding = MutableStateFlow(false)

    /** A refund request is out ([refund]). */
    val refunding: StateFlow<Boolean> = mutableRefunding

    private val mutableRefundSaid = MutableStateFlow<String?>(null)

    /**
     * What the last refund request said ([refund]), while the screen shows it: held here, so it
     * shows when the page comes back, after Back or the lock took it away while the request was out.
     */
    val refundSaid: StateFlow<String?> = mutableRefundSaid

    private val mutableNotificationQuestion = MutableStateFlow<String?>(null)

    /**
     * After a purchase, the purchase whose test notification waits for Android's notification
     * question, which the root asks (as the iPhone asks before its test). Null once answered.
     */
    val notificationQuestion: StateFlow<String?> = mutableNotificationQuestion

    /** A purchase whose test didn't go yet, for want of an address: kept across launches, since push may start only in a later one. */
    private var testOwed: String?
        get() = preferences.getString(TEST_OWED_KEY)
        set(value) = if (value == null) preferences.remove(TEST_OWED_KEY) else preferences.putString(TEST_OWED_KEY, value)

    private val mutableCardDue = MutableStateFlow(!preferences.getBoolean(CARD_KEY))

    /**
     * The launcher's card may show: in one launch only, as the iPhone's tip shows once, and
     * not again once closed. What it says, and whether Pilot Light would have helped at all,
     * is [PilotLightCard.line].
     */
    val cardDue: StateFlow<Boolean> = mutableCardDue

    /** The card showed: it won't at the next launch. */
    fun cardShown() = preferences.putBoolean(CARD_KEY, true)

    fun cardClosed() {
        mutableCardDue.value = false
    }

    /** Each computer's admin host, the proof it took this launch, and when (see [forward]). */
    private val sent = mutableMapOf<String, Pair<String, Long>>()

    /** When a look last read a computer (see [computersAnswered]). */
    internal var lastLook: Long? = null
        private set

    /** When Play was last asked for this account's subscription, so a look asks only every four hours (see [look]). */
    private var lastRestore: Long? = null

    /** When a restore Play answered last began (see [pass]). */
    private var lastFound: Long? = null

    /** The last look found a computer refusing the purchase Play last returned here, and Play answered since it did (see [pass]). */
    private var refusalAsked = false

    /** Play's last answer this launch had no purchase of ours: one in its next is handed at once (see [take]). */
    private var leftOut = false

    /** The token of this phone's Play purchase, saved so it can be handed on without asking Play. */
    private var token: String?
        get() = preferences.getString(TOKEN_KEY)
        set(value) {
            if (value == null) preferences.remove(TOKEN_KEY) else preferences.putString(TOKEN_KEY, value)
        }

    /** Play last said this phone's account has Pilot Light, or a purchase of it waiting for Google Play to confirm it: only then does a launch ask Play. */
    private var holdsOne: Boolean
        get() = preferences.getBoolean(BOUGHT_KEY)
        set(value) = preferences.putBoolean(BOUGHT_KEY, value)

    /**
     * This phone bought Pilot Light on Play, or restored a purchase of it, ever: an answer with
     * none doesn't clear it. Only such a phone asks Play while a computer lacks a purchase (rule
     * 6), so a resubscribe made in the Play Store, with a new token, is found and acknowledged.
     */
    private var boughtHere: Boolean
        get() = preferences.getBoolean(BOUGHT_HERE_KEY)
        set(value) = preferences.putBoolean(BOUGHT_HERE_KEY, value)

    /** This phone ever bought Pilot Light on Play: Manage subscription shows, for one on hold that Play no longer returns too. */
    val boughtOnPlayHere: Boolean get() = boughtHere

    /** This phone's purchase covers and renews, which signing out says ([purchase] holds only one that covers). */
    val renewsHere: Boolean get() = mutablePurchase.value?.autoRenewing == true

    /**
     * Play's purchase sheet was shown and nothing has said how it ended: a purchase it took while
     * Ovenlight's process ended, before its listener ran, is found by the background job or the
     * next return. It ends with the listener's answer, a purchase Play shows, or [BUYING_ENDS]
     * after the sheet showed. An answer from Play with none doesn't end it, since the person may
     * still be paying. Saved as the second the sheet showed.
     */
    private var buying: Boolean
        get() = preferences.getString(BUYING_KEY)?.toLongOrNull()?.takeIf { it in AdminAPI.EPOCH_SECONDS }
            ?.let { clock().isBefore(Instant.ofEpochSecond(it).plus(BUYING_ENDS)) } == true
        set(value) = if (value) preferences.putString(BUYING_KEY, clock().epochSecond.toString()) else preferences.remove(BUYING_KEY)

    /**
     * The free month Play's sheet offered: the second the sheet showed and the base plan, as a
     * [PilotLightReminder.Record]. A purchase made since then and before [BUYING_ENDS] is the one
     * this phone made with the free month, whichever process Play's answer comes to. Kept through
     * a pending purchase, unlike [buying], and gone with a purchase, a canceled sheet or the end of
     * that time. Null for a plan without the free month.
     */
    private var buyingFreeMonth: PilotLightReminder.Record?
        get() = preferences.getString(BUYING_FREE_MONTH_KEY)?.let(PilotLightReminder.Record::decode)
            ?.takeIf { clock().isBefore(Instant.ofEpochMilli(it.bought).plus(BUYING_ENDS)) }
        set(value) = if (value == null) preferences.remove(BUYING_FREE_MONTH_KEY) else preferences.putString(BUYING_FREE_MONTH_KEY, value.encoded)

    /** The token whose acknowledgment is on its way to Play, so a second answer meanwhile doesn't send it again. */
    private var acknowledging: String? = null

    /** The last token Play took the acknowledgment of. */
    private var acknowledged: String?
        get() = preferences.getString(ACKNOWLEDGED_KEY)
        set(value) = if (value == null) preferences.remove(ACKNOWLEDGED_KEY) else preferences.putString(ACKNOWLEDGED_KEY, value)

    /** Play's last answer had no purchase of ours (see [take]). */
    private var heardNone: Boolean
        get() = preferences.getBoolean(HEARD_NONE_KEY)
        set(value) = if (value) preferences.putBoolean(HEARD_NONE_KEY, true) else preferences.remove(HEARD_NONE_KEY)

    /**
     * A purchase this phone made isn't settled: its payment waits, Play didn't take its
     * acknowledgment, or Play's sheet was shown and nothing has said how it ended ([buying]).
     */
    val unsettled: Boolean get() = buying || holdsOne && (token == null || acknowledged != token)

    /**
     * Play's sheet is up in this process, and its listener hasn't answered: it will, a sheet
     * closed with nothing bought included, so the background job doesn't ask Play meanwhile, and
     * a second tap opens no second sheet. Kept in memory only, so it never outlives the sheet: in
     * a later process, the sheet's answer can come only from Play.
     */
    private var sheetUp = false

    /** The free month this phone bought, which its reminders are for ([PilotLightReminder.Record]). */
    private var freeMonth: PilotLightReminder.Record?
        get() = preferences.getString(FREE_MONTH_KEY)?.let(PilotLightReminder.Record::decode)
        set(value) = if (value == null) preferences.remove(FREE_MONTH_KEY) else preferences.putString(FREE_MONTH_KEY, value.encoded)

    init {
        // Over by its own dates, the free month goes as Ovenlight starts, with no answer from Play needed.
        freeMonth?.let { if (freeMonthOver(it)) forgetFreeMonth() }
    }

    /**
     * The background job's turn (see [settleLater]): Play is asked again, for a purchase the
     * person made (rule 6). True once it's settled or gone, else the job goes again later.
     */
    suspend fun settle(): Boolean {
        if (sheetUp) return false
        if (unsettled) restore(asking = false)
        return !unsettled
    }

    /** This phone's own purchase as connectors and the relay take it. */
    val ownProof: String? get() = token?.takeIf { it !in over }?.let { "play:$it" }

    /**
     * What covers the owner now, with this account's subscription held or paused as Play last
     * said, and a computer still holding the one the relay just refunded left out: what every
     * screen reads (see [Companion.coverage]).
     */
    fun coverage(): Coverage = coverage(mutablePurchase.value, mutableComputers.value, clock(), held = heldPurchases + ended.map(::sum))

    /** Pilot Light covers the owner, so it's never offered again: nobody pays twice. */
    val isActive: Boolean get() = coverage() != Coverage.None

    /**
     * A purchase other than this phone's covers the owner, so a refund of this phone's leaves
     * Pilot Light on: [coverage] with this phone's purchase left out, as a refund leaves it out.
     */
    val coveredBesideThisPhone: Boolean get() = coverage(
        null, mutableComputers.value, clock(),
        held = heldPurchases + ended.map(::sum) + listOfNotNull(mutablePurchase.value?.let { sum("play:${it.token}") }),
    ) != Coverage.None

    private fun billing(): Billing = billing ?: makeBilling { update -> scope.launch { updated(update) } }.also {
        billing = it
        log("Pilot Light: Google Play billing started")
    }

    private val mutableLooking = MutableStateFlow(false)

    /** A read this opening of the purchase screen started is out: the screen says it looks for the computer above the plans. */
    val looking: StateFlow<Boolean> = mutableLooking

    /** When the purchase screen last opened, and when the look under way started, with its reads still out. */
    private var openedAt: Long? = null
    private var lookStarted = 0L
    private var reading = 0

    private val mutableLooked = MutableStateFlow(false)

    /**
     * A hand-off of this purchase (none, when Play has none here) has been tried for this owner,
     * after their computers were read, and it ended: what the computers said is all they say for
     * now. Nothing in flight counts, nor the screen opening or closing, so it holds through later
     * looks and every reopening, and goes only with the purchase or the owner.
     */
    val looked: StateFlow<Boolean> = mutableLooked

    /** Counts the owners: Sign Out moves on to the next, so nothing begun for one counts for another. */
    private var owner = 0

    /** The owner a pass last finished reading the computers for (or found it couldn't): null for none yet. */
    private var readFor: Int? = null

    /** The purchase's Play token and the owner a hand-off was last tried for ([looked]). Compared only, never logged or saved. */
    private var tried: Pair<String?, Int>? = null

    private fun lookedChanged() {
        mutableLooked.value = tried == (mutablePurchase.value?.token to owner)
    }

    /**
     * A hand-off begun for [token] and [owner] ended: it counts once the computers were read, if
     * both are still current, so one that ends late never undoes a newer one's.
     */
    private fun handOffEnded(token: String?, owner: Int) {
        if (readFor != this.owner || owner != this.owner || token != mutablePurchase.value?.token) return
        tried = token to owner
        lookedChanged()
    }

    private fun lookingChanged() {
        mutableLooking.value = reading > 0 && openedAt?.let { lookStarted >= it } == true
    }

    /** The purchase screen opened: Play's plans and purchases, and each computer's Pilot Light. */
    suspend fun opened(apps: List<WebApp>) {
        // A restore that finishes while the plans are out is this opening's answer.
        val since = mutableRestoreAnswers.value
        openedAt = now()
        lookingChanged()
        // The computers are read while Play is asked: neither waits for the other.
        val reads = scope.launch { look(apps) }
        val plans = billing().plans()
        mutablePlans.value = (plans as? PlayPlans.Found)?.plans
        mutablePlansProblem.value = (plans as? PlayPlans.Failed)?.problem
        // Play offers no plan here: the card would lead to nothing to buy, so it goes for this
        // launch. One that hasn't shown isn't spent, so a later launch can show it, and one that
        // has stays spent.
        if (plans == PlayPlans.Failed(BillingProblem.NotSold)) mutableCardDue.value = false
        restore(asking = false, since = since)
        reads.join()
    }

    /**
     * While the purchase screen is open, after [opened]'s look: another at each change of
     * [changes] (the owner's node coming up, their computers coming online, their apps found), as
     * the iPhone's screen looks again, and each minute whether Pilot Light is on or off. While on,
     * a refund or a lapse a computer learns of shows. While off, a purchase another phone handed a
     * computer shows, so the owner isn't offered a second. While a row reads not watching yet
     * ([awaitsWatch]), the first comes 15 s on, since a computer checks in within seconds of
     * taking a purchase.
     */
    suspend fun lookAgainWhileOpen(changes: Flow<Any?>, apps: () -> List<WebApp>) = coroutineScope {
        launch {
            combine(mutableComputers, mutablePurchase, changes) { _, _, _ -> awaitsWatch() }.distinctUntilChanged().collectLatest { unwatched ->
                var wait = if (unwatched) WATCH_LOOK_FIRST else LOOK_EVERY
                while (true) {
                    delay(wait)
                    look(apps())
                    wait = LOOK_EVERY
                }
            }
        }
        changes.distinctUntilChanged().drop(1).collectLatest { look(apps()) }
    }

    /** An Offline Alert row reads not watching yet for a computer online to ask: Pilot Light on, the alert on, the relay not watching it, and no refusal, which hides the row. */
    private fun awaitsWatch(): Boolean {
        if (!isActive) return false
        val online = computers.online()
        return mutableComputers.value.any { (host, computer) ->
            host in online && (computer as? PilotLightComputer.Status)?.status?.let { it.sleepAlert?.on == true && !it.watched && !it.refused } == true
        }
    }

    /**
     * Asks Play for this account's subscription, as Restore Purchases does, and hands it on. Only
     * a restore the person started may raise Android's notification question ([asking]): one the
     * app makes on its own sends the test if notifications are already allowed, else leaves it owed.
     * Why Play couldn't say, or null once it did. A restore that arrives while another waits on
     * Play shares its answer (the screen's and the return to the front overlap), so [take] hears
     * each answer once; [since] is how many it had heard when the caller began.
     */
    suspend fun restore(asking: Boolean, since: Int = mutableRestoreAnswers.value): BillingProblem? {
        return restoring.withLock {
            if (mutableRestoreAnswers.value != since) {
                if (asking && restoreProblem == null) testPurchase(asking)
                return@withLock restoreProblem
            }
            val asked = now()
            lastRestore = asked
            val heard = updates
            restoreProblem = when (val purchases = billing().purchases()) {
                is PlayPurchases.Failed -> purchases.problem
                is PlayPurchases.Found -> {
                    lastFound = asked
                    // Play's listener spoke while the question was out: its answer is the newer.
                    if (updates == heard) take(purchases.purchases)
                    // Asked for by the person, what Play found shows at once and the computers hear
                    // after. A turn of the background job waits for them, so it ends with them told.
                    if (asking) scope.launch { forward() } else forward()
                    testPurchase(asking)
                    null
                }
            }
            mutableRestoreAnswers.value++
            restoreProblem
        }
    }

    private val restoring = Mutex()
    private val mutableRestoreAnswers = MutableStateFlow(0)

    /**
     * How many answers Play gave this launch's questions about the account's purchases, one that
     * couldn't say too: until the first, a purchase a computer holds may be this phone's.
     */
    val restoreAnswers: StateFlow<Int> = mutableRestoreAnswers
    /** How many purchase updates Play's listener has brought this launch. */
    private var updates = 0
    private var restoreProblem: BillingProblem? = null

    /**
     * Restore subscription as the person started it: what Play found when nothing else on the
     * screen changes for it, for the visit that asked to show (null when it found one).
     */
    suspend fun restoreStarted(): String? {
        // A connection won't help where Play itself can't take payments, as the screen's own line says.
        restore(asking = true)?.let {
            return when (it) {
                BillingProblem.Unavailable -> PilotLightCopy.RESTORE_UNAVAILABLE
                BillingProblem.Offline -> BillingProblem.Offline.message
                else -> PilotLightCopy.RESTORE_FAILED
            }
        }
        return PilotLightCopy.RESTORE_NONE.takeIf { mutablePurchase.value == null && !mutablePending.value && !mutableOnHold.value }
    }

    /**
     * Request a refund, confirmed, for this account's purchase: once the relay refunded it, or
     * finds it ended, it covers nothing here (see [over]). The line to show: that it's refunded,
     * or why there's nothing to refund, or that the refund needs us ([PilotLightCopy.REFUND_SUPPORT]),
     * or that the request failed. The line is also held in [refundSaid] until [refundShown].
     */
    suspend fun refund(): String? {
        val bought = mutablePurchase.value ?: return null
        val order = bought.order ?: return null
        mutableRefunding.value = true
        try {
            return relaysRefund(bought, order).also { mutableRefundSaid.value = it }
        } finally {
            mutableRefunding.value = false
        }
    }

    private suspend fun relaysRefund(bought: PlayPurchase, order: String): String {
        val said = when (requestRefund("play:${bought.token}", order)) {
            "refunded" -> PilotLightCopy.REFUND_DONE
            "ended" -> PilotLightCopy.REFUND_ENDED
            "trial" -> return PilotLightCopy.REFUND_TRIAL
            "grace" -> return PilotLightCopy.REFUND_GRACE
            "support" -> return PilotLightCopy.REFUND_SUPPORT
            else -> return PilotLightCopy.REFUND_FAILED
        }
        // Play goes on returning a refunded purchase for a while: Play's last answer is taken
        // again without it, so the screen shows the plans now and nothing hands it on.
        over += bought.token
        take(answer)
        return if (said == PilotLightCopy.REFUND_DONE && coverage() != Coverage.None) PilotLightCopy.REFUND_DONE_BESIDE else said
    }

    fun refundShown() {
        mutableRefundSaid.value = null
    }

    /**
     * The tokens the relay said are refunded or ended, which never count again: Play's answers
     * leave them out (see [take]) for the rest of the launch, a resubscribe's refund included.
     * Kept in memory only, never saved: a launch after, with Play still returning one, counts it
     * again, and a second request then hears it ended.
     */
    private val over = mutableSetOf<String>()

    /** The purchases refunds here ended this launch: a computer refusing one is no news to the owner. */
    val ended: Set<String> get() = over.mapTo(mutableSetOf()) { "play:$it" }

    /** Play's last answer, as [take] had it. */
    private var answer = emptyList<PlayPurchase>()

    /**
     * Shows Play's purchase sheet, unless it's up already, and has the background job ask Play
     * once the sheet has answered, or once this process is gone: a payment the sheet took is
     * acknowledged though Ovenlight isn't opened again.
     */
    fun buy(plan: PilotLightPlan, activity: Activity?) {
        if (sheetUp) return
        buying = true
        buyingFreeMonth = PilotLightReminder.Record(clock().epochSecond * 1000, plan.basePlan)
            .takeIf { plan.trial?.let { runCatching { Period.parse(it) }.getOrNull() } == PilotLightReminder.FREE_MONTH }
        val problem = billing().buy(plan, activity)
        sheetUp = problem == null
        if (problem != null) {
            buying = false
            buyingFreeMonth = null
        } else {
            settleLater()
        }
        mutableProblem.value = problem?.message
    }

    fun problemShown() {
        mutableProblem.value = null
    }

    private suspend fun updated(update: PurchaseUpdate) {
        sheetUp = false
        buying = false
        when (update) {
            is PurchaseUpdate.Purchases -> {
                updates++
                take(update.purchases)
                forward()
                testPurchase(asking = true)
            }
            is PurchaseUpdate.Failed -> mutableProblem.value = update.problem.message
            // Play says the account has it, yet shows no purchase of ours that counts: on account
            // hold, say. Play's page for it is where the payment is fixed. A restore Play didn't
            // answer shows why, as the sheet's own problems do.
            PurchaseUpdate.Owned -> when (val problem = restore(asking = true)) {
                null -> if (mutablePurchase.value == null && !mutablePending.value) openManage()
                else -> mutableProblem.value = problem.message
            }
            PurchaseUpdate.Canceled -> buyingFreeMonth = null
        }
    }

    /**
     * [bought] came while the free month's sheet ([buyingFreeMonth]) [sheet] waited: made since the
     * sheet showed, give or take [CLOCK_SLACK], it's the free month, and its reminders' record,
     * which [take] then arms. One from long before the sheet, from another Google account say,
     * one another phone made, or one from before a reinstall has no record here, so it gets no
     * reminder.
     */
    private fun boughtFreeMonth(sheet: PilotLightReminder.Record, bought: PlayPurchase) {
        bought.time?.takeIf { it >= sheet.bought - CLOCK_SLACK.toMillis() }?.let { freeMonth = PilotLightReminder.Record(it, sheet.plan) }
    }

    /**
     * The free month's reminders, as Play's answer [purchases] leaves them. While the purchase this
     * phone made with the free month is there and set to renew, they're armed at whichever of
     * their times is still ahead, with fresh dates: first when it's bought. Nothing Play answers
     * takes them back before the free month is over, since each asks Play when it comes and shows
     * nothing unless the purchase still renews ([remind]): a resubscribe in Google Play after a
     * cancel still gets its reminder with Ovenlight never opened. An answer that shows it not
     * renewing (canceled, refunded or replaced) takes back only a reminder already shown.
     */
    private fun keepReminders(purchases: List<PlayPurchase>) {
        val record = freeMonth ?: return
        if (freeMonthOver(record)) return forgetFreeMonth()
        val ours = purchases.filter { PRODUCT in it.products }
        if (ours.any { it.token !in over && it.state == PlayPurchase.State.Purchased && it.autoRenewing && it.time == record.bought }) {
            // In the phone's time zone now: a later change of zone moves them only when Play's next answer arms them again.
            record.due(zone()).forEachIndexed { slot, at -> if (at.isAfter(clock())) remindAt(slot, at) }
        } else if (ours.isNotEmpty()) {
            takeBackReminder()
        }
    }

    private fun freeMonthOver(record: PilotLightReminder.Record) = !clock().isBefore(record.over(zone()))

    /**
     * The free month this phone bought isn't over, and Play last said its purchase is here and
     * still set to renew, as [remind] asks: only then does How it works tell its subscriber how
     * to avoid a charge and that Ovenlight reminds them.
     */
    val freeMonthRenews: Boolean get() = freeMonth?.let { record ->
        val bought = mutablePurchase.value
        !freeMonthOver(record) && bought?.autoRenewing == true && bought.time == record.bought
    } == true

    /** The free month is over: its record, its reminders and one still shown go. */
    private fun forgetFreeMonth() {
        freeMonth = null
        remindNone()
        takeBackReminder()
    }

    /**
     * A free month reminder is due (see [BackgroundJobs]): Play is asked first, and the reminder
     * shows only while the purchase this phone made with the free month is still here, still set
     * to renew and still in its free month, with its dates and the price Play gives now, and only
     * where notifications are allowed. True once it's done with, shown or not. False while Play
     * can't say, so the job goes again, until the day to cancel by is over.
     */
    suspend fun remind(): Boolean {
        val record = freeMonth ?: return true
        val ends = record.ends(zone()).toLocalDate()
        // Once the day to cancel by is over, the reminder has nothing left to say.
        val late = { !clock().isBefore(ends.atStartOfDay(zone()).toInstant()) }
        if (late()) return true
        if (restore(asking = false) != null) return late()
        // Play's answer has no such purchase, or one that doesn't renew: nothing to remind of.
        val bought = mutablePurchase.value
        if (freeMonth != record || bought?.autoRenewing != true || bought.time != record.bought) return true
        if (!notificationsAllowed()) return true
        val plan = when (val plans = billing().plans()) {
            is PlayPlans.Failed -> return plans.problem == BillingProblem.NotSold || late()
            is PlayPlans.Found -> plans.plans.firstOrNull { it.basePlan == record.plan } ?: return true
        }
        postReminder(PilotLightCopy.reminderTitle(ends), PilotLightCopy.reminderBody(PilotLightCopy.price(plan), ends.minusDays(1)))
        return true
    }

    /**
     * Bought: the test notification, once Android shows notifications, which it asks for first
     * where it must. Once the test went for the purchase, nothing is asked again.
     */
    private suspend fun purchased(proof: String, asking: Boolean) {
        if (preferences.getString(PilotLightTest.SENT_KEY) == proof) return
        if (notificationsAllowed()) return test(proof)
        if (!asking) {
            testOwed = proof
            return
        }
        // Once per purchase, ever: a refusal isn't asked again in a later launch.
        if (preferences.getString(ASKED_KEY) == proof) return
        // Owed too, so a return sends it once notifications are allowed, though the process ends with the question.
        testOwed = proof
        mutableNotificationQuestion.value = proof
    }

    /**
     * Android's notification question was answered: the test goes only if they're allowed. Only
     * an answer counts it as asked, so a question Ovenlight ended before comes again.
     */
    fun notificationsAnswered(allowed: Boolean) {
        val proof = mutableNotificationQuestion.value ?: return
        preferences.putString(ASKED_KEY, proof)
        mutableNotificationQuestion.value = null
        if (allowed) scope.launch { test(proof) }
    }

    /** This phone has a push address now: a test that waited for one goes. */
    suspend fun addressArrived() {
        testOwed?.let { test(it) }
    }

    /** One test at a time, so a second ask for the same purchase waits and finds it sent. */
    private val testing = Mutex()

    /** Only for this phone's own purchase: one owed for a purchase it no longer holds is dropped. */
    private suspend fun test(proof: String) = testing.withLock {
        testOwed = if (proof != ownProof || sendTest(proof, mutableComputers.value.values.any(::isOn))) null else proof
    }

    /**
     * Play's word on the account's subscription. A purchase is saved before anything else, so
     * it can be handed on, then acknowledged once; a pending one hands nothing over. When Play
     * has none twice in a row, or none after the token was acknowledged, the saved token goes: the
     * subscription isn't active, or was bought on another account.
     */
    internal suspend fun take(purchases: List<PlayPurchase>) {
        answer = purchases
        val ours = purchases.filter { PRODUCT in it.products && it.token !in over }
        val bought = ours.firstOrNull { it.state == PlayPurchase.State.Purchased }
        mutablePending.value = bought == null && ours.any { it.state == PlayPurchase.State.Pending }
        // A free month's sheet, in this process or one that ended, waits through a pending purchase
        // for the one it made. Once its time is over, what it saved goes.
        val sheet = buyingFreeMonth
        if (bought != null) sheet?.let { boughtFreeMonth(it, bought) }
        if (bought != null || sheet == null) buyingFreeMonth = null
        // An answer ends the sheet's wait ([buying]) only with a purchase in it: one with none may
        // have been asked before the sheet showed, or while the person was still paying.
        if (bought != null || mutablePending.value) buying = false
        heldPurchases = if (bought != null) emptySet() else ours.filter { it.state == PlayPurchase.State.OnHold }.map { sum("play:${it.token}") }.toSet()
        mutableOnHold.value = heldPurchases.isNotEmpty()
        mutablePurchase.value = bought
        keepReminders(purchases)
        // Gone, it's untried: one back from a hold or a pause under the same token waits for its hand-off ([looked]).
        if (bought == null) tried = null
        lookedChanged()
        // One back from an account hold or a pause keeps its token: a computer that refused it
        // hears of it again now. One Play had at its last answer goes at most hourly (see
        // [forward]), and a restore Play didn't answer changes neither.
        if (bought != null && leftOut) sent.clear()
        leftOut = bought == null
        // A return asks Play while this phone holds one of ours, signed in or not, so a payment
        // that comes through while Ovenlight is closed is found then (see [cameToFront]).
        // An acknowledgment Play didn't take stays owed through one answer with no purchase: Play
        // refunds one not acknowledged in 3 days, and the job that asks again ends once it's taken.
        val owed = bought == null && token.let { it != null && acknowledged != it } && !heardNone
        heardNone = bought == null
        holdsOne = bought != null || mutablePending.value || owed
        if (holdsOne) boughtHere = true
        token = if (owed) token else bought?.token
        when {
            bought == null -> {}
            bought.acknowledged -> acknowledged = bought.token
            acknowledged != bought.token && acknowledging != bought.token -> {
                acknowledging = bought.token
                try {
                    if (billing().acknowledge(bought.token)) acknowledged = bought.token
                } finally {
                    acknowledging = null
                }
            }
        }
        if (unsettled) settleLater()
    }

    /** Bought here or found by a restore: the test, which goes once a purchase. Launched, so nothing that asked Play waits for it. */
    private fun testPurchase(asking: Boolean) {
        if (mutablePurchase.value != null) ownProof?.let { scope.launch { purchased(it, asking) } }
    }

    /**
     * Ovenlight came to the front, at launch too: Play is asked once each return, as Play's own
     * guide says, on a phone signed in to the owner's computers ([signedIn]), and on any phone
     * that holds a purchase, waits on one or had Play's sheet outlive its process. Nothing saved
     * decides it, so a reinstalled buyer's phone, with nothing saved, knows its purchase from the
     * first return. Settings and the sign-out questions then know it with no page open, and a new
     * purchase (a payment that cleared while Ovenlight was closed, a resubscribe in the Play
     * Store, a hold paid) is acknowledged though no computer answers: Play refunds one not
     * acknowledged in 3 days. A guest's phone asks nothing.
     */
    suspend fun cameToFront() {
        val asks = signedIn() || token != null || holdsOne || buying || mutableOnHold.value
        val found = asks && restore(asking = false) == null && mutablePurchase.value != null
        // Play last said this phone has no purchase: the key its test is sealed to goes.
        if (token == null) forgetTestKey()
        // A test the relay couldn't get to this phone goes again, once a return: the purchase
        // Play just found has its test asked for by that restore (see [testPurchase]).
        testOwed?.takeUnless { found && it == ownProof }?.let { test(it) }
    }

    /**
     * Each of the owner's computers' Pilot Light, then what each lacks: the purchase this phone
     * holds, or one another computer holds. While a computer has none the relay takes, a phone
     * that bought on Play here, or one a computer's refused Play purchase shows the owner had, asks
     * Play at most every four hours, in case the purchase changed (a resubscribe in the Play
     * Store, which Play refunds unless it's acknowledged within 3 days, or a payment that came
     * through, say). The computers are asked all at once, and each answer shows as it comes. A
     * look while one is under way waits for it, so each computer has one read out at a time, and
     * is read once it ends, since that one chose its computers when it began.
     */
    suspend fun look(apps: List<WebApp>) {
        val running = pass?.takeIf { it.isActive }
        if (running != null) lookAgain = apps
        val pass = running ?: scope.launch {
            var next: List<WebApp>? = apps
            while (next != null) {
                pass(next)
                next = lookAgain.also { lookAgain = null }
            }
        }.also { pass = it }
        pass.join()
    }

    /** The look under way, which Sign Out stops. */
    private var pass: Job? = null

    /** The apps of a look that came while one was under way, for the one that follows it. */
    private var lookAgain: List<WebApp>? = null

    private suspend fun pass(apps: List<WebApp>) {
        val reader = owner
        val hosts = computers.hosts(apps) ?: run {
            // This phone can't reach the owner's computers, so there's nothing to hand on: the look
            // ended, and the screen says what it waits for.
            if (reader == owner) readFor = reader
            handOffEnded(mutablePurchase.value?.token, reader)
            return
        }
        val asked = alertAnswers.toMap()
        val me = coroutineContext.job
        lookStarted = now()
        reading = hosts.size
        lookingChanged()
        val read = coroutineScope {
            hosts.map { host ->
                async {
                    val answer = try {
                        computers.pilotLight(host)
                    } finally {
                        // A look Sign Out stopped counts no longer: the next one's reads are out.
                        if (pass === me) reading -= 1
                        lookingChanged()
                    }
                    val computer = when (answer) {
                        is PilotLightAnswer.Status -> PilotLightComputer.Status(newer(host, answer.status, asked))
                        is PilotLightAnswer.TooOld -> PilotLightComputer.TooOld(answer.updatesItself)
                        is PilotLightAnswer.Refused, PilotLightAnswer.Failed -> null
                    }
                    if (computer != null) {
                        lastLook = now()
                        setComputers(answers + (host to computer))
                    }
                    host to answer
                }
            }.awaitAll()
        }
        if (reader == owner) readFor = reader
        // One that didn't answer, asleep since before this launch say, stays on if it was when it
        // last answered, unless it's no longer the owner's: so a covered owner isn't offered a
        // second subscription when Pilot Light matters most.
        val owned = computers.owned()
        setComputers(answers.filter { (host, computer) -> host in hosts || isOn(computer) && !lapsed(computer, clock()) && owned?.contains(host) != false })
        val rows = mutableComputers.value.keys.filter { computers.admin(it) != null }.toSet()
        // A computer whose change answered meanwhile is as that answer left it.
        val changed = rows.filter { alertAnswers[it] != asked[it] }.toSet()
        val answered = read.filter { it.second is PilotLightAnswer.Status || it.second is PilotLightAnswer.TooOld }.map { computers.admin(it.first) ?: it.first }.toSet()
        mutableAway.value = (rows - answered - changed) + (mutableAway.value intersect changed)
        forward()
        val hadOne = boughtHere || mutableComputers.value.values.any { computer ->
            (computer as? PilotLightComputer.Status)?.status?.let { it.refused && it.proof?.startsWith("play:") == true } == true
        }
        // A computer refusing the very purchase that covers here, refunded or lapsed say, which
        // Play last called current: Play is asked at once, so an open screen follows it, and
        // once per refusal, so a refusal Play doesn't share isn't asked about at every look. Play
        // answering in the last minute, to the opening's own restore say, is that ask; an ask Play
        // didn't answer is tried again at the next look.
        val ours = mutablePurchase.value?.takeIf { it.state == PlayPurchase.State.Purchased }?.let { "play:${it.token}" }
        val refused = ours != null && mutableComputers.value.values.any { computer ->
            (computer as? PilotLightComputer.Status)?.status?.let { it.refused && it.proof == ours } == true
        }
        fun answered() = lastFound?.let { now() - it < LOOK_EVERY } == true
        val askRefusal = refused && !refusalAsked && !answered()
        if (askRefusal || hadOne && lacking().isNotEmpty() && lastRestore?.let { now() - it < RESTORE_EVERY } != true) restore(asking = false)
        refusalAsked = refused && (refusalAsked || answered())
    }

    /**
     * The owner's computers answered: Pilot Light looks again, at most once a minute after one
     * was read, so a purchase or a renewal reaches each computer, one set up later included.
     */
    suspend fun computersAnswered(apps: List<WebApp>) {
        lastLook?.let { if (now() - it < LOOK_EVERY) return }
        look(apps)
    }

    private val mutableAlertsWanted = MutableStateFlow<Map<String, SleepAlert>>(emptyMap())

    /** Offline Alerts as changed here, by host, ahead of the computer's answer. */
    val alertsWanted: StateFlow<Map<String, SleepAlert>> = mutableAlertsWanted

    private val mutableAlertProblems = MutableStateFlow<Map<String, AlertProblem>>(emptyMap())

    /** The connector's words for the last change it refused, by host, until the next change or its sheet closes. */
    val alertProblems: StateFlow<Map<String, AlertProblem>> = mutableAlertProblems

    /** Each computer's Offline Alert changes go one at a time. */
    private val alertSending = mutableMapOf<String, Mutex>()

    /** A computer's Offline Alert sheet closed: the words for a change it refused go with it. */
    fun alertSheetClosed(host: String) {
        mutableAlertProblems.value -= host
    }

    /** How many changes each computer has answered: an answer to a request sent before the last of them has older settings. */
    private val alertAnswers = mutableMapOf<String, Int>()

    /**
     * Changes a computer's Offline Alert to [wanted], which shows at once. Its changes go one after
     * another, each sending only what differs from its last answer by then. One it
     * refuses puts its last answer back and shows its words, and one it doesn't answer does the
     * same with words of its own, leaving the sheet editable.
     */
    suspend fun changeAlert(host: String, wanted: SleepAlert) {
        mutableAlertsWanted.value += host to wanted
        mutableAlertProblems.value -= host
        alertSending.getOrPut(host) { Mutex() }.withLock {
            val want = mutableAlertsWanted.value[host] ?: return
            val last = (mutableComputers.value[host] as? PilotLightComputer.Status)?.status?.sleepAlert
            val change = last?.let { SleepAlertChange(it, want) }?.takeIf { it.body != null }
            if (change == null) {
                mutableAlertsWanted.value -= host
                return
            }
            val answer = computers.alerts(host, change)
            alertAnswers[host] = (alertAnswers[host] ?: 0) + 1
            // A change made meanwhile goes next, unless the computer refused this one, which takes it along.
            if (answer is PilotLightAnswer.Refused || answer is PilotLightAnswer.TooOld || mutableAlertsWanted.value[host] == want) mutableAlertsWanted.value -= host
            // The owner forgot their computers meanwhile.
            if (host !in mutableComputers.value) return
            when (answer) {
                is PilotLightAnswer.Status -> {
                    mutableAway.value -= host
                    mutableAlertProblems.value -= host
                    setComputers(answers + (host to PilotLightComputer.Status(answer.status)))
                    // The computer now has an alert to send: a phone it has no address for registers again, not at the next return.
                    if (answer.status.sleepAlert?.on == true && !last.on) turnedOn()
                }
                is PilotLightAnswer.Refused -> mutableAlertProblems.value += host to AlertProblem.Refused(answer.message)
                // No answer: its last settings show again, with why, and the sheet stays editable to try again.
                PilotLightAnswer.Failed -> mutableAlertProblems.value += host to AlertProblem.Unanswered
                // A connector without the settings would answer 404, but has no row to change them.
                is PilotLightAnswer.TooOld -> mutableAway.value += host
            }
        }
    }

    /** [status], answered to a request sent before an Offline Alert change's answer, with that answer's newer settings. */
    private fun newer(host: String, status: PilotLightStatus, asked: Map<String, Int>): PilotLightStatus {
        val row = computers.admin(host) ?: host
        if (alertAnswers[row] == asked[row]) return status
        val changed = (mutableComputers.value[row] as? PilotLightComputer.Status)?.status ?: return status
        return status.copy(sleepAlert = changed.sleepAlert)
    }

    /** The computers that take a purchase and have none the relay takes. */
    private fun lacking(): List<String> = mutableComputers.value.filter { (_, computer) ->
        computer is PilotLightComputer.Status && !computer.status.active
    }.keys.toList()

    /**
     * Hands each computer without a purchase the relay takes this phone's own, or, with none
     * here, the one another computer holds, whatever store sold it: at most hourly each, so one
     * the relay turns down isn't sent again and again, while one that counts again under the
     * same proof (a Play subscription back from account hold) reaches the computer that
     * refused it. A computer whose purchase the relay takes keeps it (its connector keeps it
     * too), so two phones with a purchase each don't take turns replacing it.
     */
    internal suspend fun forward() {
        val token = mutablePurchase.value?.token
        val owner = owner
        var turnedOnOne = false
        // Once for every computer turned on, and not lost to a listing that cancels this one
        // meanwhile; and the hand-off counts as tried ([looked]) however it ends, with nothing to
        // send too, unless it was cancelled: a newer listing's hand-off follows it.
        try {
            val proof = ownProof ?: handedOn() ?: return
            for ((host, computer) in mutableComputers.value) {
                val status = (computer as? PilotLightComputer.Status)?.status ?: continue
                // One asleep isn't tried: the hand-off would wait out the session's timeout, again at every look.
                if (host !in computers.online()) continue
                if (status.active || sent[host]?.let { (handed, at) -> handed == proof && now() - at < HAND_AGAIN_EVERY } == true) continue
                val asked = alertAnswers.toMap()
                val answer = computers.pilotLight(host, proof)
                // The owner forgot their computers meanwhile.
                if (host !in mutableComputers.value) continue
                when (answer) {
                    is PilotLightAnswer.Status -> {
                        sent[host] = proof to now()
                        setComputers(answers + (host to PilotLightComputer.Status(newer(host, answer.status, asked))))
                        if (answer.status.active) turnedOnOne = true
                    }
                    is PilotLightAnswer.TooOld -> setComputers(answers + (host to PilotLightComputer.TooOld(answer.updatesItself)))
                    is PilotLightAnswer.Refused, PilotLightAnswer.Failed -> {}
                }
            }
        } finally {
            if (turnedOnOne) turnedOn()
            if (coroutineContext.job.isActive) handOffEnded(token, owner)
        }
    }

    /**
     * Sharing listed the owner's computers: [computerStates] follows its listing, and one read
     * before the listing named it gets the purchase now, not at a later look.
     */
    suspend fun listed() {
        setComputers(answers)
        forward()
    }

    /**
     * Each computer's answers as now known, shown by Sharing's listing (see [computerStates]).
     * Which have Pilot Light on is kept across launches, with the SHA-256 of its purchase
     * ([PilotLightStatus.purchase]) but never the proof, for a computer that doesn't answer in a
     * later one.
     */
    private fun setComputers(answers: Map<String, PilotLightComputer>) {
        this.answers = answers
        mutableComputers.value = shown(answers)
        mutableAway.value = mutableAway.value intersect mutableComputers.value.keys
        val now = clock()
        val on = mutableComputers.value.filterValues(::isOn).toSortedMap().map { (host, computer) ->
            val status = (computer as PilotLightComputer.Status).status
            val purchase = status.proof?.let(::sum) ?: status.purchase
            "$host=${(status.expires ?: status.answered ?: now).epochSecond}" + purchase?.let { "=$it" }.orEmpty()
        }
        if (on.isEmpty()) preferences.remove(ACTIVE_KEY) else preferences.putString(ACTIVE_KEY, on.joinToString(" "))
    }

    /** The owner stopped using their own computers: none of theirs is remembered, and the look under way stops. */
    fun ownerForgotten() {
        pass?.cancel()
        pass = null
        lookAgain = null
        reading = 0
        lookingChanged()
        // What was read and tried counts for the last owner only ([handOffEnded]).
        owner++
        lookedChanged()
        // A sign-in straight after reads at once.
        lastLook = null
        setComputers(emptyMap())
        mutableAway.value = emptySet()
        mutableAlertsWanted.value = emptyMap()
        mutableAlertProblems.value = emptyMap()
        // The free month's reminders stay: Play's subscription and its charge go on after a sign-out.
    }

    /**
     * Each computer the listing names, once, by its admin host, as its newest answer left it.
     * One no listing names, before the first or since its app was unpublished, counts only for
     * coverage, with its proof for the two-subscriptions line, and draws no row.
     */
    private fun shown(answers: Map<String, PilotLightComputer>): Map<String, PilotLightComputer> {
        fun answered(computer: PilotLightComputer?) = (computer as? PilotLightComputer.Status)?.status?.answered ?: Instant.MIN
        val shown = mutableMapOf<String, PilotLightComputer>()
        for ((host, computer) in answers) {
            val admin = computers.admin(host)
            if (admin == null) {
                val status = (computer as? PilotLightComputer.Status)?.status?.takeIf { it.active } ?: continue
                shown[host] = PilotLightComputer.Status(PilotLightStatus(active = true, proof = status.proof, expires = status.expires, answered = status.answered, purchase = status.purchase))
            } else if (shown[admin].let { it == null || answered(computer) > answered(it) || answered(computer) == answered(it) && host == admin }) {
                shown[admin] = computer
            }
        }
        return shown
    }

    /** A purchase one of the owner's computers holds that the relay takes, but for one it just refunded. */
    private fun handedOn(): String? = mutableComputers.value.values.firstNotNullOfOrNull { computer ->
        (computer as? PilotLightComputer.Status)?.status?.takeIf { it.active }?.proof?.takeIf { it !in ended }
    }

    companion object {
        /** The subscription's product ID in Play Console, which can't be changed or reused. */
        const val PRODUCT = "pilotlight"
        const val TOKEN_KEY = "pilotLight.playToken"
        const val BOUGHT_KEY = "pilotLight.playBought"
        const val ACKNOWLEDGED_KEY = "pilotLight.playAcknowledged"
        const val CARD_KEY = "pilotLight.cardShown"
        const val BUYING_KEY = "pilotLight.playBuyingSince"
        const val BUYING_FREE_MONTH_KEY = "pilotLight.playBuyingFreeMonth"
        /** [PilotLightReminder.Record]: only when the free month this phone bought began, and its base plan. */
        const val FREE_MONTH_KEY = "pilotLight.playFreeMonth"
        const val HEARD_NONE_KEY = "pilotLight.playHeardNone"
        const val BOUGHT_HERE_KEY = "pilotLight.playBoughtHere"
        const val TEST_OWED_KEY = "pilotLight.testOwed"

        /** The purchase Android's notification question was asked for. */
        const val ASKED_KEY = "pilotLight.notificationsAsked"
        const val ACTIVE_KEY = "pilotLight.activeComputers"

        /** A proof as a remembered computer keeps it ([PilotLightStatus.purchase]): its SHA-256, in hex, which isn't a credential. */
        fun sum(proof: String): String = CopyManifest.sha256(proof.toByteArray())

        /** How long the relay keeps counting a purchase past its expiry, while the store catches up. */
        private val GRACE = Duration.ofDays(3)

        /**
         * How long after Play's sheet showed a purchase it may have taken is still looked for
         * ([buying]): Play refunds a purchase not acknowledged within 3 days, so asking later
         * saves nothing.
         */
        private val BUYING_ENDS = Duration.ofDays(3)

        /** How far the phone's clock, which timed the sheet, may run ahead of Play's, which times the purchase. */
        private val CLOCK_SLACK = Duration.ofHours(1)

        /**
         * The computers not heard from this launch whose Pilot Light was on when they last
         * answered, as [setComputers] keeps them, "host=expiry=purchase", with each expiry in seconds:
         * each counts until its expiry and the relay's grace, and one with none from [now].
         */
        private fun remembered(saved: String?, now: Instant): Map<String, PilotLightComputer> =
            saved.orEmpty().split(' ').filter { it.isNotEmpty() }.associate { entry ->
                val parts = entry.split('=')
                val expires = parts.getOrNull(1)?.toLongOrNull()?.takeIf { it in AdminAPI.EPOCH_SECONDS }?.let(Instant::ofEpochSecond) ?: now
                parts[0] to PilotLightComputer.Status(PilotLightStatus(active = true, expires = expires, purchase = parts.getOrNull(2)?.takeIf { it.isNotEmpty() }))
            }.filterValues { !lapsed(it, now) }

        /** Past its expiry, or its answer when it has none, and the relay's grace: a computer no longer counts. */
        private fun lapsed(computer: PilotLightComputer, now: Instant) =
            (computer as? PilotLightComputer.Status)?.status?.let { it.expires ?: it.answered }?.let { now.isAfter(it.plus(GRACE)) } == true

        /** [computer] has taken a purchase, or is remembered on from an earlier launch: what turns "You’re subscribed" to on, on the page, its Settings row and the test. */
        fun isOn(computer: PilotLightComputer) = (computer as? PilotLightComputer.Status)?.status?.active == true
        private const val LOOK_EVERY = 60_000L
        private const val WATCH_LOOK_FIRST = 15_000L
        private const val HAND_AGAIN_EVERY = 3_600_000L
        /** The most computers one subscription covers: the relay's `MAX_CONNECTORS`. */
        private const val COMPUTERS_PER_SUBSCRIPTION = 10
        private const val RESTORE_EVERY = 4 * 3_600_000L

        /**
         * What covers the owner: a purchase on this phone's Play account, or one a computer holds
         * that the relay takes, bought through another store. One holding a purchase in [held],
         * this account's held or paused ones, doesn't count, asleep or awake. Play showing none of
         * ours says nothing, since the phone may be on another Play account: a refund shows only as
         * the computer's refused answer. An awake computer reflects a refund the store notified
         * within about an hour of the notice, and an unnotified one within a week (the relay's
         * recheck while a purchase counts). Screens read the store's own
         * [PilotLightStore.coverage], which passes [held] itself.
         */
        fun coverage(purchase: PlayPurchase?, computers: Map<String, PilotLightComputer>, now: Instant, held: Set<String>): Coverage = when {
            purchase?.state == PlayPurchase.State.Purchased -> Coverage.Own
            computers.values.any { computer ->
                isOn(computer) && !lapsed(computer, now) && (computer as PilotLightComputer.Status).status.let { it.purchase ?: it.proof?.let(::sum) } !in held
            } -> Coverage.Elsewhere
            else -> Coverage.None
        }

        /** Subscribed here with no computer on yet, which Settings' row says as "Subscribed" and the page's title as [PilotLightCopy.SUBSCRIBED]. */
        fun onlySubscribed(coverage: Coverage, computers: Map<String, PilotLightComputer>) = coverage == Coverage.Own && computers.values.none(::isOn)

        /**
         * This phone's purchase renews while a computer read this launch holds another store's
         * active subscription: a remembered computer carries no proof. Two `play:` proofs say
         * nothing, since a plan switch issues a new token that the computer takes only later. Not
         * while the owner has more computers than one subscription covers, read or only [owned]
         * (as their apps list them), where both are needed.
         */
        fun twoSubscriptions(purchase: PlayPurchase?, computers: Map<String, PilotLightComputer>, now: Instant, owned: Set<String> = emptySet()): Boolean =
            purchase?.state == PlayPurchase.State.Purchased && purchase.autoRenewing && (computers.keys + owned).size <= COMPUTERS_PER_SUBSCRIPTION && computers.values.any { computer ->
                (computer as? PilotLightComputer.Status)?.status?.let { it.active && it.expires?.isAfter(now) == true && it.proof?.startsWith("apple:") == true } == true
            }

        /** Play's own page for the subscription, where it's changed or cancelled. */
        fun manageURL(packageName: String) = "https://play.google.com/store/account/subscriptions?sku=$PRODUCT&package=$packageName"

        /** Opens [manageURL], in a task of its own. */
        fun openManage(context: Context): Boolean =
            context.startOrFalse(Intent(Intent.ACTION_VIEW, manageURL(context.packageName).toUri()).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}

/**
 * The notification the owner sends themself through the relay right after buying, so Pilot
 * Light shows working with no computer in reach. It's sealed to a key of this phone's own
 * ([PushKeys.SELF_HOST]) as kind `test`, which opens only with that key, and sent once per
 * purchase, once the phone has a push address.
 */
object PilotLightTest {
    const val SENT_KEY = "pilotLight.testSent"

    /** Titled that Pilot Light is on once a computer has taken the purchase ([on]), else that the owner is subscribed, as the page is. */
    fun message(on: Boolean, id: String = newID(), now: Instant = Instant.now()): ByteArray = JsonObject(
        sortedMapOf<String, JsonElement>(
            "v" to JsonPrimitive(1), "kind" to JsonPrimitive("test"), "id" to JsonPrimitive(id), "at" to JsonPrimitive(now.epochSecond),
            "title" to JsonPrimitive(if (on) PilotLightCopy.TEST_TITLE else PilotLightCopy.TEST_TITLE_SUBSCRIBED), "body" to JsonPrimitive(PilotLightCopy.TEST_BODY),
        ),
    ).toString().toByteArray()

    /** The relay's `POST /v1/test`: the address it goes to with the self key's grant, the sealed message and the purchase. */
    fun body(proof: String, to: Pair<String, String>, sealed: String): String = JsonObject(
        sortedMapOf(
            "proof" to JsonPrimitive(proof), "sealed" to JsonPrimitive(sealed), "to" to PushRegistration.to(to.first), "grant" to JsonPrimitive(to.second),
        ),
    ).toString()

    /**
     * Sends it unless it went for this purchase already: false while it's owed (no address yet,
     * no Pilot Light channel that [shows], the relay not yet holding the self key's grant, which
     * [confirmed] puts there (PushRegistration.confirmed), or the relay didn't take it). A test
     * sent where nothing shows would use up the one a purchase gets.
     */
    suspend fun sendIfDue(
        proof: String,
        on: Boolean,
        address: String?,
        keys: PushKeys,
        sealing: Sealing,
        preferences: KeyValueStore,
        shows: () -> Boolean,
        confirmed: suspend (key: ByteArray) -> Pair<String, String>?,
        post: suspend (body: String) -> Boolean,
    ): Boolean {
        if (preferences.getString(SENT_KEY) == proof) return true
        if (address == null || !shows()) return false
        val key = withContext(Dispatchers.IO) { keys.key(PushKeys.SELF_HOST, owner = false, create = true) } ?: return false
        val to = confirmed(key) ?: return false
        val sealed = withContext(Dispatchers.IO) { runCatching { sealing.sealPush(sealing.publicKey(key), message(on)) }.getOrNull() } ?: return false
        if (!post(body(proof, to, sealed))) return false
        preferences.putString(SENT_KEY, proof)
        return true
    }

    /**
     * `POST /v1/test` to [relay]: whether it reached the phone. The relay answers 200 whatever
     * FCM said, with `{"result": {"status": ...}}`, and only `sent` means it went.
     */
    suspend fun post(relay: String, session: Send, body: String): Boolean {
        val request = Request.Builder().url("${relay}v1/test").post(body.toRequestBody("application/json".toMediaType())).build()
        val response = fetchOrNull { session(request) }?.takeIf { it.status == 200 } ?: return false
        val result = runCatching { parseJSON(response.body).jsonObject["result"]?.jsonObject }.getOrNull()
        return (result?.get("status") as? JsonPrimitive)?.content == "sent"
    }

    /** A random message ID, as connectors make them. */
    private fun newID(): String = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(16).also(SecureRandom()::nextBytes))
}

/**
 * The free month's reminders, the iPhone's TrialReminder's twin: two local notifications before a
 * free month this phone bought ends, each shown only if Play says then that the purchase is still
 * here, in its free month and set to renew ([PilotLightStore.remind]).
 */
object PilotLightReminder {
    /**
     * How many days before the free month ends each comes, the earlier first: a job each
     * ([BackgroundJobs]). The iPhone's first comes 16 days before, at an exact time, while a job
     * can come late, waiting out Doze or a network: from 17, one a day late still lands over 15
     * days before the end.
     */
    val DAYS_BEFORE = listOf(17L, 3L)

    /** Play's free month, which the record doesn't keep: only a plan offering this long a one saves a record. */
    val FREE_MONTH: Period = Period.ofMonths(1)

    /** The time of day each comes, whatever hour the free month started. */
    val AT: LocalTime = LocalTime.of(10, 0)

    /** The notification's tag, so the second replaces the first. */
    const val ID = "pilotLight.freeMonthReminder"

    /**
     * What the phone keeps of a free month it bought ([PilotLightStore.FREE_MONTH_KEY]): when Play
     * says it was [bought], in milliseconds, and its base [plan] ("monthly", "yearly"). Nothing
     * else, and never logged or sent.
     */
    data class Record(val bought: Long, val plan: String) {
        val encoded: String get() = "$bought $plan"

        /** When the free month ends, in [zone], by the plans line's own arithmetic ([PilotLightCopy.freeMonthDates]). */
        fun ends(zone: ZoneId): ZonedDateTime = PilotLightCopy.freeMonthDates(Instant.ofEpochMilli(bought).atZone(zone), FREE_MONTH).first

        /**
         * When the month counted in [zone] alone ends, never before [ends]. The free month is over
         * only then, so an earlier [ends] never takes away its record, its notification channel or a reminder shown.
         */
        fun over(zone: ZoneId): Instant = Instant.ofEpochMilli(bought).atZone(zone).plus(FREE_MONTH).toInstant()

        /** When each reminder is due, in [DAYS_BEFORE]'s order: [AT] in [zone] on the day that many days before the free month ends. */
        fun due(zone: ZoneId): List<Instant> =
            ends(zone).toLocalDate().let { ends -> DAYS_BEFORE.map { ends.minusDays(it).atTime(AT).atZone(zone).toInstant() } }

        companion object {
            private val PLAN = Regex("[a-z0-9-]{1,63}")

            fun decode(saved: String): Record? {
                val (bought, plan) = saved.split(" ").takeIf { it.size == 2 } ?: return null
                val time = bought.toLongOrNull()?.takeIf { it / 1000 in AdminAPI.EPOCH_SECONDS } ?: return null
                return Record(time, plan.takeIf(PLAN::matches) ?: return null)
            }
        }
    }
}

/** Request a refund: the relay asks Google Play to refund the latest payment (in full within 14 days of it, the unused part after), under one rule with no person in the loop. */
object PilotLightRefund {
    /**
     * `POST /v1/refund` to [relay] with the purchase and its order: `refunded`, `trial`, `grace`,
     * `ended` or `support`. A refusal no retry changes is `support` too, read only from the
     * relay's own JSON error ([AdminAPI.errorBody]): 400 `bad_request` for a request it can't read,
     * or 403 `not_yours` for an order that isn't the purchase's. Null for anything else: what a
     * retry may fix (429, 503, no network), a relay with no such route (404), and an answer from
     * something in front of the relay, with no such body.
     */
    suspend fun post(relay: String, session: Send, proof: String, order: String): String? {
        val body = JsonObject(sortedMapOf("order" to JsonPrimitive(order), "proof" to JsonPrimitive(proof))).toString()
        val request = Request.Builder().url("${relay}v1/refund").post(body.toRequestBody("application/json".toMediaType())).build()
        val response = fetchOrNull { session(request) } ?: return null
        if (response.status != 200) {
            val code = AdminAPI.errorBody(response.body)?.code
            return "support".takeIf { response.status == 400 && code == "bad_request" || response.status == 403 && code == "not_yours" }
        }
        val result = runCatching { parseJSON(response.body).jsonObject["result"] as? JsonPrimitive }.getOrNull()?.content
        return result?.takeIf { it in setOf("refunded", "trial", "grace", "ended", "support") }
    }
}

/**
 * The card on the owner's launcher, once, the first time Pilot Light would have helped: only
 * while the owner has no Pilot Light ([PilotLightStore.cardDue]).
 */
object PilotLightCard {
    /** Once due, for an owner nothing covers. Never while this account's subscription is on hold or paused, as the iPhone's hides while its payment fails: Pilot Light's page already says how to fix it. */
    fun shows(ownerEnabled: Boolean, due: Boolean, coverage: Coverage, onHold: Boolean) = ownerEnabled && due && coverage == Coverage.None && !onHold

    /** What the owner's computers counted, as one line, or null when nothing was missed. */
    fun line(computers: Map<String, PilotLightComputer>, name: (slug: String, host: String) -> String): String? {
        val found = computers.entries.sortedBy { it.key }.flatMap { (host, computer) ->
            (computer as? PilotLightComputer.Status)?.status?.apps.orEmpty().filter { it.missed }.map { host to it }
        }
        found.firstOrNull { it.second.waits.isNotEmpty() }?.let { (host, counts) ->
            val wait = counts.waits.first()
            return PilotLightCopy.cardWaited(wait.name, wait.seconds, name(counts.slug, host))
        }
        found.firstOrNull { it.second.refused > 0 }?.let { (host, counts) -> return PilotLightCopy.cardRefused(name(counts.slug, host), counts.refused) }
        return found.firstOrNull()?.let { (host, counts) -> PilotLightCopy.cardMissed(name(counts.slug, host), counts.missing) }
    }
}

/** Pilot Light's words, as the iPhone's, with Android's sentence case: the counts, the card, the screen and the test notification. */
object PilotLightCopy {
    const val TELL_US = "Leaving Pilot Light? Tell us why"
    const val MANAGE = "Manage subscription"
    /** [MANAGE]'s second line on the subscriber's page, where Play shows what the phone can't. */
    const val MANAGE_DETAIL = "Your plan and its dates, in Google Play"
    const val REFUND = "Request a refund"
    const val REFUND_TITLE = "Request a refund?"
    /** The confirm's body is [REFUND_CONFIRM], [REFUND_NOTHING], then [REFUND_AGAIN]: true in the free month and in Play's grace too, where the relay refunds nothing. */
    const val REFUND_CONFIRM = "If Google Play can refund your last payment, your subscription ends now and Google Play refunds it: all of it within 14 days of paying, or the unused part after that."
    /** The answer dialog that follows a refusal says why. */
    const val REFUND_NOTHING = "If Google Play can’t, nothing changes, and you’ll see why."
    /** ", but without a free month" is true only while Play's free month is for new customers only. */
    const val REFUND_AGAIN = "You can subscribe again any time, but without a free month."
    /** The confirm's button, beside [REFUND_CONFIRM] and [REFUND_CONFIRM_BESIDE] alike. */
    const val REFUND_YES = "Refund"
    const val REFUND_KEEP = "Keep subscription"
    const val REFUND_DONE = "Pilot Light is off. Google Play is sending your refund."
    /** [REFUND_CONFIRM]'s body and [REFUND_DONE] while another purchase covers the owner ([PilotLightStore.coveredBesideThisPhone]). */
    const val REFUND_CONFIRM_BESIDE = "If Google Play can refund this subscription’s last payment, the subscription ends now and Google Play refunds it: all of it within 14 days of paying, or the unused part after that. $REFUND_NOTHING Pilot Light stays on through your other subscription."
    const val REFUND_DONE_BESIDE = "Google Play is sending your refund. Pilot Light stays on through your other subscription."
    const val REFUND_TRIAL = "Nothing has been charged yet, so there’s nothing to refund. If you haven’t canceled and don’t want to be charged, tap Manage subscription and cancel there."
    const val REFUND_GRACE = "Your last payment hasn’t gone through, so there’s nothing to refund. Tap Manage subscription to fix the payment or cancel."
    const val REFUND_ENDED = "Your subscription has already ended, so there’s nothing left to refund. If you asked for a refund here before, Google Play is sending it."
    /** Shown in a dialog of its own, with Contact us. */
    const val REFUND_SUPPORT = "Nothing has changed. Ovenlight can’t do this refund from here. Contact us and we’ll take care of it."
    const val REFUND_FAILED = "Ovenlight couldn’t finish your refund request. Try again in a moment."
    const val SEE_PILOT_LIGHT = "See Pilot Light"
    const val TEST_TITLE = "Pilot Light is on"
    /** [TEST_TITLE] while no computer has taken a purchase yet. */
    const val TEST_TITLE_SUBSCRIBED = "You’re subscribed to Pilot Light"
    const val TEST_BODY = "Notifications about your apps arrive like this, and so does an alert when a computer you leave on can’t be reached."
    /** "Pilot Light" never breaks across lines. */
    const val HEADLINE = "When your computer sleeps or goes offline, Pilot\u00A0Light stays lit."
    /** Pitch row 4's title, where the Offline Alert is named. */
    const val OFFLINE_ALERT = "Know when your computer is offline"
    /** What Pilot Light does, each a title and its one line. */
    val pitch = listOf(
        "Your apps open with the latest" to "Even while your computer sleeps, your phone shows what changed.",
        "Invites open right away" to "Invite someone and they see a copy, even while your computer sleeps.",
        "Our servers deliver notifications" to "When an app sends one, it reaches you and the people you share with.",
        OFFLINE_ALERT to "Get an alert when a computer you leave on can’t be reached.",
    )
    /** Under the pitch, before the free month. */
    const val YOU_PAY = "You pay. The people you share with never do."

    /**
     * Over the plans in place of [RENEWS] while the chosen plan offers a free month: the day it
     * [ends], when the first payment is due ([freeMonthRenews]), and the day to [cancelBy]
     * ([freeMonthDates] gives both).
     */
    fun freeMonth(ends: java.time.LocalDate, cancelBy: java.time.LocalDate) =
        "${freeMonthRenews(ends)} Cancel by ${monthDay(cancelBy)} to pay nothing."

    /** [freeMonth]'s first sentence, the one that states the renewal, which the screen sets in bold as it does [RENEWS]. */
    fun freeMonthRenews(ends: java.time.LocalDate) = "First payment on ${monthDay(ends)}, then renews until you cancel in Google Play."

    /**
     * The free month that starts at [start], in the phone's time zone: its end, [period] later,
     * and the day to cancel by, the calendar day before the end's. Play doesn't say which time
     * zone it counts in, so the end is the earliest of [period] counted in the phone's, in UTC
     * and in US Pacific time, and no day shown from it is after Play's. Play takes a cancel any
     * time before the end, so cancelling at any hour of that day avoids the charge.
     */
    fun freeMonthDates(start: java.time.ZonedDateTime, period: java.time.Period): Pair<java.time.ZonedDateTime, java.time.LocalDate> =
        listOf(start.zone, java.time.ZoneOffset.UTC, ZoneId.of("America/Los_Angeles"))
            .minOf { start.withZoneSameInstant(it).plus(period).toInstant() }.atZone(start.zone)
            .let { it to it.toLocalDate().minusDays(1) }

    private fun monthDay(day: java.time.LocalDate) = day.format(java.time.format.DateTimeFormatter.ofPattern("MMM d", Locale.US))

    /** The free month's reminder ([PilotLightReminder]), the same at both times: the day it [ends]. It names no app and no person. */
    fun reminderTitle(ends: LocalDate) = "Pilot Light: free till ${monthDay(ends)}"

    /** Under [reminderTitle]: what it renews at, with its term ([price]), and the day to [cancelBy], as [freeMonthDates] gives it. */
    fun reminderBody(price: String, cancelBy: LocalDate) =
        "Then it renews automatically at $price until you cancel. To avoid being charged, cancel in Google Play by ${monthDay(cancelBy)}: tap here, then Manage subscription. Questions: ${AppLinks.supportPage}"

    /** The row on both pages, and the sheet it opens. */
    const val HOW_IT_WORKS = "How it works"
    const val HOW_NOTIFY = "How do my apps send notifications?"

    /**
     * How it works's questions and answers, in order, saying how to avoid a charge while Play
     * offers a [freeMonth], and that cancelling is in Google Play unless another store's purchase
     * covers the owner ([cancelInPlay]). [AGENT_LINE] and its button follow [HOW_NOTIFY]'s answer.
     */
    fun howItWorks(freeMonth: Boolean, cancelInPlay: Boolean) = listOf(
        "What if I don’t subscribe?" to "Your apps still open whenever your computer is awake. While it sleeps, they can show what you last saw, and invites wait for it to wake. " +
            "Either way, there’s no server to deliver your apps’ notifications or offline alerts.",
        "Can people change things while my computer sleeps?" to "Usually not, even with Pilot\u00A0Light. A copy is for looking, so a change made there isn’t saved unless the app says it will send it later.",
        "When am I charged?" to "When your free month ends, or right away if you’ve had one before. After that, your plan renews each month or year until you cancel." +
            (if (freeMonth) " To avoid a charge, cancel at least a day before the free month ends. If notifications are on, Ovenlight reminds you in time to cancel." else "") +
            if (cancelInPlay) " You can cancel any time in Google Play." else "",
        HOW_NOTIFY to "An app asks Ovenlight on your computer to send one, and our servers deliver it to you and the people you share with. " +
            "Your computer sends them only while it’s awake, so a reminder for a set time needs it awake then. To add them to your apps, give your agent this line:",
        "When do I get an offline alert?" to "Usually about 11 minutes after a computer you leave on can’t be reached, with an all-clear once it’s back. On a laptop that sleeps when closed, the alert is off unless you turn it on.",
        "Do two computers cost twice?" to "No. $PHONES",
        "What do invites show?" to "With Pilot\u00A0Light, someone you invite by name sees a copy until they can join. Someone using a group link waits for your computer to wake.",
        "Do guests keep a copy?" to "Only for apps where you turn that on, from your computer or with your agent.",
        "What’s kept on our servers?" to "Copies of your apps for when your computer sleeps. Your computer encrypts them, along with the notifications and alerts we pass on, so no one in between can read them, us included. " +
            "Copies are deleted about 30 days after the last one your computer sends. The Privacy Policy lists the rest.",
    )

    /** The line the owner gives their agent, shown in full above [COPY_LINE], which copies it. */
    const val AGENT_LINE = "Add Ovenlight notifications to my apps for the moments someone should hear about, like a chore assigned to them."

    /** How it works's last line. */
    const val OPEN_SOURCE = "Your subscription keeps Ovenlight open source."

    /** The plans page's small print, then [PHONES]. */
    const val FOOTNOTE = "Your apps’ copies, notifications and alerts are encrypted on your computer, so no one in between can read them, us included."
    /** The small print's [PHONES] without the phones, beside a computer's warning that says them. */
    const val COVERS = "One subscription covers up to 10 computers."
    const val PHONES = "$COVERS Each computer’s notifications reach up to 15 different phones in any 30 days."
    const val SUBSCRIBE = "Subscribe"
    const val TRY_FREE = "Try it free"
    const val RESTORE = "Restore subscription"
    /** Over the plans, as Play's subscription terms want it by the offer: with a free month, [freeMonth] says it with the dates. */
    const val RENEWS = "Renews until you cancel in Google Play."
    /** After [RENEWS] or [freeMonth], wherever the plans are offered: the refunds are this app's own [REFUND]. */
    const val REFUND_TERMS = "Cancel and keep the time left. Refunds: in full within 14 days of paying, then the unused part."
    const val RESTORE_NONE = "Google Play has no Pilot Light subscription for this Google Account."
    /** Restore subscription where Google Play can't take payments ([BillingProblem.Unavailable]). */
    const val RESTORE_UNAVAILABLE = "Google Play isn’t available on your phone, so purchases can’t be restored."
    /** Restore subscription where Google Play failed for another reason ([BillingProblem.Failed]). */
    const val RESTORE_FAILED = "Google Play couldn’t check your purchases. Try again in a moment."
    /** The plans footer where Google Play failed for another reason ([BillingProblem.Failed]); Try again sits under it. */
    const val PLANS_FAILED = "Google Play couldn’t load the plans. Try again in a moment."
    const val ON = "Pilot Light is on"
    /** In place of [ON] while no computer has taken the purchase or is remembered on. */
    const val SUBSCRIBED = "You’re subscribed"

    /** Under [SUBSCRIBED] once the look finished, when some computer can use Pilot Light but none has it yet: asleep or out of reach. */
    fun startsOnceReached(only: Boolean) = if (only) {
        "Pilot Light starts once this phone reaches your computer, which happens while Ovenlight is open and your computer is awake."
    } else {
        "Pilot Light starts on each computer once this phone reaches it, which happens while Ovenlight is open and that computer is awake."
    }
    /**
     * In the place of [startsOnceReached] and the update lines while this phone isn't signed in to
     * the owner's computers, as before any sign-in or after a Sign Out, with owner mode off, where
     * Settings has Use my own computers.
     */
    const val SIGNED_OUT_OWNER_OFF = "This phone isn’t signed in to your computers. To see them here, tap Use my own computers in Settings and sign in."
    /** As [SIGNED_OUT_OWNER_OFF], with owner mode on and no account, where Settings has no Use my own computers. */
    const val SIGNED_OUT_NO_ACCOUNT = "This phone isn’t signed in to your computers. Sign in to see them here."
    /** On through a purchase from another store, which Google Play can't change or cancel. */
    const val MANAGED_ELSEWHERE = "You manage Pilot Light with the store you bought it from."

    /** This phone's purchase and another store's both cover the owner (see [PilotLightStore.twoSubscriptions]). */
    const val TWO_SUBSCRIPTIONS = "Your computers already have Pilot Light through another subscription. To pay once, cancel that one where you bought it. This one takes over when it ends."
    const val NOTIFICATIONS_OFF = "Notifications are off for Ovenlight, so you won’t get your apps’ notifications or offline alerts."
    const val PENDING = "Your purchase is waiting for Google Play to confirm it, and starts once it does."
    /** This account's subscription is on hold or in a pause, and nothing else covers the owner (see [PilotLightStore.onHold]): above Manage subscription, in place of the plans. */
    const val ON_HOLD = "Your subscription is paused, or a payment didn’t go through, so Pilot Light is off."
    /** On hold or in a pause while another store's purchase on one of the owner's computers keeps Pilot Light on. */
    const val ON_HOLD_COVERED = "Your subscription is paused, or a payment didn’t go through. Another purchase already keeps Pilot Light on for your computers, so you can tap Manage subscription and cancel this one."
    const val UNAVAILABLE = "Google Play isn’t available on your phone, so Pilot Light can’t be bought here."
    const val NOT_SOLD = "Google Play isn’t offering Pilot Light here right now."
    const val COULDNT_SUBSCRIBE = "Couldn’t subscribe"
    const val COPY_LINE = "Copy a line for your agent"
    const val COPIED = "Copied"
    const val CHANNEL = "Pilot Light"

    fun plan(basePlan: String) = when (basePlan) {
        "yearly" -> "Yearly"
        "monthly" -> "Monthly"
        else -> basePlan.replaceFirstChar { it.uppercase() }
    }

    /** What a plan costs, as Play's terms say it: "$39.99 a year.", or after a trial "Free for 1 month, then $39.99 a year." ([RENEWS] or [freeMonth] sits over the plans.) */
    fun terms(plan: PilotLightPlan): String {
        val price = price(plan)
        return plan.trial?.let { "Free for ${length(it)}, then $price." } ?: "$price."
    }

    /** What a plan renews at, with its term: "$4.99 a month". */
    fun price(plan: PilotLightPlan) = "${plan.price} ${every(plan.period)}"

    /** "a year", "a month", or "every 3 months", from an ISO 8601 period. */
    fun every(period: String): String {
        val (count, unit) = parse(period) ?: return ""
        return if (count == 1) "a $unit" else "every $count ${unit}s"
    }

    /** "1 month", "2 weeks", from an ISO 8601 period. */
    fun length(period: String): String {
        val (count, unit) = parse(period) ?: return period
        return if (count == 1) "1 $unit" else "$count ${unit}s"
    }

    private fun parse(period: String): Pair<Int, String>? {
        val match = Regex("P(\\d+)([YMWD])").matchEntire(period) ?: return null
        val unit = when (match.groupValues[2]) {
            "Y" -> "year"
            "M" -> "month"
            "W" -> "week"
            else -> "day"
        }
        return match.groupValues[1].toInt() to unit
    }

    /** A computer at a warning's start, by its apps. */
    private fun which(apps: List<String>) = if (apps.isEmpty()) "One of your computers" else "The computer with ${ConnectionCopy.listed(apps)}"

    private fun afterUpdate(updatesItself: Boolean) =
        if (updatesItself) "Ovenlight updates there" else "you install the latest Ovenlight there"

    /** Where every needs-installing line points. */
    const val DOCS = "ovenlight.app/docs/connector"

    private const val INSTALL_COMMAND = "The install command is at $DOCS."

    private fun onSome(count: Int, all: Boolean) = when {
        all -> "On your computers"
        count > 1 -> "On $count of your computers"
        else -> "On one of your computers"
    }

    /** Ends an update line while Play offers a free month ([freeMonth]) and [all] the owner's computers are too old. */
    private fun freeMonthStarts(freeMonth: Boolean, all: Boolean) =
        if (freeMonth && all) " Your free month starts when you subscribe, not when Pilot Light does." else ""

    /**
     * The plans page's line for the owner's computers of one kind too old for Pilot Light
     * ([PilotLightComputer.TooOld]), naming no apps: [count] of them, the owner's [only] one, or
     * [all] of several. With none that can take Pilot Light, it says when a [freeMonth] starts.
     */
    fun updateLine(updatesItself: Boolean, count: Int, only: Boolean, all: Boolean, freeMonth: Boolean): String {
        val then = (if (updatesItself) "It usually updates itself within a few days, with nothing for you to do." else INSTALL_COMMAND) + freeMonthStarts(freeMonth, all)
        if (only) return "Pilot Light starts on your computer after ${afterUpdate(updatesItself)}. $then"
        return "${onSome(count, all)}, Pilot Light starts after ${afterUpdate(updatesItself)}. $then"
    }

    /** The plans page's one line in place of [updateLine]'s two when some of the [count] computers too old update themselves and others need installing, [all] of several. */
    fun updateLineBothKinds(count: Int, all: Boolean, freeMonth: Boolean) =
        "${onSome(count, all)}, Pilot Light starts after Ovenlight updates there. Not all of them update themselves, so run the install command at $DOCS on each." +
            freeMonthStarts(freeMonth, all)

    /**
     * A subscriber's line for one computer too old for Pilot Light, in its place: by its apps,
     * the first two and how many more past three, or as "your computer" when it's the owner's
     * [only] one.
     */
    fun updateDetail(updatesItself: Boolean, apps: List<String>, only: Boolean): String {
        val listed = if (apps.size > 3) apps.take(2) + "${apps.size - 2} more apps" else apps
        val on = when {
            only -> "your computer"
            apps.isEmpty() -> "one of your computers"
            else -> "the computer with ${ConnectionCopy.listed(listed)}"
        }
        val start = "Pilot Light starts on $on after ${afterUpdate(updatesItself)}"
        return if (updatesItself) {
            "$start, usually within a few days. If it takes longer, you or your agent can run the install command at $DOCS" + if (only) "." else " on that computer."
        } else {
            "$start. $INSTALL_COMMAND"
        }
    }

    /**
     * A computer whose purchase the relay turned down, by its apps, or as "your computer" when it
     * is the owner's [only] one. The plans page follows it with [stoppedRest], or [noPlace].
     */
    fun stopped(apps: List<String>, only: Boolean) =
        "Pilot Light is off for ${if (only) "your computer" else which(apps).replaceFirstChar { it.lowercase() }}."

    /**
     * The plans page's rest of the [stopped] line, said once after the last of them, [many] when
     * more than one computer stopped. A phone that bought Pilot Light before ([boughtHere]) is
     * the one that subscribed, so it isn't asked about another.
     */
    fun stoppedRest(many: Boolean, boughtHere: Boolean) =
        "${if (many) "Their" else "Its"} subscription isn’t active." + if (boughtHere) "" else " Subscribed on another phone? Open Ovenlight there."

    /**
     * Why computers the relay's limit refused stopped: the [stopped] line's second sentence in
     * place of [stoppedRest]. A place frees 30 days after a computer's last request the relay took
     * (relay `STALE`).
     */
    fun noPlace(many: Boolean) =
        "${if (many) "Their" else "Its"} subscription already covers 10 other computers. A place frees up 30 days after one of them stops using it."

    /** The stopped line's second sentence, in place of [stoppedRest], for computers support closed the subscription to: why, and how to add them back. The code is the one `ovenlight pilot-light` shows on each computer. */
    fun closed(many: Boolean) =
        if (many) "Support closed their subscription to all but the computers it named. To add them, tap Contact us in Settings and send the codes that ovenlight pilot-light shows on them."
        else "Support closed its subscription to all but the computers it named. To add this one, tap Contact us in Settings and send the code that ovenlight pilot-light shows on it."

    /**
     * Why the stopped computers refused for one [reason] did, said after the last of them on the
     * plans: an ended subscription's, with the question for a phone that never bought here, the
     * subscription's limit, or support's close with how to add them.
     */
    fun stoppedRest(reason: PilotLightStatus.RefusedFor?, many: Boolean, boughtHere: Boolean) = when (reason) {
        null -> stoppedRest(many, boughtHere)
        PilotLightStatus.RefusedFor.TooManyConnectors -> noPlace(many)
        PilotLightStatus.RefusedFor.Closed -> closed(many)
    }

    /**
     * The one warning a computer shows, for what the relay holds back now: its purchase refused
     * ([stopped], with [only] as there, then [noPlace] or [closed] when that's why), then copies paused for a rate limit until more than 5
     * minutes from [now], then notifications past its phone line, then the offline alert past its
     * own. The lines are LinePhones and SleepLinePhones in connector/internal/push/relay.go.
     * [phoneOffset]: the phone's offset from UTC in minutes, which a pause's end is told in.
     */
    fun warning(status: PilotLightStatus, apps: List<String>, only: Boolean, now: Instant, phoneOffset: Int, is24Hour: Boolean): String? {
        val until = heldUntil(status, now)
        return when {
            status.refused -> stopped(apps, only) + when (status.refusedFor) {
                PilotLightStatus.RefusedFor.TooManyConnectors -> " ${noPlace(false)}"
                PilotLightStatus.RefusedFor.Closed -> " ${closed(false)}"
                null -> ""
            }
            until != null -> "${which(apps)} won’t send new copies until ${time(until.atOffset(java.time.ZoneOffset.ofTotalSeconds(phoneOffset * 60)).toLocalTime(), is24Hour)}. It has sent as many as Pilot Light takes for now."
            warnsOfPhoneLimit(status, now) ->
                "Notifications from ${computer(status.computer, apps)} reach up to 15 different phones in any 30 days. It was at 15 this week, so notifications to any more phones weren’t delivered. " +
                    "A phone counts for 30 days after its last notification. To make room, remove guests who no longer use your apps."
            status.sleepPhoneLimit > 0 ->
                "The offline alert for ${computer(status.computer, apps)} can’t reach ${status.sleepPhoneLimit} of your phones. " +
                    "It reaches 20 phones at most, including any that got your apps’ notifications in the last 30 days. To make room, remove guests who no longer use your apps."
            else -> null
        }
    }

    /** Whether the computer's [warning] is its phone line's, which already says what [PHONES] does. */
    fun warnsOfPhoneLimit(status: PilotLightStatus, now: Instant) = !status.refused && heldUntil(status, now) == null && status.apps.any { it.phoneLimit > 0 }

    private fun heldUntil(status: PilotLightStatus, now: Instant) =
        status.mailboxHeldUntil?.takeIf { status.mailboxHeldFor == "rate_limited" && it > now.plus(Duration.ofMinutes(5)) }

    /** A guest's wait of [seconds] to join, as the [MISSED] row says it. */
    fun cardWaited(guest: String, seconds: Int, app: String) =
        "$guest waited ${waited(seconds)} to join $app. With Pilot Light, they’d have seen a copy right away."

    fun cardRefused(app: String, count: Int) = if (count == 1) {
        "$app tried to send 1 notification this week, with no server to deliver it."
    } else {
        "$app tried to send $count notifications this week, with no server to deliver them."
    }

    fun cardMissed(app: String, count: Int) =
        "${if (count == 1) "Someone opened $app once" else "People opened $app $count times"} this week while your computer couldn’t be reached, " +
            "and found no saved copy. With Pilot Light, they’d have seen the latest."

    /** The row on both pages, and the sheet it opens, of each app's [counts]. */
    const val MISSED = "Missed this week"

    /** The subscriber's [MISSED] row's line when no app has any [counts]. */
    const val NOTHING_MISSED = "Nothing missed."

    /** The [MISSED] sheet's first line, above each app's [counts]. */
    const val MISSED_OPENING = "The last 7 days. An open counts only when a phone couldn’t reach your computer."

    /** The [MISSED] sheet's last line, for the owner's computers, [many] when more than one. */
    fun missedClosing(many: Boolean) =
        if (many) "Your computers keep these counts, and they never reach our servers." else "Your computer keeps these counts, and they never reach our servers."

    /**
     * The [MISSED] row's line, the one fact of the week, by each app's name: the longest wait, then
     * the most opens with no saved copy, then, for a [subscriber], with a copy over a day old, then
     * the most notifications with no server. For a [subscriber], then the most past the phone line,
     * opens by people kept no copy, and copies too large, so it is null only when [counts] has no
     * line for any app. On the plans page the four for a subscriber stay off the row, since a
     * subscription doesn't fix them.
     */
    fun missedFact(apps: List<Pair<String, PilotLightStatus.AppCounts>>, subscriber: Boolean): String? {
        fun most(count: (PilotLightStatus.AppCounts) -> Int) = apps.filter { count(it.second) > 0 }.maxByOrNull { count(it.second) }?.let { it.first to count(it.second) }
        fun opened(app: Pair<String, Int>?, how: String, howOnce: String = how) = app?.let { (name, n) -> if (n == 1) "$name opened once $howOnce." else "$name opened $n times $how." }
        val wait = apps.flatMap { (name, counts) -> counts.waits.map { name to it } }.maxByOrNull { it.second.seconds }
        return wait?.let { (app, wait) -> "${wait.name} waited ${waited(wait.seconds)} to join $app." }
            ?: opened(most { it.missing }, "with no saved copy")
            ?: opened(most { it.old }, "with a copy over a day old").takeIf { subscriber }
            ?: most { it.refused }?.let { (name, n) -> if (n == 1) "$name had 1 notification with no server to deliver it." else "$name had $n notifications with no server to deliver them." }
            ?: if (!subscriber) null else {
                most { it.phoneLimit }?.let { (name, n) -> if (n == 1) "$name had 1 notification that wasn’t delivered." else "$name had $n notifications that weren’t delivered." }
                    ?: opened(most { it.copiesOff }, "by people it keeps no copy for", "by someone it keeps no copy for")
                    ?: apps.firstOrNull { it.second.tooLarge }?.let { "${it.first}’s copies are too large to send through Pilot Light." }
            }
    }

    /**
     * What the app missed over the week, a sentence for each count, each on its own line: none when it missed nothing.
     * Old copies only for a [subscriber]: on the plans, a day-old copy that was the latest is nothing Pilot Light would have changed.
     */
    fun counts(counts: PilotLightStatus.AppCounts, subscriber: Boolean): List<String> {
        fun opened(n: Int, how: String, howOnce: String = how) = if (n == 1) "Opened once $howOnce." else "Opened $n times $how."
        fun notifications(n: Int, what: String) = if (n == 1) "1 notification wasn’t $what." else "$n notifications weren’t $what."
        return buildList {
            if (counts.missing > 0) add(opened(counts.missing, "with no saved copy"))
            if (subscriber && counts.old > 0) add(opened(counts.old, "with a copy over a day old"))
            if (counts.refused > 0) add(if (counts.refused == 1) "1 notification had no server to deliver it." else "${counts.refused} notifications had no server to deliver them.")
            if (counts.phoneLimit > 0) add(notifications(counts.phoneLimit, "delivered"))
            for (wait in counts.waits) add("${wait.name} waited ${waited(wait.seconds)} to join.")
            if (counts.copiesOff > 0) add(opened(counts.copiesOff, "by people it keeps no copy for", "by someone it keeps no copy for"))
            if (counts.tooLarge) add("Its copies are too large to send through Pilot Light.")
        }
    }

    /** How long a guest waited, in its largest whole unit, as iOS formats one unit. */
    private fun waited(seconds: Int): String {
        if (seconds < 60) return "less than a minute"
        val duration = seconds.seconds
        fun named(n: Long, unit: String) = if (n == 1L) "1 $unit" else "$n ${unit}s"
        return when {
            duration.inWholeDays > 0 -> named(duration.inWholeDays, "day")
            duration.inWholeHours > 0 -> named(duration.inWholeHours, "hour")
            else -> named(duration.inWholeMinutes, "minute")
        }
    }

    const val SLEEP_ALERT = "Offline alert"
    const val ALERT_ON = "On"
    const val ALERT_OFF = "Off"
    const val ALERT_NOT_WATCHED = "On, not watching yet"
    const val ALERT_CANT_BE_REACHED = "Can’t be reached"
    const val ALERT_OFF_FOR_A_LAPTOP = "Off for a laptop"
    const val ALERT_BLOCKED = "Off in Android’s settings"
    const val SLEEP_ALERT_BLOCKED = "Offline alerts are off in Android’s settings."
    const val QUIET_HOURS = "Quiet hours"
    const val FROM = "From"
    const val TO = "To"

    /** Under the Offline Alert's switch while the owner never set it: why it's on or off. */
    const val DEFAULT_OFF = "Off, since it’s a laptop that sleeps when closed."
    const val DEFAULT_ON = "On, since it isn’t a laptop that sleeps when closed."
    const val QUIET_SAME_TIME = "Quiet hours can’t start and end at the same time."
    const val QUIET_TOO_LONG = "Quiet hours can’t be longer than 23 hours."

    /** The computer the Offline Alert's sheet speaks of: its [name], as the Offline Alert gives it, or by its apps. */
    fun computer(name: String?, apps: List<String>) = name?.takeIf { it.isNotBlank() } ?: byApps(apps)

    /** [computer] at a sentence's start: a name as it is, the words by its apps capitalized. */
    fun computerFirst(name: String?, apps: List<String>) = name?.takeIf { it.isNotBlank() } ?: byApps(apps).replaceFirstChar { it.uppercase() }

    private fun byApps(apps: List<String>) = if (apps.isEmpty()) "your computer" else "the computer with ${ConnectionCopy.listed(apps)}"

    fun alertSwitch(computer: String) = "Alert me when $computer can’t be reached"

    /** [computer] as [computerFirst] gives it. */
    fun quietFooter(computer: String) = "$computer can sleep then without an alert. If it still can’t be reached when they end, the alert comes within about 11 minutes."

    /** The sheet, read-only while the computer can't be reached, since the connector holds its settings. */
    fun changeWhileOnline(computer: String) = "Change these while $computer is online."

    /**
     * The Offline Alert row's value: while it's on, that Android doesn't [shows] it, that the
     * computer isn't [reachable], as the alert itself says, or that the relay isn't [watched]
     * yet, which it won't be while Android doesn't. Off by the connector's default is for a laptop.
     */
    fun sleepAlert(alert: SleepAlert, is24Hour: Boolean, watched: Boolean, shows: Boolean, reachable: Boolean = true): String = when {
        !alert.on -> if (alert.byDefault) ALERT_OFF_FOR_A_LAPTOP else ALERT_OFF
        !shows -> ALERT_BLOCKED
        !reachable -> ALERT_CANT_BE_REACHED
        !watched -> ALERT_NOT_WATCHED
        alert.quiet != null -> "Quiet ${time(alert.quiet.from, is24Hour)} to ${time(alert.quiet.to, is24Hour)}"
        else -> ALERT_ON
    }

    /** "11 PM" or "6:30 AM", or on a phone set to 24-hour time, "23:00". */
    fun time(time: java.time.LocalTime, is24Hour: Boolean): String =
        clockTime(time, is24Hour).let { if (!is24Hour && time.minute == 0) it.replace(":00", "") else it }

    /** Quiet hours' times are the computer's: said when its offset from UTC isn't the phone's. */
    fun computersTime(utcOffset: Int): String {
        val sign = if (utcOffset < 0) "-" else "+"
        val hours = kotlin.math.abs(utcOffset) / 60
        val minutes = kotlin.math.abs(utcOffset) % 60
        val offset = if (utcOffset == 0) "UTC" else "UTC$sign$hours${if (minutes == 0) "" else ":%02d".format(Locale.ROOT, minutes)}"
        return "In the computer’s own time ($offset)"
    }

}
