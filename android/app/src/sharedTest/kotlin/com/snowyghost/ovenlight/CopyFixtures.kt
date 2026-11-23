package com.snowyghost.ovenlight

import java.time.Instant
import java.util.UUID
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

// Keep Warm copies as the connector makes them, for the JVM and device tests alike.

const val appHost = "recipes.tailabc123.ts.net"

class Answer(val path: String, val status: Int = 200, val headers: Map<String, String> = emptyMap(), val body: String)

fun sha(text: String) = CopyManifest.sha256(text.toByteArray())

/** A manifest as the connector writes it, for [answers], built for [person], with [maxAge] if given. */
fun manifest(answers: List<Answer>, made: String = "2026-10-11T14:02:07Z", person: String = "guest:p-sam", maxAge: JsonElement? = null): ByteArray {
    val entries = answers.map {
        JsonObject(
            mapOf(
                "path" to JsonPrimitive(it.path), "status" to JsonPrimitive(it.status),
                "headers" to JsonObject(it.headers.mapValues { (_, value) -> JsonPrimitive(value) }),
                "body" to JsonPrimitive(sha(it.body)), "size" to JsonPrimitive(it.body.toByteArray().size),
            ),
        )
    }
    val whoami = JsonObject(
        mapOf("role" to "guest", "user" to "Sam", "userId" to person, "app" to "recipes", "appName" to "Recipe Box", "owner" to "Riley")
            .mapValues { JsonPrimitive(it.value) },
    )
    val fields = mapOf("version" to JsonPrimitive(1), "made" to JsonPrimitive(made), "whoami" to whoami, "entries" to JsonArray(entries))
    return JsonObject(fields + listOfNotNull(maxAge?.let { "maxAge" to it })).toString().toByteArray()
}

/** Saves a copy of [answers] in [store], as the fetcher would, with [maxAge] if given, its files stamped with when they were written on java.time's clock. */
fun saveCopy(answers: List<Answer>, store: CopyStore, id: UUID = UUID.randomUUID(), fetched: Instant = Instant.now(), maxAge: JsonElement? = null): UUID {
    for (answer in answers) store.writeBody(answer.body.toByteArray(), sha(answer.body), id)
    store.commit(manifest(answers, maxAge = maxAge), fetched, id)
    store.directory(id).walk().forEach { it.setLastModified(Instant.now().toEpochMilli()) }
    return id
}

val recipeBox = listOf(
    Answer("/", headers = mapOf("Content-Type" to "text/html; charset=utf-8"), body = """<!doctype html><link rel="stylesheet" href="/style.css"><h1>Recipe Box</h1>"""),
    Answer("/style.css", headers = mapOf("Content-Type" to "text/css"), body = "h1 { color: rgb(1, 2, 3) }"),
    Answer(
        "/api/recipes?sort=new", headers = mapOf("Content-Type" to "application/json", "Content-Security-Policy" to "default-src 'self'"),
        body = """[{"name":"Soup"}]""",
    ),
    Answer("/old", status = 302, headers = mapOf("Location" to "/"), body = ""),
)
