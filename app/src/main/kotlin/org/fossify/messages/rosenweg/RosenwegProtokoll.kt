package org.fossify.messages.rosenweg

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.time.Instant
import java.time.OffsetDateTime
import java.util.Base64
import kotlin.random.Random

/**
 * Rosenweg Messenger: reine Protokoll-Logik (ohne Android-Abhaengigkeiten, daher
 * per JVM-Unit-Test pruefbar). Massgeblich ist rosenweg-messenger/docs/protokoll.md.
 */

/** Adress-Praefix fuer Rosenweg-Teilnehmer/-Gespraeche in den Fossify-Tabellen. */
const val RW_ADRESSE = "rw:"

/** Absender einer Nachricht, deren Topic keine Absender-Ebene hat (Dienste/Sensoren). */
const val RW_SYSTEM_ABSENDER = "system"

/** Basis der negativen Thread-IDs: Thread = -(BASIS + Chat-Laufnummer). */
const val RW_THREAD_BASIS = 1_000_000_000_000L

/** Rosenweg-Threads haben negative IDs (SMS/MMS-Threads des Systems sind immer positiv). */
fun Long.isRosenwegThread() = this < 0

fun String.isRosenwegAdresse() = startsWith(RW_ADRESSE)

object RosenwegIds {
    fun threadId(chatSeq: Long): Long = -(RW_THREAD_BASIS + chatSeq)

    fun chatSeq(threadId: Long): Long = -threadId - RW_THREAD_BASIS

    /** Gespiegelte Fossify-Nachricht: ID = -(Zeilennummer im Rosenweg-Speicher). */
    fun nachrichtId(rowId: Long): Long = -rowId

    fun zeile(nachrichtId: Long): Long = -nachrichtId

    private const val BASE36 = "0123456789abcdefghijklmnopqrstuvwxyz"

    /** Wie die PWA: "c_<ms>_<6 Zeichen base36>". */
    fun neueClientMsgId(nowMs: Long = System.currentTimeMillis(), random: Random = Random.Default): String {
        val suffix = (1..6).map { BASE36[random.nextInt(BASE36.length)] }.joinToString("")
        return "c_${nowMs}_$suffix"
    }
}

private val json = Json { ignoreUnknownKeys = true; isLenient = true }

fun parseJson(text: String): JsonElement? = try {
    json.parseToJsonElement(text)
} catch (_: Exception) {
    null
}

// ── kleine Hilfen fuer lose typisierte JSON-Felder ──────────────────────

internal fun JsonObject.str(key: String): String? {
    val e = this[key] ?: return null
    if (e is JsonNull) return null
    return (e as? JsonPrimitive)?.contentOrNull
}

internal fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject

internal fun JsonObject.arr(key: String): JsonArray? = this[key] as? JsonArray

internal fun JsonObject.lng(key: String): Long? {
    val p = this[key] as? JsonPrimitive ?: return null
    if (p is JsonNull) return null
    return p.longOrNull ?: p.contentOrNull?.toDoubleOrNull()?.toLong()
}

internal fun JsonObject.bool(key: String): Boolean? = (this[key] as? JsonPrimitive)?.booleanOrNull

/** Zeitstempel: Zahl (ms oder s) oder ISO-Text (Postgres timestamptz). */
fun parseZeit(e: JsonElement?): Long? {
    val p = e as? JsonPrimitive ?: return null
    if (p is JsonNull) return null
    p.longOrNull?.let { return if (it < 100_000_000_000L) it * 1000 else it }
    val text = p.contentOrNull ?: return null
    text.toDoubleOrNull()?.let { val v = it.toLong(); return if (v < 100_000_000_000L) v * 1000 else v }
    return try {
        Instant.parse(text).toEpochMilli()
    } catch (_: Exception) {
        try {
            OffsetDateTime.parse(text).toInstant().toEpochMilli()
        } catch (_: Exception) {
            try {
                // Postgres-Textform "2026-11-24 10:00:00.123+00"
                OffsetDateTime.parse(text.replace(' ', 'T').replace(Regex("([+-]\\d\\d)$"), "$1:00"))
                    .toInstant().toEpochMilli()
            } catch (_: Exception) {
                null
            }
        }
    }
}

/** Benutzer-IDs immer als Text vergleichen; "42.0" aus einer JSON-Zahl → "42". */
fun normiereId(id: String): String {
    val t = id.trim()
    val d = t.toDoubleOrNull()
    return if (d != null && !t.contains('e', true) && d == Math.floor(d) && t.contains('.')) d.toLong().toString() else t
}

