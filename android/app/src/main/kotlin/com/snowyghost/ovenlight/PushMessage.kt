package com.snowyghost.ovenlight

import java.time.Instant
import java.util.Base64
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * A Pilot Light notification once opened: what a connector sealed for this phone
 * (connector/internal/push). An app's message, the Offline Alert (`down`), which the relay sends
 * when a computer stops checking in, or its all-clear (`up`), which the computer sends once it's
 * back. [at]: when it was sealed, in Unix seconds.
 */
@Serializable
data class PushMessage(
    val v: Int,
    val kind: String,
    val id: String,
    val at: Long,
    // An app's message.
    val host: String? = null,
    val app: String? = null,
    val title: String? = null,
    val body: String? = null,
    val path: String? = null,
    // The Offline Alert: the apps it names, and how many more there are.
    val computer: String? = null,
    val apps: List<String>? = null,
    val more: Int? = null,
    /** The computer's own ID, which its `down` and `up` both carry, so the `up` replaces the alert. */
    val key: String? = null,
    /** The end of the owner's quiet hours the relay held the alert to, in Unix seconds. */
    val until: Long? = null,
) {
    /** When an Offline Alert is news from: its [at], or for one held to the end of quiet hours, its [until]. */
    val newsFrom: Instant get() = Instant.ofEpochSecond(maxOf(at, until ?: at))

    companion object {
        /** Unix seconds from 1970 to the end of year 9999, the most Go's RFC 3339 encoder writes: inside it, an age in milliseconds fits a Long. */
        private val seconds = 0L..253_402_300_799L

        /** Null for a message that doesn't decode, or whose [at] or [until] is beyond [seconds], as only a modified connector sends. */
        fun decode(plain: ByteArray): PushMessage? =
            runCatching { decodeJSON(serializer(), plain) }.getOrNull()?.takeIf { it.at in seconds && (it.until ?: 0) in seconds }
    }
}

/**
 * What an opened message shows. A message this phone has shown already, or one too old to be
 * news, comes quietly, with no sound or heads-up, so a relay that sends one again interrupts
 * nobody.
 */
data class PushPresentation(
    val title: String,
    val subtitle: String,
    val body: String,
    /** Groups an app's notifications together. */
    val thread: String,
    val quiet: Boolean,
) {
    companion object {
        /**
         * How old a message may be and still interrupt: a day for an app's, which waits at Google
         * while the phone is off, and 53 minutes for the Offline Alert, which is sealed at the
         * computer's last check-in, or held to the end of quiet hours ([PushMessage.newsFrom]).
         * The 53 is the Offline Alert's worst case, just over 50 minutes, plus 2 for delivery, rounded
         * up, derived in docs/protocol.md's Offline Alert section.
         */
        val appNews: Duration = 24.hours
        val alertNews: Duration = 53.minutes

        /**
         * The slack a relay's clock may be ahead of the phone's: how long before the end of quiet
         * hours an Offline Alert may sound (one that comes earlier, from a relay that didn't hold it,
         * comes quietly, as the owner asked), and how far ahead a message may be sent and still
         * count as sent then ([PushSeen.shown]).
         */
        val quietSlack: Duration = 5.minutes

        /** Null for a message this version doesn't know how to show: nothing shows. */
        fun of(message: PushMessage, now: Instant, seenBefore: Boolean): PushPresentation? {
            if (message.v != 1) return null
            fun ageFrom(sent: Instant) = java.time.Duration.between(sent, now).toMillis()
            val age = ageFrom(Instant.ofEpochSecond(message.at))
            return when (message.kind) {
                "app" -> {
                    val host = message.host ?: return null
                    val title = message.title?.takeIf { it.isNotEmpty() } ?: return null
                    PushPresentation(title, message.app.orEmpty(), message.body.orEmpty(), host, seenBefore || age > appNews.inWholeMilliseconds)
                }
                "down" -> {
                    val early = message.until?.let { now.plusMillis(quietSlack.inWholeMilliseconds).isBefore(Instant.ofEpochSecond(it)) } == true
                    val computer = message.computer?.takeIf { it.isNotEmpty() } ?: "Your computer"
                    PushPresentation(
                        PushCopy.unreachableTitle(computer), "", PushCopy.unreachableBody(message.apps.orEmpty(), message.more ?: 0), "computers",
                        seenBefore || ageFrom(message.newsFrom) > alertNews.inWholeMilliseconds || early,
                    )
                }
                // Always quiet: it only ever follows an alert, which it replaces.
                "up" -> {
                    message.key?.takeIf { it.isNotEmpty() } ?: return null
                    val computer = message.computer?.takeIf { it.isNotEmpty() } ?: "Your computer"
                    PushPresentation(PushCopy.backTitle(computer), "", PushCopy.BACK_BODY, "computers", quiet = true)
                }
                "test" -> {
                    val title = message.title?.takeIf { it.isNotEmpty() } ?: return null
                    PushPresentation(title, "", message.body.orEmpty(), "pilot-light", seenBefore || age > appNews.inWholeMilliseconds)
                }
                else -> null
            }
        }
    }
}

