package com.snowyghost.ovenlight

import android.content.Context
import java.io.File
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** What a share sheet gave Ovenlight: text and links only. */
class ShareItem private constructor(val title: String, val text: String, val url: String) {
    /** Whether there's anything to send: a title alone only labels text or a link. */
    val hasContent: Boolean get() = text.isNotEmpty() || url.isNotEmpty()

    override fun equals(other: Any?) = other is ShareItem && title == other.title && text == other.text && url == other.url

    override fun hashCode() = listOf(title, text, url).hashCode()

    companion object {
        /**
         * Each field keeps this much. It's past every size a share can be sent at
         * ([ShareTarget.maxBody]), so a cut item can't go out as if it were whole: it's too long.
         */
        const val maxFieldBytes = 65 * 1024

        // The prefix first: OkHttp reads "http:example.com" as a host too.
        private val webPrefix = Regex("^https?://[^/]", RegexOption.IGNORE_CASE)

        operator fun invoke(title: String = "", text: String = "", url: String = ""): ShareItem {
            // A text that is exactly one web URL is that URL, as many apps share a link.
            val cleanText = cleaned(text)
            val cleanURL = cleaned(url)
            val moves = cleanURL.isEmpty() && isWebURL(cleanText)
            return ShareItem(cleaned(title), if (moves) "" else cleanText, if (moves) cleanText else cleanURL)
        }

        /** An item as [ShareHandoff.write] stored it: cleaning it again would trim white space at a cut, and a cut text would read as whole. */
        fun stored(title: String, text: String, url: String) = ShareItem(title, text, url)

        fun isWebURL(text: String): Boolean =
            text.none(Char::isWhitespaceOrNewline) && webPrefix.containsMatchIn(text) && text.toHttpUrlOrNull() != null

        private fun cleaned(field: String): String {
            val trimmed = field.trimmingWhitespaceAndNewlines()
            val bytes = trimmed.encodeToByteArray()
            return if (bytes.size > maxFieldBytes) bytes.copyOf(maxFieldBytes).decodeToString() else trimmed
        }
    }
}

/**
 * The one file a share rests in between the share sheet and the picker: in the app's no-backup
 * folder, which device-to-device transfers and cloud backups both leave out. Writing replaces
 * it, so one item at most is ever at rest.
 */
class ShareHandoff(val directory: File) {
    constructor(context: Context) : this(File(context.noBackupFilesDir, "Share"))

    val file: File get() = File(directory, "item.json")

    fun write(item: ShareItem) {
        directory.mkdirs()
        val json = buildJsonObject {
            put("title", item.title)
            put("text", item.text)
            put("url", item.url)
        }
        SavedJSON.write(json.toString(), file)
    }

    fun read(): ShareItem? = runCatching {
        val json = ovenlightJSON.parseToJsonElement(file.readText()) as JsonObject
        ShareItem.stored(json.string("title") ?: "", json.string("text") ?: "", json.string("url") ?: "")
    }.getOrNull()

    /** The item and anything a write cut short left beside it. */
    fun delete() {
        directory.listFiles()?.forEach { it.delete() }
    }

    /**
     * Nothing on the phone can run on time, so a share goes the first time Ovenlight runs past
     * [maxAge], by each file's date.
     */
    fun sweep(now: Long = System.currentTimeMillis()) {
        directory.listFiles()?.forEach { if (now - it.lastModified() >= maxAge && it.lastModified() != 0L) it.delete() }
    }

    companion object {
        /** How long a share waits for the picker. */
        const val maxAge = 24 * 60 * 60 * 1000L
    }
}