// ── JWT ─────────────────────────────────────────────────────────────────

data class JwtAngaben(
    /** immer als Text (das JWT kann die ID als Zahl tragen) */
    val sub: String?,
    val name: String?,
    /** eigenes Bild (data:-URL oder URL), falls das Anlage-Token eines traegt */
    val avatar: String?,
    val exp: Long?,
    val pubTopics: List<String>,
    val subTopics: List<String>,
    /** Gruppen aus dem Anlage-Token (technik/praesident = Verwaltung aller Chats) */
    val groups: List<String> = emptyList(),
)

/** Liest die Nutzlast eines JWT (ohne Pruefung der Signatur - das macht der Server). */
fun leseJwt(token: String): JwtAngaben? {
    val teile = token.split('.')
    if (teile.size < 2) return null
    val nutzlast = try {
        String(Base64.getUrlDecoder().decode(teile[1].trimEnd('=')), Charsets.UTF_8)
    } catch (_: Exception) {
        return null
    }
    val o = parseJson(nutzlast) as? JsonObject ?: return null
    fun liste(key: String) = o.arr(key)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull } ?: emptyList()
    return JwtAngaben(
        sub = o.str("sub")?.let { normiereId(it) },
        name = o.str("name")?.takeIf { it.isNotBlank() },
        avatar = (o.str("avatar") ?: o.str("avatar_url") ?: o.str("picture"))?.takeIf { it.isNotBlank() },
        exp = o.lng("exp"),
        pubTopics = liste("pub_topics"),
        subTopics = liste("sub_topics"),
        groups = liste("groups"),
    )
}

/**
 * Darf mit diesen pub_topics in das Gespraech geschrieben werden? Das JWT traegt
 * Praefixe (z.B. "group/grp-1"); geschrieben wird nach "<prefix>/msg/<uid>".
 */
fun darfSchreiben(pubTopics: List<String>, topicPrefix: String): Boolean =
    pubTopics.any { it == topicPrefix || topicPrefix.startsWith("$it/") || it.startsWith("$topicPrefix/msg") }

// ── Topics ──────────────────────────────────────────────────────────────

object RosenwegTopics {
    fun sendeTopic(topicPrefix: String, eigeneId: String) = "$topicPrefix/msg/$eigeneId"
    fun empfangsFilter(topicPrefix: String) = "$topicPrefix/msg/#"
    fun control(chatId: String) = "control/$chatId"
    fun presence(eigeneId: String) = "presence/$eigeneId"
    const val KRISE = "sys/crisis"

    /** Absender aus "<kind>/<conv>/msg/<senderId>"; ohne Absender-Ebene = System. */
    fun absenderAusTopic(topic: String): String {
        val teile = topic.split('/')
        return teile.getOrNull(3)?.takeIf { it.isNotEmpty() }?.let { normiereId(it) } ?: RW_SYSTEM_ABSENDER
    }

    /** "<kind>/<conv>/msg[/...]" → Paar (topicPrefix, convId), sonst null. */
    fun nachrichtTopic(topic: String): Pair<String, String>? {
        val teile = topic.split('/')
        if (teile.size < 3 || teile[2] != "msg") return null
        if (teile[0] !in setOf("group", "dm", "bcast")) return null
        return "${teile[0]}/${teile[1]}" to teile[1]
    }
}

// ── Nachrichten ─────────────────────────────────────────────────────────

/** Eine Nachricht, wie sie live (MQTT) oder aus /api/history ankommt. */
data class RwNachrichtDaten(
    val serverId: Long?,
    val clientMsgId: String?,
    val senderId: String,
    val body: String?,
    val ciphertext: String?,
    val ts: Long,
    val editedAt: Long? = null,
    val deleted: Boolean = false,
    val replyPreview: String? = null,
    /** replyTo.senderId / replyTo.clientMsgId der zitierten Nachricht */
    val replyAbsender: String? = null,
    val replyClientMsgId: String? = null,
    val mediaName: String? = null,
    /** Medien-Beschreibung als JSON (Gruppe: payload.media; DM: aus RWMEDIA1 im Klartext) */
    val mediaJson: String? = null,
    /** DM: entschluesselter Klartext genau wie gesendet (inkl. RWMEDIA1-Marke) */
    val plain: String? = null,
    val priority: String? = null,
    val clear: Boolean = false,
    /** emoji → Benutzer-IDs */
    val reactions: Map<String, List<String>> = emptyMap(),
    /** nur eigene Nachrichten im Verlauf: "receipt":{"delivered":n,"read":n,"of":m} */
    val quittung: RwQuittungZahlen? = null,
)

