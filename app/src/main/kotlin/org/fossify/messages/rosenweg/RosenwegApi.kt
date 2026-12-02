package org.fossify.messages.rosenweg

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/** REST am message-store (chat.rosenweg4303.ch/api/...), blockierend. */
class RosenwegApi(private val konto: RosenwegKonto) {

    class HttpFehler(val code: Int, msg: String, val serverText: String? = null) : IOException(msg)

    /** benutzername: vom message-store genannter Broker-Name (msg-<uid>, eigenes Handy msg-<uid>-z<mz>) */
    data class MqttZugang(val token: String, val expiresInSek: Long, val angaben: JwtAngaben?, val benutzername: String? = null)

    fun mqttToken(deviceId: String): MqttZugang {
        val antwort = anfrage("POST", "/api/token", buildJsonObject { put("deviceId", deviceId) }.toString())
        val o = parseJson(antwort) as? JsonObject ?: throw IOException("token: keine JSON-Antwort")
        val token = o.str("token") ?: throw IOException("token: fehlt")
        return MqttZugang(token, o.lng("expiresIn") ?: 3600L, leseJwt(token), o.str("mqttUsername")?.takeIf { it.startsWith("msg-") })
    }

    fun gespraeche(): List<RwGespraechDaten> = parseGespraeche(anfrage("GET", "/api/conversations"))

    fun verlauf(chatId: String, since: Long, limit: Int = 500): List<RwNachrichtDaten> {
        val q = if (since > 0) "?since=$since&limit=$limit" else "?limit=$limit"
        return parseVerlauf(anfrage("GET", "/api/history/${enc(chatId)}$q"))
    }

    /** Neueste Seite (before = null) bzw. die Seite direkt vor Server-ID `before`; aufsteigend sortiert. */
    fun verlaufSeite(chatId: String, before: Long?, limit: Int = 100): RwVerlaufSeite {
        val q = if (before != null && before > 0) "?before=$before&limit=$limit" else "?order=desc&limit=$limit"
        return parseVerlaufSeite(anfrage("GET", "/api/history/${enc(chatId)}$q"))
    }

    /** Neues Geraet/neuer Schluessel: Verlauf bei den anderen Geraeten dieser Person anfragen (429 = zu oft). */
    fun verlaufAnfragen(deviceId: String): RwAnfrageErgebnis =
        parseAnfrageErgebnis(
            anfrage("POST", "/api/link/requests", buildJsonObject { put("deviceId", deviceId) }.toString())
        )

    /** Offene Anfragen anderer Geraete (nur fuer ein vertrauenswuerdiges eigenes Geraet). */
    fun offeneAnfragen(deviceId: String): List<RwVerlaufAnfrage> =
        parseOffeneAnfragen(anfrage("GET", "/api/link/requests?deviceId=${enc(deviceId)}"))

    /** Einmal-Nonce fuer eine Entscheidung (Besitzbeweis des bestaetigenden Geraets). */
    fun anfrageChallenge(id: String, deviceId: String): String {
        val body = buildJsonObject { put("deviceId", deviceId) }.toString()
        val antwort = anfrage("POST", "/api/link/requests/${enc(id)}/challenge", body)
        val o = parseJson(antwort) as? JsonObject
        return o?.str("nonce") ?: throw IOException("nonce: fehlt")
    }

    /** signatur = ECDSA (DER, Base64) ueber RwFingerprint.entscheidText(...) */
    fun anfrageEntscheiden(id: String, deviceId: String, bestaetigen: Boolean, nonce: String, signatur: String) {
        anfrage("POST", "/api/link/requests/${enc(id)}/decision", buildJsonObject {
            put("deviceId", deviceId)
            put("decision", if (bestaetigen) "confirm" else "deny")
            put("nonce", nonce)
            put("signature", signatur)
            put("sigFormat", "der")
        }.toString())
    }

    fun verzeichnis(): Map<String, RwPerson> = parseVerzeichnis(anfrage("GET", "/api/directory"))

    fun mitglieder(chatId: String): List<String> = parseMitglieder(anfrage("GET", "/api/conversations/${enc(chatId)}/members"))

    /** Geraet + oeffentlichen Schluessel registrieren (idempotent, setzt last_seen). */
    fun registriereGeraet(
        deviceId: String,
        label: String,
        pubkey: String,
        sigPubkey: String,
        bind: Pair<String, String>? = null
    ): Boolean {
        val antwort = anfrage("POST", "/api/devices", buildJsonObject {
            put("deviceId", deviceId)
            put("label", label)
            put("pubkey", pubkey)
            put("sigPubkey", sigPubkey)
            put("alg", RwKrypto.ALG)
            bind?.let { (nonce, mac) -> put("bind", buildJsonObject { put("nonce", nonce); put("mac", mac) }) }
        }.toString())
        // true: der Server verlangt den Besitzbeweis des E2E-Schluessels, bevor er den Signaturschluessel uebernimmt
        return (parseJson(antwort) as? JsonObject)?.str("sigBind") == "required"
    }