/** The IDs of messages shown, each kept while it could still be news, so each shows once. */
class PushSeen(private val preferences: KeyValueStore) {
    /**
     * Notes the ID, reporting whether it was shown already. It's kept a day past the latest of
     * now, [at] and [until], which a relay's clock may put up to a day ahead, though never more
     * than two days from now.
     */
    fun note(id: String, at: Long, until: Long?, now: Instant): Boolean = synchronized(PushSeen) {
        val day = PushPresentation.appNews.inWholeSeconds
        val seen = preferences.getString(KEY)?.let { runCatching { json.decodeFromString<Map<String, Long>>(it) }.getOrNull() }.orEmpty()
            .filterValues { it > now.epochSecond }
        val kept = minOf(maxOf(now.epochSecond, at, until ?: at) + day, now.epochSecond + 2 * day)
        preferences.putString(KEY, json.encodeToString(seen + (id to maxOf(kept, seen[id] ?: kept))))
        id in seen
    }

    /**
     * Whether a newer message than [at] was shown for [key] in the last day, so this one is out of
     * order and shows nothing. An [allClear] as old as one shown goes too: a check-in seals its
     * alert and the all-clear it owes with the same at, and the alert is the news.
     */
    fun superseded(key: String, at: Long, now: Instant, allClear: Boolean): Boolean = synchronized(PushSeen) {
        val newest = newest(now)[key] ?: return false
        newest > at || (allClear && newest == at)
    }

    /**
     * Notes that a message sent at [at] was shown for [key]: from a clock ahead of the phone's by
     * more than the slack a relay's may be ([PushPresentation.quietSlack]), as sent that far ahead.
     * A few minutes ahead stays as sent, so an older message that comes late is still older than this one.
     */
    fun shown(key: String, at: Long, now: Instant) = synchronized(PushSeen) {
        val newest = newest(now)
        val sent = minOf(at, now.epochSecond + PushPresentation.quietSlack.inWholeSeconds)
        preferences.putString(NEWEST_KEY, json.encodeToString(newest + (key to maxOf(sent, newest[key] ?: sent))))
    }

    private fun newest(now: Instant): Map<String, Long> {
        val since = now.epochSecond - PushPresentation.appNews.inWholeSeconds
        return preferences.getString(NEWEST_KEY)?.let { runCatching { json.decodeFromString<Map<String, Long>>(it) }.getOrNull() }.orEmpty()
            .filterValues { it > since }
    }

    companion object {
        const val KEY = "pilotLight.seen"
        private const val NEWEST_KEY = "pilotLight.newest"
        private val json = Json { ignoreUnknownKeys = true }
    }
}

object PushRendering {
    /**
     * The message a sealed notification holds, from the app whose key opens it: an app's message
     * only when it names that app's host, and the Offline Alert only when that app is the owner's
     * own, and its all-clear too. A connector holds only its own apps' keys, so it can't pass a message off as another
     * app's. The test notification opens only with this phone's own key ([PushKeys.SELF_HOST]),
     * which no connector holds.
     */
    fun open(sealed: String, keys: List<PushKeys.AppKey>, sealing: Sealing): PushMessage? {
        for (appKey in keys) {
            val plain = runCatching { sealing.openPush(appKey.key, sealed) }.getOrNull() ?: continue
            val message = PushMessage.decode(plain) ?: return null
            return when (message.kind) {
                "app" -> message.takeIf { message.host?.let(Discovery::normalizedHost) == appKey.host }
                "down", "up" -> message.takeIf { appKey.owner }
                "test" -> message.takeIf { appKey.host == PushKeys.SELF_HOST }
                else -> message
            }
        }
        return null
    }

    /**
     * Where a tap on a notification opens: the app and page its sealed message names, once that
     * app's own key opens it, or for the Offline Alert and its all-clear, once one of the owner's
     * own apps' keys opens it, Pilot Light's screen, where its switch and quiet hours are. A
     * host, path or kind the relay could add in the clear counts for nothing, so a relay can't
     * choose what a tap opens.
     */
    fun target(sealed: String?, keys: List<PushKeys.AppKey>, sealing: Sealing): TapTarget? {
        val message = sealed?.let { open(it, keys, sealing) } ?: return null
        return when (message.kind) {
            "app" -> TapTarget.App(message.host ?: return null, message.path)
            "down", "up" -> TapTarget.PilotLight
            else -> null
        }
    }