data class RwQuittungZahlen(val zugestellt: Int, val gelesen: Int, val von: Int)

/** Live-Nachricht; Absender kommt aus dem Topic, nie aus payload.senderId. */
fun parseLiveNachricht(topic: String, payload: String, jetztMs: Long = System.currentTimeMillis()): RwNachrichtDaten? {
    val o = parseJson(payload) as? JsonObject ?: return null
    return RwNachrichtDaten(
        serverId = null,
        clientMsgId = o.str("clientMsgId") ?: o.str("id"),
        senderId = RosenwegTopics.absenderAusTopic(topic),
        body = o.str("body"),
        ciphertext = (o["ciphertext"] ?: o["bundle"])?.takeIf { it !is JsonNull }?.toString(),
        ts = parseZeit(o["ts"]) ?: jetztMs,
        replyPreview = o.obj("replyTo")?.str("preview"),
        replyAbsender = o.obj("replyTo")?.str("senderId")?.let { normiereId(it) },
        replyClientMsgId = o.obj("replyTo")?.str("clientMsgId"),
        mediaName = o.obj("media")?.let { medienName(it) },
        mediaJson = o.obj("media")?.toString(),
        priority = o.str("priority"),
        clear = o.bool("clear") == true,
    )
}

/** Eine Verlaufsseite (neueste zuerst angefragt, aufsteigend geliefert) und ob noch aeltere existieren. */
data class RwVerlaufSeite(val nachrichten: List<RwNachrichtDaten>, val hatAelteres: Boolean)

fun parseVerlaufSeite(text: String): RwVerlaufSeite {
    val hat = (parseJson(text) as? JsonObject)?.bool("hasMore") == true
    return RwVerlaufSeite(parseVerlauf(text), hat)
}

fun parseVerlauf(text: String): List<RwNachrichtDaten> {
    val o = parseJson(text) as? JsonObject ?: return emptyList()
    return o.arr("messages")?.mapNotNull { e ->
        val m = e as? JsonObject ?: return@mapNotNull null
        val reactions = LinkedHashMap<String, List<String>>()
        m.arr("reactions")?.forEach { r ->
            val ro = r as? JsonObject ?: return@forEach
            val emoji = ro.str("emoji") ?: return@forEach
            reactions[emoji] = ro.arr("users")?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.let { u -> normiereId(u) } } ?: emptyList()
        }
        val replyTo = m["reply_to"]
        val replyObj = when (replyTo) {
            is JsonObject -> replyTo
            is JsonPrimitive -> replyTo.contentOrNull?.let { parseJson(it) as? JsonObject }
            else -> null
        }
        val media = when (val me = m["media"]) {
            is JsonObject -> me
            is JsonPrimitive -> me.contentOrNull?.let { parseJson(it) as? JsonObject }
            else -> null
        }
        val ct = m["ciphertext"]
        RwNachrichtDaten(
            serverId = m.lng("id"),
            clientMsgId = m.str("client_msg_id"),
            senderId = m.str("sender_id")?.let { normiereId(it) } ?: RW_SYSTEM_ABSENDER,
            body = m.str("body"),
            ciphertext = ct?.takeIf { it !is JsonNull }?.let { if (it is JsonPrimitive) it.contentOrNull else it.toString() },
            ts = parseZeit(m["created_at"]) ?: 0L,
            editedAt = parseZeit(m["edited_at"]),
            deleted = m.bool("deleted") == true || (m["deleted_at"]?.let { it !is JsonNull } ?: false),
            replyPreview = replyObj?.str("preview"),
            replyAbsender = replyObj?.str("senderId")?.let { normiereId(it) },
            replyClientMsgId = replyObj?.str("clientMsgId"),
            mediaName = media?.let { medienName(it) },
            mediaJson = media?.toString(),
            reactions = reactions,
            priority = m.str("priority"),
            clear = m.bool("clear") == true,
            quittung = m.obj("receipt")?.let { q ->
                RwQuittungZahlen(
                    (q.lng("delivered") ?: 0).toInt(),
                    (q.lng("read") ?: 0).toInt(),
                    (q.lng("of") ?: 0).toInt(),
                )
            },
        )
    } ?: emptyList()
}

/** Nutzlast einer ausgehenden Text-Nachricht (Gruppe/Ankuendigung). */
fun medienName(m: JsonObject): String = m.str("filename") ?: if (m.str("mtype") == "image") "Bild" else "Datei"