    /** Challenge fuer den Besitzbeweis: (nonce, ephemerer oeffentlicher Schluessel roh Base64) */
    fun sigBindChallenge(deviceId: String): Pair<String, String> {
        val body = buildJsonObject { put("deviceId", deviceId) }.toString()
        val o = parseJson(anfrage("POST", "/api/devices/sig-bind/challenge", body)) as? JsonObject
        val nonce = o?.str("nonce") ?: throw IOException("nonce: fehlt")
        val eph = o.str("ephPub") ?: throw IOException("ephPub: fehlt")
        return nonce to eph
    }

    fun schluessel(userId: String): List<RwGeraet> = parseSchluessel(anfrage("GET", "/api/keys/${enc(userId)}"))

    fun eigeneGeraete(): List<RwGeraet> = parseEigeneGeraete(anfrage("GET", "/api/link/devices"))

    /** Liest UND loescht (serverseitig) den fuer dieses Geraet hinterlegten Verlauf. */
    fun backfillHolen(deviceId: String): List<RwBackfillEintrag> =
        parseBackfill(anfrage("GET", "/api/link/backfill?deviceId=${enc(deviceId)}"))

    /** entriesJson = JSON-Liste [{convId, origMsgId, senderId, createdAt, ciphertext}] */
    fun backfillSenden(zielGeraet: String, zielSchluessel: String, entriesJson: String) {
        val geraet = kotlinx.serialization.json.JsonPrimitive(zielGeraet)
        val schluessel = kotlinx.serialization.json.JsonPrimitive(zielSchluessel)
        val body = """{"targetDeviceId":$geraet,"targetPubkey":$schluessel,"entries":$entriesJson}"""
        anfrage("POST", "/api/link/backfill", body)
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

    /** Gelesen-Stand ueber alle Geraete: last_read auf die neueste Nachricht */
    fun gelesen(chatId: String) {
        anfrage("POST", "/api/conversations/${enc(chatId)}/read")
    }

    // ── Medien ───────────────────────────────────────────────────────────

    fun medienLaden(mediaId: String): ByteArray {
        val anfrage = Request.Builder()
            .url(konto.server + "/api/media/${enc(mediaId)}")
            .header("Authorization", "Bearer ${konto.token}")
            .build()
        langsam.newCall(anfrage).execute().use { r ->
            if (!r.isSuccessful) throw HttpFehler(r.code, "GET media → HTTP ${r.code}")
            return r.body?.bytes() ?: ByteArray(0)
        }
    }

    /** POST /api/media/:conv (Rohdaten), Rueckgabe mediaId */
    fun medienHochladen(chatId: String, daten: ByteArray, filename: String, mime: String, verschluesselt: Boolean): String {
        val anfrage = Request.Builder()
            .url(konto.server + "/api/media/${enc(chatId)}")
            .header("Authorization", "Bearer ${konto.token}")
            .header("X-Filename", enc(filename))
            .header("X-Mime", mime)
            .header("X-Encrypted", if (verschluesselt) "1" else "0")
            .post(daten.toRequestBody("application/octet-stream".toMediaType()))
            .build()
        langsam.newCall(anfrage).execute().use { r ->
            if (!r.isSuccessful) throw HttpFehler(r.code, "POST media → HTTP ${r.code}")
            val o = parseJson(r.body?.string() ?: "") as? JsonObject ?: throw IOException("media: keine Antwort")
            return o.str("mediaId") ?: throw IOException("media: mediaId fehlt")
        }
    }

    // ── Reaktionen / Bearbeiten / Loeschen (Server verteilt control/<conv>) ──

    fun reagiere(chatId: String, clientMsgId: String, emoji: String, entfernen: Boolean) {
        anfrage("POST", "/api/messages/${enc(chatId)}/react", buildJsonObject {
            put("clientMsgId", clientMsgId)
            put("emoji", emoji)
            put("op", if (entfernen) "remove" else "add")
        }.toString())
    }

    fun bearbeite(chatId: String, clientMsgId: String, text: String) {
        anfrage("POST", "/api/messages/${enc(chatId)}/edit", buildJsonObject {
            put("clientMsgId", clientMsgId)
            put("body", text)
        }.toString())
    }

    fun loescheFuerAlle(chatId: String, clientMsgId: String) {
        anfrage("POST", "/api/messages/${enc(chatId)}/delete", buildJsonObject { put("clientMsgId", clientMsgId) }.toString())
    }

    /** POST /api/conversations: DM (idempotent) oder Gruppe; Rueckgabe das Gespraech */
    fun neuesGespraech(dmMit: String?, gruppenTitel: String?, mitglieder: List<String>): RwGespraechDaten {
        val body = buildJsonObject {
            if (dmMit != null) {
                put("kind", "dm")
                put("memberIds", kotlinx.serialization.json.JsonArray(listOf(kotlinx.serialization.json.JsonPrimitive(dmMit))))
            } else {
                put("kind", "group")
                put("title", gruppenTitel ?: "")
                put("memberIds", kotlinx.serialization.json.JsonArray(mitglieder.map { kotlinx.serialization.json.JsonPrimitive(it) }))
            }
        }.toString()
        val o = parseJson(anfrage("POST", "/api/conversations", body)) as? JsonObject ?: throw IOException("keine Antwort")
        val c = o.obj("conversation") ?: throw IOException("conversation fehlt")
        return parseGespraeche(JsonObject(mapOf("conversations" to kotlinx.serialization.json.JsonArray(listOf(c)))).toString())
            .firstOrNull() ?: throw IOException("Gespraech unlesbar")
    }

    // ── Gruppen-Verwaltung (wie pwa/app.js) ─────────────────────────────

    data class Mitglied(val userId: String, val role: String)

    fun mitgliederMitRolle(chatId: String): List<Mitglied> {
        val o = parseJson(anfrage("GET", "/api/conversations/${enc(chatId)}/members")) as? JsonObject ?: return emptyList()
        return o.arr("members")?.mapNotNull { e ->
            val m = e as? JsonObject ?: return@mapNotNull null
            Mitglied(m.str("userId")?.let { normiereId(it) } ?: return@mapNotNull null, m.str("role") ?: "member")
        } ?: emptyList()
    }

    fun umbenennen(chatId: String, titel: String) {
        anfrage("PATCH", "/api/conversations/${enc(chatId)}", buildJsonObject { put("title", titel) }.toString())
    }

    /** dataUrl = null entfernt das eigene Logo */
    fun setzeLogo(chatId: String, dataUrl: String?) {
        anfrage("PATCH", "/api/conversations/${enc(chatId)}", buildJsonObject { put("avatar", dataUrl) }.toString())
    }

    fun mitgliederHinzufuegen(chatId: String, userIds: List<String>) {
        anfrage("POST", "/api/conversations/${enc(chatId)}/members", buildJsonObject {
            put("userIds", kotlinx.serialization.json.JsonArray(userIds.map { kotlinx.serialization.json.JsonPrimitive(it) }))
        }.toString())
    }

    fun mitgliedEntfernen(chatId: String, userId: String) {
        anfrage("DELETE", "/api/conversations/${enc(chatId)}/members/${enc(userId)}")
    }

    fun rolleSetzen(chatId: String, userId: String, rolle: String) {
        anfrage("POST", "/api/conversations/${enc(chatId)}/members/${enc(userId)}/role", buildJsonObject { put("role", rolle) }.toString())
    }

    companion object {
        private val http: OkHttpClient by lazy {
            OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(30, TimeUnit.SECONDS)
                .writeTimeout(30, TimeUnit.SECONDS)
                .build()
        }
        private val JSON = "application/json".toMediaType()

        /** fuer Medien (bis 25 MB) laengere Zeitlimits */
        private val langsam: OkHttpClient by lazy {
            http.newBuilder().readTimeout(120, TimeUnit.SECONDS).writeTimeout(120, TimeUnit.SECONDS).build()
        }
    }

    // OkHttp statt HttpURLConnection: PATCH (Umbenennen/Logo) kann HttpURLConnection nicht
    private fun anfrage(methode: String, pfad: String, body: String? = null): String {
        val rumpf = body?.toRequestBody(JSON) ?: if (methode == "GET" || methode == "DELETE") null else ByteArray(0).toRequestBody(JSON)
        val anfrage = Request.Builder()
            .url(konto.server + pfad)
            .header("Authorization", "Bearer ${konto.token}")
            .header("Accept", "application/json")
            .method(methode, rumpf)
            .build()
        http.newCall(anfrage).execute().use { r ->
            if (!r.isSuccessful) {
                val fehler = try {
                    (parseJson(r.body?.string() ?: "") as? JsonObject)?.str("error")
                } catch (_: Exception) {
                    null
                }
                throw HttpFehler(r.code, "$methode $pfad → HTTP ${r.code}", fehler)
            }
            return r.body?.string() ?: ""
        }
    }
}