    /** What a tapped notification opens ([target]). */
    sealed interface TapTarget {
        data class App(val host: String, val path: String?) : TapTarget

        /** Settings, Pilot Light, and nothing past it: it loads no page and buys nothing. */
        data object PilotLight : TapTarget
    }
}

/** The Offline Alert's words, and the channels'. */
object PushCopy {
    fun unreachableTitle(computer: String) = "$computer can’t be reached"

    /** The all-clear, which replaces the alert once the computer is back. */
    fun backTitle(computer: String) = "$computer is back"

    const val BACK_BODY = "Your apps on it are live again."

    /**
     * The connector names three apps at most and counts the rest (`more`), taken as 0 to 999: a
     * count near `Int.MAX_VALUE` would wrap adding up the apps, and a negative one would miscount them.
     */
    fun unreachableBody(apps: List<String>, more: Int): String {
        val named = apps.take(3)
        val others = more.coerceIn(0, 999) + apps.size - named.size
        if (named.isEmpty()) return "It may be asleep or offline, or its apps may need signing in to Tailscale again. Your apps on it aren’t live until it’s back."
        val items = if (others > 0) named + "$others more" else named
        val list = when (items.size) {
            1 -> items[0]
            2 -> "${items[0]} and ${items[1]}"
            else -> items.dropLast(1).joinToString(", ") + ", and " + items.last()
        }
        return "It may be asleep or offline, or its apps may need signing in to Tailscale again. $list ${if (named.size + others == 1) "isn’t" else "aren’t"} live until it’s back."
    }

    /** The offline alerts' channel, in Android's settings: its ID stays [PushChannels.COMPUTERS], so people's settings for it carry over. */
    const val COMPUTERS_CHANNEL = "Offline alerts"
    const val COMPUTERS_CHANNEL_LINE = "When a computer you leave on can’t be reached, and when it’s back"
    const val PILOT_LIGHT_CHANNEL_LINE = "The test notification, and reminders before your free month ends"
    fun appChannelLine(app: String) = "Notifications from $app"

    /** The two groups the channels sit in, in Android's settings. */
    const val APPS_GROUP = "Apps"
    const val OVENLIGHT_GROUP = "Ovenlight"

    /** Before Android's question, once a computer has something to send this phone (see AppModel.notificationPrompt). */
    fun prompt(owner: String?, app: String): String =
        if (owner == null) {
            "$app can send notifications to your phone. To see them as they arrive, allow notifications when asked."
        } else {
            "$owner’s $app can send notifications to your phone. To see them as they arrive, allow notifications when asked."
        }
}

/** A notification channel as Android's settings list it: its name, its one line, and the group it sits in. */
data class PushChannel(val name: String, val description: String, val group: String)

/** Pilot Light's notification channels: one for each app with a connector, named after it, and one for the Offline Alert. */
object PushChannels {
    const val COMPUTERS = "computers"
    const val PILOT_LIGHT = "pilot-light"
    private const val APP = "app:"
    /** The groups' IDs: the apps' channels, and Ovenlight's own. */
    const val APPS_GROUP = "apps"
    const val OVENLIGHT_GROUP = "ovenlight"
    val groups = mapOf(APPS_GROUP to PushCopy.APPS_GROUP, OVENLIGHT_GROUP to PushCopy.OVENLIGHT_GROUP)

    fun app(host: String) = APP + Discovery.normalizedHost(host)

    /**
     * The channels [apps] want, by ID, with their names: a shared app's names whose it is, as its
     * tile does. The Offline Alert's and Pilot Light's own only on an owner's phone, and Pilot
     * Light's also while this phone keeps a free month it bought ([freeMonth]), whose reminders post on it.
     */
    fun of(apps: List<WebApp>, freeMonth: Boolean = false): Map<String, PushChannel> {
        val connected = apps.filter { it.hasConnector }
        val channels = connected.associate {
            val name = if (it.isShared && it.sharedBy != null) "${it.sharedBy}’s ${it.name}" else it.name
            app(it.host) to PushChannel(name, PushCopy.appChannelLine(name), APPS_GROUP)
        }
        if (connected.none { !it.isShared }) return if (freeMonth) channels + (PILOT_LIGHT to pilotLight) else channels
        return channels + (COMPUTERS to PushChannel(PushCopy.COMPUTERS_CHANNEL, PushCopy.COMPUTERS_CHANNEL_LINE, OVENLIGHT_GROUP)) +
            (PILOT_LIGHT to pilotLight)
    }

    /** Pilot Light's own channel, for its test notification and the free month's reminders. */
    val pilotLight get() = PushChannel(PilotLightCopy.CHANNEL, PushCopy.PILOT_LIGHT_CHANNEL_LINE, OVENLIGHT_GROUP)
}