fun medienNameAusJson(json: String?): String? = (json?.let { parseJson(it) } as? JsonObject)?.let { medienName(it) }

/** Nutzlast einer ausgehenden DM: nur das E2E-Buendel (nie Klartext). */
fun baueAusgehendDm(senderId: String, clientMsgId: String, ts: Long, buendel: String, replyTo: String? = null): String =
    buildJsonObject {
        put("senderId", senderId)
        put("clientMsgId", clientMsgId)
        put("ts", ts)
        put("ciphertext", parseJson(buendel) ?: throw IllegalArgumentException("Buendel kein JSON"))
        replyTo?.let { parseJson(it) }?.let { put("replyTo", it) }
    }.toString()

fun baueAusgehend(senderId: String, clientMsgId: String, ts: Long, body: String, replyTo: String? = null, media: String? = null): String =
    buildJsonObject {
        put("senderId", senderId)
        put("clientMsgId", clientMsgId)
        put("ts", ts)
        put("body", body)
        replyTo?.let { parseJson(it) }?.let { put("replyTo", it) }
        media?.let { parseJson(it) }?.let { put("media", it) }
    }.toString()

/**
 * replyTo wie die PWA: {clientMsgId, senderId, preview}. In DMs darf der Server den
 * zitierten Text nicht sehen → neutrale Vorschau "Antwort".
 */
fun baueReplyTo(clientMsgId: String, senderId: String, vorschau: String, istDm: Boolean): String =
    buildJsonObject {
        put("clientMsgId", clientMsgId)
        put("senderId", senderId)
        put("preview", if (istDm) "Antwort" else vorschau.take(120))
    }.toString()

fun bauePresence(online: Boolean, ts: Long = System.currentTimeMillis()): String =
    buildJsonObject {
        put("online", online)
        put("ts", ts)
    }.toString()

// ── Gespraeche / Verzeichnis ────────────────────────────────────────────

data class RwGespraechDaten(
    val id: String,
    val kind: String,
    val title: String?,
    val topicPrefix: String,
    val metadata: String?,
    val role: String?,
    val participants: List<String>,
    val updatedAt: Long?,
    /** eigenes Gruppen-/Kanal-Logo (metadata.avatar, data:-URL) */
    val avatar: String? = null,
    /** Gelesen-Stand ueber alle Geraete */
    val unread: Int? = null,
    val lastReadMsgId: Long? = null,
)

fun parseGespraeche(text: String): List<RwGespraechDaten> {
    val o = parseJson(text) as? JsonObject ?: return emptyList()
    return o.arr("conversations")?.mapNotNull { e ->
        val c = e as? JsonObject ?: return@mapNotNull null
        val id = c.str("id") ?: return@mapNotNull null
        val kind = c.str("kind") ?: "group"
        val meta = when (val me = c["metadata"]) {
            is JsonObject -> me
            is JsonPrimitive -> me.contentOrNull?.let { parseJson(it) as? JsonObject }
            else -> null
        }
        RwGespraechDaten(
            id = id,
            kind = kind,
            title = c.str("title")?.takeIf { it.isNotBlank() },
            topicPrefix = c.str("topic_prefix") ?: "$kind/$id",
            metadata = meta?.let {
                // Avatar (data:-URL, bis 400 kB) nicht mitspeichern
                JsonObject(it.filterKeys { k -> k != "avatar" }).toString()
            },
            role = c.str("role"),
            participants = meta?.arr("participants")?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.let { p -> normiereId(p) } } ?: emptyList(),
            updatedAt = parseZeit(c["updated_at"]),
            avatar = meta?.str("avatar")?.takeIf { it.isNotBlank() },
            unread = c.lng("unread")?.toInt(),
            lastReadMsgId = c.lng("last_read_msg_id"),
        )
    } ?: emptyList()
}

data class RwPerson(val name: String, val avatar: String?)

fun parseVerzeichnis(text: String): Map<String, RwPerson> {
    val o = parseJson(text) as? JsonObject ?: return emptyMap()
    val result = LinkedHashMap<String, RwPerson>()
    o.arr("users")?.forEach { e ->
        val u = e as? JsonObject ?: return@forEach
        val id = u.str("id")?.let { normiereId(it) } ?: return@forEach
        result[id] = RwPerson(u.str("name") ?: u.str("email") ?: id, u.str("avatar")?.takeIf { it.isNotBlank() })
    }
    return result
}

fun parseMitglieder(text: String): List<String> {
    val o = parseJson(text) as? JsonObject ?: return emptyList()
    return o.arr("members")?.mapNotNull { (it as? JsonObject)?.str("userId")?.let { u -> normiereId(u) } } ?: emptyList()
}

// ── control/<conv> ──────────────────────────────────────────────────────

sealed class RwSteuerung {
    data class Reaktion(val clientMsgId: String, val userId: String, val emoji: String, val entfernen: Boolean) : RwSteuerung()
    data class Loeschen(val clientMsgId: String) : RwSteuerung()
    data class Bearbeiten(val clientMsgId: String, val body: String, val editedAt: Long) : RwSteuerung()
    data class Gruppe(val action: String?, val title: String?) : RwSteuerung()
}

fun parseSteuerung(payload: String, jetztMs: Long = System.currentTimeMillis()): RwSteuerung? {
    val o = parseJson(payload) as? JsonObject ?: return null
    return when (o.str("type")) {
        "reaction" -> {
            val id = o.str("clientMsgId") ?: return null
            val user = o.str("userId")?.let { normiereId(it) } ?: return null
            val emoji = o.str("emoji") ?: return null
            RwSteuerung.Reaktion(id, user, emoji, o.str("op") == "remove")
        }
        "delete" -> RwSteuerung.Loeschen(o.str("clientMsgId") ?: return null)
        "edit" -> RwSteuerung.Bearbeiten(
            o.str("clientMsgId") ?: return null,
            o.str("body") ?: return null,
            parseZeit(o["editedAt"]) ?: jetztMs
        )
        "group" -> RwSteuerung.Gruppe(o.str("action"), o.str("title"))
        else -> null
    }
}

// ── Reaktionen als JSON im Speicher ─────────────────────────────────────

fun reaktionenZuJson(r: Map<String, List<String>>): String =
    JsonObject(r.mapValues { (_, users) -> JsonArray(users.map { JsonPrimitive(it) }) }).toString()

fun reaktionenAusJson(text: String?): Map<String, List<String>> {
    if (text.isNullOrBlank()) return emptyMap()
    val o = parseJson(text) as? JsonObject ?: return emptyMap()
    return o.mapValues { (_, v) -> (v as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull } ?: emptyList() }
        .filterValues { it.isNotEmpty() }
}

fun wendeReaktionAn(r: Map<String, List<String>>, userId: String, emoji: String, entfernen: Boolean): Map<String, List<String>> {
    val neu = LinkedHashMap(r)
    val users = (neu[emoji] ?: emptyList()).filter { it != userId }.toMutableList()
    if (!entfernen) users.add(userId)
    if (users.isEmpty()) neu.remove(emoji) else neu[emoji] = users
    return neu
}

// ── Anzeige-Text der gespiegelten Fossify-Nachricht ─────────────────────

/** U+2063 (unsichtbares Trennzeichen) vor dem Reaktions-Chip im gespiegelten Text */
const val RW_REAKTION_MARKE = "\u2063"

/** Zitat-Zeile am Anfang: "↪ Name: Text\n" */
const val RW_ZITAT_MARKE = "↪ "

/** WhatsApp-Art: bis zu 3 Emojis (haeufigste zuerst), dahinter die Gesamtzahl ab 2 */
fun reaktionsChip(r: Map<String, List<String>>): String? {
    val n = r.values.sumOf { it.size }
    if (n == 0) return null
    val emojis = r.entries.sortedByDescending { it.value.size }.take(3).joinToString(" ") { it.key }
    return if (n > 1) "$emojis $n" else emojis
}

/** Anzeige-Text zerlegen: (Zitat-Name, Zitat-Text) oder null, eigentlicher Text, Reaktions-Chip */
data class RwTeile(val zitatName: String?, val zitatText: String?, val text: String, val reaktionen: String?)

fun zerlegeAnzeige(body: String): RwTeile {
    var rest = body
    val reaktionen = rest.substringAfter(RW_REAKTION_MARKE, "").takeIf { it.isNotEmpty() }
    rest = rest.substringBefore(RW_REAKTION_MARKE)
    if (rest.startsWith(RW_ZITAT_MARKE) && rest.contains('\n')) {
        val zeile = rest.substring(RW_ZITAT_MARKE.length, rest.indexOf('\n'))
        val text = rest.substring(rest.indexOf('\n') + 1)
        val name = zeile.substringBefore(": ", "").takeIf { it.isNotEmpty() }
        val zitat = if (name != null) zeile.substringAfter(": ") else zeile
        return RwTeile(name, zitat, text, reaktionen)
    }
    return RwTeile(null, null, rest, reaktionen)
}