/** What Android shows, behind a seam the JVM tests fake (AndroidNotices is the phone's). */
interface Notices {
    /** Android shows Ovenlight's notifications at all: on Android 13 and later, once allowed. */
    val enabled: Boolean

    /** The channel is there and not blocked. */
    fun allows(channel: String): Boolean

    /** Every channel Ovenlight made, by ID. */
    fun channels(): Set<String>

    /** Makes the channel, or renames it, with its line and group. */
    fun makeChannel(id: String, channel: PushChannel)

    fun removeChannel(id: String)

    /**
     * Shows [shown] on [channel], under the tag [id] (with id 0) so the same message replaces
     * itself, and a computer's all-clear its alert. [tap]: the sealed message, for a tap to open
     * again (see [PushRendering.target]), and [node] the app node its key was made for, whose
     * page alone the tap opens (PushRegistration.openTap).
     */
    fun post(channel: String, id: String, shown: PushPresentation, tap: String?, node: String?)

    /** Takes the notifications of [thread] (an app's host) out of the shade. */
    fun removeShown(thread: String)
}

/**
 * This phone's push address, behind a seam the JVM tests fake: FirebasePush is the phone's,
 * which a debug build can stand in for (PushAddressStandIn).
 */
interface PushAddress {
    /** Firebase can run here: its settings were given at build time, and the phone has Google Play services. */
    val available: Boolean

    /** Starts Firebase if it isn't, and registers: its installation ID, or on older Play services a registration token; null when it can't. */
    suspend fun register(): String?

    /** Deletes Firebase's registration and installation ID: true once Google confirms both. */
    suspend fun delete(): Boolean
}

/**
 * A Pilot Light message as Firebase hands it, with no network call before anything shows:
 * `s`, a notification sealed to one of this phone's push keys, shows on its app's channel, and
 * nothing shows for one no key opens. `w`, a wake, runs the mailbox's work ([wake]), with `r`,
 * a sealed revocation record, when the wake carries one.
 */
class PushDelivery(
    private val keys: () -> List<PushKeys.AppKey>,
    private val sealing: Sealing,
    private val notices: Notices,
    private val seen: PushSeen,
    /** The app's notifications aren't turned off in its menu (PushRegistration.isOn). */
    private val isOn: (host: String) -> Boolean,
    /** Answers the relay's challenge for this phone's claim (PushRegistration.answerClaim). */
    private val answerClaim: suspend (challenge: String) -> Unit = {},
    /** The app node a host's key was made for (PushRegistration.pinnedNode), as its message opens. */
    private val node: (host: String) -> String? = { null },
    private val wake: suspend (record: ByteArray?) -> Unit,
) {
    suspend fun receive(data: Map<String, String>, now: Instant = Instant.now()) {
        // In the background as in front: a claim is answered whenever its challenge comes.
        data[PushRegistration.CLAIM_FIELD]?.let { answerClaim(it) }
        data["s"]?.let { show(it, now) }
        if (data["w"] != null) wake(data["r"]?.let { runCatching { Base64.getDecoder().decode(it) }.getOrNull() })
    }

    private suspend fun show(sealed: String, now: Instant) {
        // Keystore opens each key, off the main thread.
        val message = withContext(Dispatchers.IO) { PushRendering.open(sealed, keys(), sealing) } ?: return
        val channel = when (message.kind) {
            // Turned off in its menu: nothing shows, though its connector may not have heard yet.
            "app" -> PushChannels.app(message.host?.takeIf(isOn) ?: return)
            "down", "up" -> PushChannels.COMPUTERS
            "test" -> PushChannels.PILOT_LIGHT
            else -> return
        }
        if (!notices.enabled || !notices.allows(channel)) return
        // A computer's alert and its all-clear go under the computer's key, so the second replaces the first.
        val key = message.key?.takeIf { it.isNotEmpty() && (message.kind == "down" || message.kind == "up") }
        // FCM may hand them over out of order: the older one shows nothing.
        if (key != null && seen.superseded(key, message.at, now, allClear = message.kind == "up")) return
        // Another's message under the same ID neither replaces it nor comes quietly as seen: an app's is under its host.
        val id = "${message.host?.let(Discovery::normalizedHost) ?: message.kind} ${message.id}"
        val shown = PushPresentation.of(message, now, seen.note(id, message.at, message.until, now)) ?: return
        val app = message.kind == "app"
        // The test notification's tap opens Ovenlight alone.
        notices.post(channel, key ?: id, shown, sealed.takeIf { message.kind != "test" }, message.host?.takeIf { app }?.let(node))
        key?.let { seen.shown(it, message.at, now) }
    }
}