/** fuer Gespraechsliste/Ausschnitt: ohne Zitat-Zeile und Reaktionen */
fun ausschnitt(body: String): String = zerlegeAnzeige(body).text

const val RW_TEXT_VERSCHLUESSELT = "🔒 Vor der Anmeldung an diesem Gerät verschlüsselt"
const val RW_TEXT_GELOESCHT = "🚫 Nachricht gelöscht"

fun anzeigeText(
    body: String?,
    ciphertext: String?,
    deleted: Boolean,
    editedAt: Long?,
    replyPreview: String?,
    mediaName: String?,
    reactions: Map<String, List<String>>,
): String {
    if (deleted) return RW_TEXT_GELOESCHT
    val sb = StringBuilder()
    if (!replyPreview.isNullOrBlank()) sb.append(RW_ZITAT_MARKE).append(replyPreview.replace('\n', ' ').take(90)).append('\n')
    when {
        body != null -> sb.append(body)
        ciphertext != null -> sb.append(RW_TEXT_VERSCHLUESSELT)
    }
    if (mediaName != null) {
        if (sb.isNotEmpty() && !sb.endsWith('\n')) sb.append('\n')
        sb.append("📎 ").append(mediaName)
    }
    if (editedAt != null) sb.append(" (bearbeitet)")
    // Reaktionen hinter einer unsichtbaren Marke: der Thread zeigt sie als Chip
    // unter der Sprechblase, Liste/Ausschnitt lassen sie weg
    reaktionsChip(reactions)?.let { sb.append(RW_REAKTION_MARKE).append(it) }
    return sb.toString()
}

// ── Quittungen (WhatsApp-Haken) ─────────────────────────────────────────

/** WhatsApp-Blau fuer "gelesen" */
const val RW_HAKEN_BLAU = 0xFF34B7F1.toInt()

object RwQuittung {
    const val ZUGESTELLT = 1
    const val GELESEN = 2

    fun topic(chatId: String, eigeneId: String) = "receipt/$chatId/$eigeneId"
    fun filter(chatId: String) = "receipt/$chatId/#"

    fun nutzlast(clientMsgId: String, stufe: Int, ts: Long = System.currentTimeMillis()): String =
        buildJsonObject {
            put("msgId", clientMsgId)
            put("state", if (stufe >= GELESEN) "read" else "delivered")
            put("ts", ts)
        }.toString()

    data class Eingang(val chatId: String, val userId: String, val clientMsgId: String, val stufe: Int)

    /** "receipt/<conv>/<uid>" + {"msgId","state"} → Eingang (Absender = letzte Topic-Ebene) */
    fun parse(topic: String, payload: String): Eingang? {
        val teile = topic.split('/')
        if (teile.size < 3 || teile[0] != "receipt") return null
        val o = parseJson(payload) as? JsonObject ?: return null
        val msgId = o.str("msgId") ?: return null
        val stufe = when (o.str("state")) {
            "read" -> GELESEN
            "delivered" -> ZUGESTELLT
            else -> return null
        }
        return Eingang(teile[1], normiereId(teile[2]), msgId, stufe)
    }

    /** Haken-Stufe einer eigenen, gespeicherten Nachricht: 1 = gespeichert, 2 = zugestellt, 3 = gelesen */
    fun haken(zugestellt: Int, gelesen: Int, von: Int): Int = when {
        von <= 0 -> HAKEN_GESPEICHERT
        gelesen >= von -> HAKEN_GELESEN
        zugestellt >= von -> HAKEN_ZUGESTELLT
        else -> HAKEN_GESPEICHERT
    }

    // Message.status-Werte der gespiegelten eigenen Rosenweg-Nachrichten (SMS nutzt sie nie)
    const val HAKEN_GESPEICHERT = 1001
    const val HAKEN_ZUGESTELLT = 1002
    const val HAKEN_GELESEN = 1003
}

// ── Geraete / Schluessel / Verlauf fuer neue Geraete ────────────────────

data class RwGeraet(val deviceId: String, val pubkey: String, val lastSeen: Long?, val addedAt: Long? = null)

/**
 * Je Geraete-ID genau ein Schluessel: der neueste nach added_at (bei fehlendem
 * added_at gilt der spaetere in der Antwort). Nach einer Neuanmeldung auf einem
 * geteilten Telefon hat das Geraet dieselbe ID, aber einen neuen Schluessel.
 */
fun neuesteJeGeraet(liste: List<RwGeraet>): List<RwGeraet> =
    liste.withIndex()
        .groupBy { it.value.deviceId }
        .map { (_, eintraege) -> eintraege.maxWith(compareBy<IndexedValue<RwGeraet>>({ it.value.addedAt ?: Long.MIN_VALUE }, { it.index })).value }

/** GET /api/keys/:uid → Geraete mit ecdh-p256-Schluessel (ohne widerrufene) */
fun parseSchluessel(text: String): List<RwGeraet> {
    val o = parseJson(text) as? JsonObject ?: return emptyList()
    return o.arr("keys")?.mapNotNull { e ->
        val k = e as? JsonObject ?: return@mapNotNull null
        if (k["revoked_at"]?.let { it !is kotlinx.serialization.json.JsonNull } == true) return@mapNotNull null
        val alg = k.str("alg")
        if (alg != null && alg != RwKrypto.ALG) return@mapNotNull null
        RwGeraet(k.str("device_id") ?: return@mapNotNull null, k.str("pubkey") ?: return@mapNotNull null, parseZeit(k["last_seen"]), parseZeit(k["added_at"]))
    }?.let { neuesteJeGeraet(it) } ?: emptyList()
}

/** GET /api/link/devices → eigene Geraete */
fun parseEigeneGeraete(text: String): List<RwGeraet> {
    val o = parseJson(text) as? JsonObject ?: return emptyList()
    return o.arr("devices")?.mapNotNull { e ->
        val d = e as? JsonObject ?: return@mapNotNull null
        RwGeraet(d.str("deviceId") ?: return@mapNotNull null, d.str("pubkey") ?: return@mapNotNull null, parseZeit(d["lastSeen"]), parseZeit(d["addedAt"]))
    }?.let { neuesteJeGeraet(it) } ?: emptyList()
}

data class RwBackfillEintrag(val convId: String, val origMsgId: Long, val ciphertext: String)

/** GET /api/link/backfill → Eintraege (Buendel als JSON-Text) */
fun parseBackfill(text: String): List<RwBackfillEintrag> {
    val o = parseJson(text) as? JsonObject ?: return emptyList()
    return o.arr("entries")?.mapNotNull { e ->
        val b = e as? JsonObject ?: return@mapNotNull null
        val ct = b["ciphertext"] ?: return@mapNotNull null
        val buendel = if (ct is JsonPrimitive) ct.contentOrNull ?: return@mapNotNull null else ct.toString()
        RwBackfillEintrag(b.str("convId") ?: return@mapNotNull null, b.lng("origMsgId") ?: return@mapNotNull null, buendel)
    } ?: emptyList()
}

// ── inbox/<uid> ─────────────────────────────────────────────────────────

sealed class RwInbox {
    /** Gespraech neu/entfernt/Mitglieder → Token + Liste neu, neu verbinden */
    object Gespraeche : RwInbox()

    /** auf einem anderen Geraet gelesen → nur ungelesen zuruecksetzen */
    data class Gelesen(val convId: String, val lastReadMsgId: Long?) : RwInbox()

    /** Ein neues Geraet/ein neuer Schluessel dieser Person fragt nach Verlauf → bestaetigen oder ablehnen */
    data class VerlaufAnfrage(val anfrage: RwVerlaufAnfrage) : RwInbox()

    /** Entscheid ueber eine Verlaufsanfrage: confirmed | denied | expired */
    data class VerlaufEntscheid(val entscheid: String, val anfrage: RwVerlaufAnfrage) : RwInbox()
}

/** Verlaufsanfrage eines Geraets; label ist bereinigt (RwText.sicher). Fingerprint IMMER lokal aus pubkey berechnen. */
data class RwVerlaufAnfrage(
    val id: String,
    val geraeteId: String,
    val label: String?,
    val pubkey: String,
    val erstelltMs: Long,
    val status: String,
)

/** Ergebnis von POST /api/link/requests: status none | open | confirmed */
data class RwAnfrageErgebnis(val status: String, val anfrage: RwVerlaufAnfrage?)

/** Kurzform des Schluessel-Fingerabdrucks: SHA-256 des rohen Schluessels, 16 Hex in 4er-Gruppen (wie Server/PWA). */
object RwFingerprint {
    private const val FP_HEX = 16
    private const val FP_GRUPPE = 4

    fun kurz(pubkeyB64: String): String {
        val h = java.security.MessageDigest.getInstance("SHA-256").digest(Base64.getDecoder().decode(pubkeyB64))
            .joinToString("") { "%02X".format(it) }.substring(0, FP_HEX)
        return h.chunked(FP_GRUPPE).joinToString(" ")
    }

    /** Zu signierender Text einer Entscheidung (identisch zu message-store/history.js) */
    fun entscheidText(anfrageId: String, entscheid: String, nonce: String, fingerprint: String, geraeteId: String) =
        listOf("rw-history-decision-v1", anfrageId, entscheid, nonce, fingerprint, geraeteId).joinToString("|")
}

/**
 * Beweis des Besitzes des E2E-Geraeteschluessels beim nachtraeglichen Hinterlegen des Signaturschluessels
 * (identisch zu message-store/history.js): key = HKDF-SHA256(shared, salt = nonce, info = "rw-sig-bind-key-v1"),
 * mac = HMAC-SHA256(key, "rw-sig-bind-v1|<deviceId>|<sigPubkey>|<nonce>") in Base64.
 */
object RwSigBind {
    fun beweis(shared: ByteArray, nonce: String, geraeteId: String, sigPubkey: String): String {
        val key = RwKrypto.hkdf(
            shared, nonce.toByteArray(Charsets.UTF_8), "rw-sig-bind-key-v1".toByteArray(Charsets.UTF_8)
        )
        val mac = javax.crypto.Mac.getInstance("HmacSHA256")
        mac.init(javax.crypto.spec.SecretKeySpec(key, "HmacSHA256"))
        val text = "rw-sig-bind-v1|$geraeteId|$sigPubkey|$nonce"
        return RwKrypto.b64(mac.doFinal(text.toByteArray(Charsets.UTF_8)))
    }
}

/** Anzeigetext aus Fremdeingabe (z. B. Geraetename): Steuer-, Format- (Bidi), Zeilentrenner-Zeichen raus, kuerzen. */
object RwText {
    private val VERBOTENE_TYPEN = setOf(
        Character.CONTROL.toInt(), Character.FORMAT.toInt(),
        Character.LINE_SEPARATOR.toInt(), Character.PARAGRAPH_SEPARATOR.toInt(),
    )

    fun sicher(text: String?, max: Int = 40): String? {
        if (text == null) return null
        val sb = StringBuilder()
        var n = 0
        var i = 0
        while (i < text.length && n < max) {
            val cp = text.codePointAt(i)
            i += Character.charCount(cp)
            if (Character.getType(cp) in VERBOTENE_TYPEN) continue
            sb.appendCodePoint(cp)
            n++
        }
        return sb.toString().trim().ifEmpty { null }
    }
}

private fun zeitOderNull(iso: String): Long? = try {
    Instant.parse(iso).toEpochMilli()
} catch (_: java.time.format.DateTimeParseException) {
    null
}

fun parseVerlaufAnfrage(o: JsonObject): RwVerlaufAnfrage? {
    val id = o.str("id") ?: return null
    val geraet = o.str("deviceId") ?: return null
    return RwVerlaufAnfrage(
        id = id,
        geraeteId = geraet,
        label = RwText.sicher(o.str("label")),
        pubkey = o.str("pubkey") ?: return null,
        erstelltMs = o.str("createdAt")?.let { zeitOderNull(it) } ?: 0L,
        status = o.str("status") ?: "open",
    )
}

fun parseAnfrageErgebnis(text: String): RwAnfrageErgebnis {
    val o = parseJson(text) as? JsonObject ?: return RwAnfrageErgebnis("none", null)
    return RwAnfrageErgebnis(o.str("status") ?: "none", (o["request"] as? JsonObject)?.let { parseVerlaufAnfrage(it) })
}

fun parseOffeneAnfragen(text: String): List<RwVerlaufAnfrage> =
    ((parseJson(text) as? JsonObject)?.arr("requests") ?: emptyList())
        .mapNotNull { (it as? JsonObject)?.let(::parseVerlaufAnfrage) }

fun parseInbox(payload: String): RwInbox {
    val o = parseJson(payload) as? JsonObject ?: return RwInbox.Gespraeche
    return when (o.str("type")) {
        "read" -> o.str("convId")?.let { RwInbox.Gelesen(it, o.lng("lastReadMsgId")) } ?: RwInbox.Gespraeche
        "history-request" -> parseVerlaufAnfrage(o)?.let { RwInbox.VerlaufAnfrage(it) } ?: RwInbox.Gespraeche
        "history-decided" -> parseVerlaufAnfrage(o)?.let { RwInbox.VerlaufEntscheid(o.str("decision") ?: "", it) }
            ?: RwInbox.Gespraeche
        else -> RwInbox.Gespraeche
    }
}
