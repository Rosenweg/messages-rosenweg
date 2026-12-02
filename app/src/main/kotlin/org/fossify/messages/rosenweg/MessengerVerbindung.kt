package org.fossify.messages.rosenweg

import android.app.AlarmManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.ConnectivityManager
import android.net.Network
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.fossify.commons.extensions.toast
import org.fossify.commons.helpers.ensureBackgroundThread
import org.fossify.messages.R
import org.fossify.messages.activities.MainActivity
import org.fossify.messages.extensions.config
import org.fossify.messages.extensions.getNotificationBitmap
import org.fossify.messages.extensions.messagesDB
import org.fossify.messages.extensions.showReceivedMessageNotification
import org.fossify.messages.helpers.refreshConversations
import org.fossify.messages.helpers.refreshMessages
import java.util.concurrent.ScheduledThreadPoolExecutor
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * Vordergrund-Dienst "MessengerVerbindung": haelt die MQTT-Verbindung (WSS) zum
 * Rosenweg-Broker offen, holt Verlauf nach, nimmt Nachrichten auf, zeigt die
 * normale Nachrichten-Benachrichtigung und verschickt ausstehende eigene Nachrichten.
 *
 * Alles laeuft auf EINEM Arbeits-Thread (arbeiter); Rueckrufe des eigenen
 * MQTT-Clients (RwMqttClient, OkHttp-WebSocket) werden dorthin weitergereicht.
 * Das MQTT-Lebenszeichen (PINGREQ) plant der AlarmManager, damit Doze die
 * Verbindung nicht einschlafen laesst. Bei jeder (Wieder-)Verbindung wird ein frisches MQTT-JWT geholt,
 * weil es die Topic-Rechte traegt.
 */
class MessengerVerbindung : Service() {

    companion object {
        private const val TAG = "MessengerVerbindung"
        private const val BROKER = "wss://mqtt.rosenweg4303.ch/mqtt"
        private const val KEEPALIVE_S = 60
        private const val PING_ALLE_MS = 45_000L
        private const val PING_ANTWORT_MS = 10_000L
        private const val CONNACK_WARTEN_S = 30L
        private const val AKTION_PING = "ch.rosenweg4303.messages.MQTT_PING"
        private const val KANAL = "rosenweg_verbindung_still"
        private const val KANAL_ALT = "rosenweg_verbindung"
        private const val NOTIF_ID = 4303
        private const val AKTION_SENDEN = "ch.rosenweg4303.messages.SENDEN"
        private const val AKTION_BESTAETIGEN = "ch.rosenweg4303.messages.VERLAUF_BESTAETIGEN"
        private const val AKTION_ABLEHNEN = "ch.rosenweg4303.messages.VERLAUF_ABLEHNEN"
        private const val EXTRA_ANFRAGE_ID = "anfrage_id"
        private const val KANAL_SICHERHEIT = "rw_sicherheit"
        private const val NOTIF_WARTEN = 4304
        private const val VERLAUF_SEITE = 100
        private const val VERLAUF_MAX_SEITEN = 200
        private const val BACKFILL_INTERVALL_MS = 60 * 60_000L
        private const val BACKFILL_AKTIV_MS = 45L * 24 * 60 * 60_000
        private const val BACKFILL_PAKET = 200
        private const val WM_SCHLUESSEL_ZEICHEN = 16
        private const val LOG_ID_ZEICHEN = 12
        private val BACKFILL_VERZOEGERUNGEN_MS = longArrayOf(3_000, 30_000, 120_000)
        private const val VERZEICHNIS_ALTER_MS = 60 * 60 * 1000L

        @Volatile
        private var laeuft = false

        @Volatile
        private var instanz: MessengerVerbindung? = null

        /** Startet den Dienst, falls ein Messenger-Zugang vorhanden ist (prueft im Hintergrund). */
        fun starteWennKonto(context: Context) {
            val app = context.applicationContext
            ensureBackgroundThread {
                // eigenes Handy: ohne Anfrage hier starten - der Dienst fragt selbst (mit Wartezeit nach
                // Fehlern), sonst kaeme bei jedem Oeffnen der App eine Anfrage an der Wartezeit vorbei
                val starten = if (RosenwegPrivatAnmeldung.privat(app)) {
                    RosenwegPrivatAnmeldung.angemeldet(app)
                } else {
                    RosenwegKonto.hole(app) != null
                }
                if (starten) {
                    try {
                        ContextCompat.startForegroundService(app, Intent(app, MessengerVerbindung::class.java))
                    } catch (e: Exception) {
                        Log.w(TAG, "Dienst nicht startbar", e)
                    }
                }
            }
        }

        /** Ausstehende eigene Nachrichten jetzt senden (startet den Dienst bei Bedarf). */
        fun sendeAusstehende(context: Context) {
            val app = context.applicationContext
            instanz?.let { dienst ->
                try {
                    dienst.arbeiter.execute { dienst.sendeAusstehendeJetzt() }
                    return
                } catch (_: Exception) {
                }
            }
            try {
                ContextCompat.startForegroundService(app, Intent(app, MessengerVerbindung::class.java).setAction(AKTION_SENDEN))
            } catch (e: Exception) {
                Log.w(TAG, "Senden: Dienst nicht startbar", e)
            }
        }

        fun istAktiv() = laeuft

        /** Abmelden: Verbindung sofort hart beenden, Arbeits-Threads stoppen (blockiert max. ~3 s). */
        fun sofortBeenden(context: Context) {
            instanz?.let { d ->
                try {
                    d.stoppePingAlarm()
                    d.client?.abbrechen()
                } catch (_: Exception) {
                }
                d.arbeiter.shutdownNow()
                d.lader.shutdownNow()
                try {
                    d.arbeiter.awaitTermination(2, TimeUnit.SECONDS)
                    d.lader.awaitTermination(1, TimeUnit.SECONDS)
                } catch (_: InterruptedException) {
                }
                d.stopSelf()
            }
            try {
                context.stopService(Intent(context, MessengerVerbindung::class.java))
            } catch (_: Exception) {
            }
        }

        /** "schreibt …" an die anderen (qos 0, typing/<conv>) */
        fun tippe(chatId: String, tippt: Boolean) {
            instanz?.let { d ->
                try {
                    d.arbeiter.execute {
                        val c = d.client ?: return@execute
                        val ich = d.konto?.userId ?: return@execute
                        val chat = d.chatsNachId[chatId] ?: return@execute
                        if (!d.verbunden || !chat.canWrite) return@execute
                        c.publish("typing/$chatId", RosenwegLive.tippNutzlast(ich, tippt).toByteArray(), 0, false)
                    }
                } catch (_: Exception) {
                }
            }
        }

        /** Nach neuem Gespraech/Mitgliedschaft: frisches JWT (Topic-Rechte) und neu abonnieren. */
        fun neuVerbinden() {
            instanz?.let { d ->
                try {
                    d.arbeiter.execute { d.verbinde() }
                } catch (_: Exception) {
                }
            }
        }

        /** Vom Ping-Alarm (RosenwegPingReceiver), mit gehaltenem WakeLock. */
        internal fun pingVomAlarm(context: Context, wachhalten: PowerManager.WakeLock) {
            val dienst = instanz
            if (dienst == null) {
                if (wachhalten.isHeld) wachhalten.release()
                return
            }
            try {
                dienst.arbeiter.execute { dienst.pinge(wachhalten) }
            } catch (_: Exception) {
                if (wachhalten.isHeld) wachhalten.release()
            }
        }
    }

    private val arbeiter = ScheduledThreadPoolExecutor(1) { r -> Thread(r, "rosenweg-mqtt") }.apply {
        // geplante Neuversuche nach dem Beenden des Dienstes verwerfen
        executeExistingDelayedTasksAfterShutdownPolicy = false
        continueExistingPeriodicTasksAfterShutdownPolicy = false
    }
    private lateinit var speicher: RosenwegSpeicher

    /** Medien-Downloads getrennt vom MQTT-Arbeits-Thread */
    private val lader = java.util.concurrent.Executors.newSingleThreadExecutor { r -> Thread(r, "rosenweg-medien") }
    private val ladeAuftraege = java.util.Collections.synchronizedSet(HashSet<String>())

    private var client: RwMqttClient? = null
    private var pingBackup: ScheduledFuture<*>? = null
    @Volatile
    private var kontoNeuHolen = false
    private var generation = 0
    private var verbunden = false
    private var verbindetGerade = false
    /** Zurueckhalten nach Fehlern, dauerhaft (nie im Sekundentakt, CrowdSec) */
    private val zurueck by lazy { RwZurueckhalten.fuer(this) }
    /** CONNACK 4/5 hintereinander (Broker lehnt die Anmeldung ab) */
    private var brokerAbgelehnt = 0
    private var geplant: ScheduledFuture<*>? = null
    private var erneuerung: ScheduledFuture<*>? = null
    private var konto: RosenwegKonto? = null
    private var schluessel: RwGeraeteSchluessel? = null
    private val schluesselCache = HashMap<String, Pair<Long, List<RwGeraet>>>()
    private var pubTopics: List<String>? = null
    private var verzeichnisGeholt = 0L
    private var chatsNachPrefix: Map<String, RwChat> = emptyMap()
    private var chatsNachId: Map<String, RwChat> = emptyMap()
    private var spiegelGeprueft = false
    private var netzRueckruf: ConnectivityManager.NetworkCallback? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        speicher = RosenwegSpeicher.get(this)
        starteVordergrund()
        laeuft = true
        instanz = this
        beobachteNetz()
    }

    /**
     * Geraet registrieren. Verlangt der Server fuer ein bestehendes Geraet den Besitzbeweis des E2E-Schluessels
     * (Signaturschluessel nachtraeglich hinterlegen), wird er per ECDH mit der Server-Challenge erbracht.
     */
    private fun registriereGeraetMitBeweis(api: RosenwegApi, s: RwGeraeteSchluessel) {
        val label = "Rosenweg Messenger (${Build.MODEL})"
        val sigPub = RwGeraeteSignatur.oeffentlichRoh(s.geraeteId)
        if (!api.registriereGeraet(s.geraeteId, label, s.oeffentlichRoh, sigPub)) return
        val (nonce, ephPub) = api.sigBindChallenge(s.geraeteId)
        val shared = s.vereinbare(RwKrypto.oeffentlich(RwKrypto.unb64(ephPub)))
        val mac = RwSigBind.beweis(shared, nonce, s.geraeteId, sigPub)
        api.registriereGeraet(s.geraeteId, label, s.oeffentlichRoh, sigPub, nonce to mac)
    }

    /**
     * (Anfrage-ID, bestaetigen) aus dem Intent einer Verlaufs-Benachrichtigung; nur wenn Data-URI
     * (rosenweg://verlauf/<id>/confirm|deny), Extra und Aktion zusammenpassen.
     */
    private fun verlaufEntscheid(intent: Intent?): Pair<String, Boolean>? {
        val aktion = intent?.action ?: return null
        val bestaetigen = aktion == AKTION_BESTAETIGEN
        if (!bestaetigen && aktion != AKTION_ABLEHNEN) return null
        val pfad = intent.data?.takeIf { it.scheme == "rosenweg" && it.host == "verlauf" }?.pathSegments ?: return null
        val id = intent.getStringExtra(EXTRA_ANFRAGE_ID) ?: return null
        val passt = pfad.size == 2 && pfad[0] == id && pfad[1] == (if (bestaetigen) "confirm" else "deny")
        return if (passt) id to bestaetigen else null
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        starteVordergrund()
        val senden = intent?.action == AKTION_SENDEN
        verlaufEntscheid(intent)?.let { (id, bestaetigen) -> arbeiter.execute { entscheideAnfrage(id, bestaetigen) } }
        arbeiter.execute {
            if (verbunden) {
                if (senden) sendeAusstehendeJetzt()
            } else if (!verbindetGerade) {
                verbinde()
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        laeuft = false
        instanz = null
        netzRueckruf?.let {
            try {
                getSystemService(ConnectivityManager::class.java).unregisterNetworkCallback(it)
            } catch (_: Exception) {
            }
        }
        stoppePingAlarm()
        if (!arbeiter.isShutdown) {
            arbeiter.execute { trenne(sauber = true) }
            arbeiter.shutdown()
        }
        lader.shutdownNow()
        super.onDestroy()
    }

    // ── Vordergrund-Benachrichtigung ────────────────────────────────────

    private fun starteVordergrund() {
        val nm = getSystemService(NotificationManager::class.java)
        // MIN statt LOW: kein Symbol in der Statusleiste, ganz unten bei "Stumm" — die
        // Dauerbenachrichtigung soll nicht nach einer neuen Nachricht aussehen.
        // (Wichtigkeit eines Kanals laesst sich nachtraeglich nicht senken: neuer Kanal.)
        if (nm.getNotificationChannel(KANAL_ALT) != null) nm.deleteNotificationChannel(KANAL_ALT)
        if (nm.getNotificationChannel(KANAL) == null) {
            nm.createNotificationChannel(
                NotificationChannel(KANAL, "Verbindung (Dauerhinweis)", NotificationManager.IMPORTANCE_MIN).apply {
                    description = "Haelt die Verbindung fuer neue Nachrichten und Notfaelle offen. Keine Nachricht."
                    setShowBadge(false)
                }
            )
        }
        val oeffnen = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val n: Notification = NotificationCompat.Builder(this, KANAL)
            .setSmallIcon(R.drawable.ic_verbindung)
            .setContentTitle("Empfangsbereit")
            .setContentText("Keine neuen Nachrichten – nur die Verbindung zum Rosenweg")
            .setOngoing(true)
            .setSilent(true)
            .setShowWhen(false)
            .setNumber(0)
            .setCategory(NotificationCompat.CATEGORY_SERVICE)
            .setPriority(NotificationCompat.PRIORITY_MIN)
            .setContentIntent(oeffnen)
            .build()
        // Android 14+: remoteMessaging (kein 6-h-Limit wie dataSync ab Android 15,
        // und aus BOOT_COMPLETED startbar); davor dataSync.
        val typ = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_REMOTE_MESSAGING
        } else {
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        }
        try {
            ServiceCompat.startForeground(this, NOTIF_ID, n, typ)
        } catch (e: Exception) {
            Log.w(TAG, "startForeground fehlgeschlagen", e)
            stopSelf()
        }
    }

    private fun beobachteNetz() {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        val rueckruf = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                arbeiter.execute {
                    if (!verbunden && !verbindetGerade) {
                        // nur nach reinen Netzfehlern sofort; nach Serverfehlern gilt die Wartezeit
                        zurueck.netzWiederDa()
                        geplant?.cancel(false)
                        verbinde()
                    }
                }
            }
        }
        try {
            cm.registerDefaultNetworkCallback(rueckruf)
            netzRueckruf = rueckruf
        } catch (e: Exception) {
            Log.w(TAG, "Netz-Rueckruf", e)
        }
    }

    // ── Verbindungsaufbau (Arbeits-Thread) ──────────────────────────────

    private fun verbinde() {
        if (arbeiter.isShutdown) return
        // Alle Wege hierher (Start, App oeffnen, Netz, Ping, Inbox) halten die Wartezeit ein
        if (!verbunden && !zurueck.darfJetzt()) {
            if (geplant?.isDone != false) {
                geplant = arbeiter.schedule({ if (!verbunden && !verbindetGerade) verbinde() }, zurueck.restMs() + 50, TimeUnit.MILLISECONDS)
            }
            return
        }
        trenne(sauber = false)
        verbindetGerade = true
        val k = RosenwegKonto.hole(this, erzwingen = kontoNeuHolen)
        kontoNeuHolen = false
        if (k == null && RosenwegPrivatAnmeldung.privat(this) && RosenwegPrivatAnmeldung.angemeldet(this)) {
            // eigenes Handy, Zugang noch da, aber Website gerade nicht erreichbar: spaeter nochmals
            Log.i(TAG, "Messenger-Token nicht erhalten - neuer Versuch spaeter")
            verbindetGerade = false
            planeNeuversuch(RosenwegKonto.letzterFehler)
            return
        }
        if (k == null) {
            Log.i(TAG, "kein Messenger-Zugang mehr - Dienst endet")
            verbindetGerade = false
            stopSelf()
            return
        }
        konto = k
        // Geteiltes Telefon: anderer Benutzer als zuletzt → nichts vom Vorgaenger zeigen
        val vorher = RosenwegKonto.eigeneIdGespeichert(this)
        if (vorher != null && vorher != k.userId) {
            Log.i(TAG, "anderer Benutzer angemeldet - lokaler Messenger-Verlauf geloescht")
            speicher.allesLoeschen()
            RwGeraeteSchluessel.vergiss()
            refreshConversations()
        }
        RosenwegKonto.merkeEigeneId(this, k.userId, k.name)
        try {
            val api = RosenwegApi(k)
            val s = RwGeraeteSchluessel.fuer(this, k.userId)
            schluessel = s
            val deviceId = s.geraeteId
            try {
                registriereGeraetMitBeweis(api, s)
            } catch (e: RosenwegApi.HttpFehler) {
                if (RwZurueckhalten.istAbgelehnt(e.code)) throw e   // nicht noch /api/token hinterher
                Log.w(TAG, "Geraet nicht registriert", e)
            } catch (e: Exception) {
                Log.w(TAG, "Geraet nicht registriert", e)
            }
            val zugang = api.mqttToken(deviceId)
            pubTopics = zugang.angaben?.pubTopics?.takeIf { zugang.angaben.sub != null }

            if (System.currentTimeMillis() - verzeichnisGeholt > VERZEICHNIS_ALTER_MS) {
                try {
                    if (speicher.speichereVerzeichnis(api.verzeichnis(), leseJwt(k.token)?.avatar)) {
                        refreshMessages()
                        refreshConversations()
                    }
                    verzeichnisGeholt = System.currentTimeMillis()
                } catch (e: Exception) {
                    Log.w(TAG, "Verzeichnis", e)
                }
            }

            val gespraeche = api.gespraeche()
            val mitglieder = HashMap<String, List<String>>()
            for (g in gespraeche) {
                if (g.kind == "group") {
                    try {
                        mitglieder[g.id] = api.mitglieder(g.id)
                    } catch (e: Exception) {
                        Log.w(TAG, "Mitglieder ${g.id}", e)
                    }
                }
            }
            // Frische Installation / Daten geloescht: Fossifys einmalige Cache-Leerung jetzt
            // erledigen, bevor der Spiegel geschrieben wird (sonst loescht MainActivity ihn)
            if (!config.wasDbCleared) {
                messagesDB.deleteAllExceptRosenweg()
                config.wasDbCleared = true
            }
            val chats = speicher.gleicheGespraecheAb(gespraeche, pubTopics, mitglieder, k.istAdmin)
            if (!spiegelGeprueft) {
                // Spiegel pruefen/neu schreiben, verwaiste Rosenweg-Threads entfernen (einmal je Prozess)
                speicher.pruefeSpiegel()
                spiegelGeprueft = true
            }
            chatsNachPrefix = chats.associateBy { it.topicPrefix }
            chatsNachId = chats.associateBy { it.id }
            refreshConversations()

            verbindeMqtt(k, deviceId, zugang)
        } catch (e: Exception) {
            Log.w(TAG, "Verbindung fehlgeschlagen", e)
            verbindetGerade = false
            if (e is RosenwegApi.HttpFehler && RwZurueckhalten.istAbgelehnt(e.code)) {
                RosenwegKonto.vergiss()
                if (RosenwegPrivatAnmeldung.privat(this)) {
                    // eigenes Handy: sofort aufhoeren, Anmeldeknopf zeigen (keine Wiederholung)
                    Log.w(TAG, "message-store lehnt ab (HTTP ${e.code}) - angehalten, neu anmelden")
                    RosenwegPrivatAnmeldung.markiereAbgelehnt(this)
                    stopSelf()
                    return
                }
            }
            planeNeuversuch(if (e is RosenwegApi.HttpFehler) RwZurueckhalten.Art.SERVER else RwZurueckhalten.Art.NETZ)
        }
    }

    private fun verbindeMqtt(k: RosenwegKonto, deviceId: String, zugang: RosenwegApi.MqttZugang) {
        val gen = ++generation
        val c = RwMqttClient(BROKER, object : RwMqttClient.Hoerer {
            override fun verbunden() {
                arbeiter.execute { if (gen == generation) nachVerbindung(k, zugang) }
            }

            override fun abgelehnt(code: Int) {
                Log.w(TAG, "Broker lehnt ab: CONNACK $code")
                // 4/5 = Anmeldung abgelehnt → beim naechsten Versuch Zugang + Token neu holen;
                // eigenes Handy: zweimal hintereinander abgelehnt → angehalten (Mosquitto-Log zaehlt fuer CrowdSec)
                if (code == 4 || code == 5) {
                    kontoNeuHolen = true
                    brokerAbgelehnt++
                    if (brokerAbgelehnt >= 2 && RosenwegPrivatAnmeldung.privat(this@MessengerVerbindung)) {
                        RosenwegPrivatAnmeldung.markiereAbgelehnt(this@MessengerVerbindung)
                    }
                }
            }

            override fun nachricht(topic: String, payload: ByteArray, retained: Boolean) {
                val text = String(payload, Charsets.UTF_8)
                arbeiter.execute { if (gen == generation) eingang(topic, text) }
            }

            override fun getrennt(grund: Throwable?) {
                arbeiter.execute {
                    if (gen != generation) return@execute
                    Log.w(TAG, "MQTT getrennt", grund)
                    verbunden = false
                    verbindetGerade = false
                    stoppePingAlarm()
                    planeNeuversuch(if (brokerAbgelehnt > 0) RwZurueckhalten.Art.SERVER else RwZurueckhalten.Art.NETZ)
                }
            }
        }, log = { msg, t -> Log.w(TAG, msg, t) })
        client = c
        c.verbinde(
            RwMqttClient.Optionen(
                clientId = "and_$deviceId",
                // Stefan 25.11.2026: Benutzername "msg-<sub>", JWT nur als Passwort - Mosquitto
                // loggt Benutzernamen (fuer CrowdSec), Passwoerter nie.
                // Eigenes Handy: msg-<sub>-z<zugang> (nennt der message-store), damit der Broker einen
                // widerrufenen Zugang getrennt von den anderen Geraeten der Person abweisen kann.
                username = zugang.benutzername ?: ("msg-" + (leseJwt(zugang.token)?.sub ?: k.userId)),
                password = zugang.token,
                keepAliveSek = KEEPALIVE_S,
                will = MqttCodec.Will(RosenwegTopics.presence(k.userId), bauePresence(false).toByteArray(), 1, true),
            )
        )
        // ohne CONNACK in 30 s: abbrechen und neu versuchen
        arbeiter.schedule({
            if (gen == generation && !verbunden) {
                Log.w(TAG, "kein CONNACK in ${CONNACK_WARTEN_S}s")
                c.abbrechen()
                verbindetGerade = false
                planeNeuversuch()
            }
        }, CONNACK_WARTEN_S, TimeUnit.SECONDS)
    }

    private fun nachVerbindung(k: RosenwegKonto, zugang: RosenwegApi.MqttZugang) {
        val c = client ?: return
        verbunden = true
        verbindetGerade = false
        zurueck.erfolg()
        brokerAbgelehnt = 0
        c.publish(RosenwegTopics.presence(k.userId), bauePresence(true).toByteArray(), 1, true)
        val filter = ArrayList<String>()
        filter.add(RosenwegTopics.KRISE)
        filter.add("presence/#")
        filter.add("inbox/${k.userId}")
        // eigene Schluesselaenderungen (Server kuendigt sie hier an); fuer DM-Partner
        // erlaubt das JWT kein Abo – deren Schluessel werden vor dem Senden frisch geholt
        filter.add("keys/${k.userId}")
        for (chat in chatsNachId.values) {
            filter.add(RosenwegTopics.empfangsFilter(chat.topicPrefix))
            filter.add(RosenwegTopics.control(chat.id))
            filter.add(RwQuittung.filter(chat.id))
            filter.add("typing/${chat.id}")
        }
        c.subscribe(filter, 1) { codes ->
            if (codes.any { it == 0x80 }) Log.w(TAG, "Abonnement teilweise abgelehnt: $codes")
        }
        planePingAlarm()
        planePingBackup()

        // Neues JWT kurz vor Ablauf (bzw. vor Ablauf des Anlage-Tokens) → neu verbinden
        val bisToken = (zugang.expiresInSek - 120).coerceAtLeast(60)
        val bisKonto = ((k.gueltigBisMs - System.currentTimeMillis() - RosenwegKonto.ERNEUERN_VOR_MS) / 1000)
            .let { if (k.gueltigBisMs <= 0) Long.MAX_VALUE else it.coerceAtLeast(60) }
        erneuerung?.cancel(false)
        erneuerung = arbeiter.schedule({ verbinde() }, minOf(bisToken, bisKonto), TimeUnit.SECONDS)

        holeVerlauf()
        holeBackfill()
        schiebeBackfill()
        pruefeOffeneAnfragen()
        speicher.fehlendeMedien().forEach { ladeMedien(it) }
        sendeAusstehendeJetzt()
    }

    /**
     * Verlauf vom Server (Quelle der Wahrheit) in den lokalen Zwischenspeicher holen:
     *  1. Nachholen ab der zuletzt bekannten Server-ID (aufsteigend),
     *  2. Erstimport bzw. Luecken nach unten: je Chat zuerst die NEUESTE Seite (damit sofort
     *     etwas zu sehen ist), danach seitenweise aelteres bis nichts mehr da ist.
     * "Vollstaendig" wird je Benutzer und Chat gemerkt (SharedPreferences; beim Abmelden geloescht).
     * Frueher: lastServerId wurde von einer Live-Nachricht vor dem Nachholen hochgesetzt und alles
     * Aeltere nie geladen; Erstimport holte nur die aeltesten 500 je Seite, hoechstens 20 Seiten.
     */
    private fun holeVerlauf() {
        val k = konto ?: return
        val api = RosenwegApi(k)
        val prefs = getSharedPreferences("rosenweg_verlauf_${k.userId}", MODE_PRIVATE)
        var geaendert = false

        fun aufnehmen(chat: RwChat, liste: List<RwNachrichtDaten>, gelesen: Boolean) {
            for (d in liste) {
                val dk = klartext(chat, d)
                val e = speicher.nimmAuf(chat, dk, ausVerlauf = true, gelesen = gelesen)
                geaendert = true
                // Notfall auch ueber den Verlauf (z.B. neue DM): frisch, fremd, noch nicht quittiert
                if (e.neu && e.nachricht.senderId != speicher.eigeneId &&
                    System.currentTimeMillis() - d.ts < 10 * 60_000 &&
                    (RosenwegNotfall.istNotfall(chat.id, d.priority) || (chat.id == "notfall" && (d.clear || RosenwegNotfall.istEntwarnung(d.body)))) &&
                    e.nachricht.rcptSoll < RwQuittung.GELESEN
                ) {
                    RosenwegNotfall.pruefe(this, chat, dk.copy(body = e.nachricht.body ?: dk.body), speicher.titel(chat), e.absenderName)
                }
            }
        }

        // 1. Nachholen (aufsteigend ab bekannter Server-ID)
        for (chat0 in chatsNachId.values) {
            var chat = speicher.chat(chat0.id) ?: continue
            if (chat.lastServerId == 0L) continue   // Erstimport laeuft unten (neueste zuerst)
            try {
                var seiten = 0
                while (seiten++ < 20) {
                    val liste = api.verlauf(chat.id, chat.lastServerId)
                    aufnehmen(chat, liste, gelesen = false)
                    chat = speicher.chat(chat.id) ?: break
                    if (liste.size < 500) break
                }
            } catch (e: Exception) {
                Log.w(TAG, "Verlauf ${chat.id}", e)
            }
        }

        // 2a. je unvollstaendigem Chat die neueste (bzw. naechst aeltere) Seite, damit alle Chats sofort Inhalt haben
        val offen = ArrayList<String>()
        for (chat0 in chatsNachId.values) {
            val chat = speicher.chat(chat0.id) ?: continue
            if (prefs.getBoolean("komplett_${chat.id}", false)) continue
            try {
                val seite = api.verlaufSeite(chat.id, speicher.aeltesteServerId(chat.id), VERLAUF_SEITE)
                aufnehmen(chat, seite.nachrichten, gelesen = true)
                if (seite.hatAelteres) {
                    offen.add(chat.id)
                } else {
                    prefs.edit().putBoolean("komplett_${chat.id}", true).apply()
                }
            } catch (e: Exception) {
                Log.w(TAG, "Verlauf ${chat.id} (neueste Seite)", e)
            }
        }
        if (geaendert) {
            refreshMessages()
            refreshConversations()
            geaendert = false
        }

        // 2b. Rest nach unten, seitenweise (aeltere Nachrichten erscheinen beim Hochscrollen, sobald geladen)
        for (id in offen) {
            val chat = speicher.chat(id) ?: continue
            try {
                var seiten = 0
                while (seiten++ < VERLAUF_MAX_SEITEN) {
                    val seite = api.verlaufSeite(chat.id, speicher.aeltesteServerId(chat.id), 500)
                    aufnehmen(chat, seite.nachrichten, gelesen = true)
                    if (!seite.hatAelteres || seite.nachrichten.isEmpty()) {
                        prefs.edit().putBoolean("komplett_${chat.id}", true).apply()
                        break
                    }
                }
            } catch (e: Exception) {
                Log.w(TAG, "Verlauf ${chat.id} (aeltere Seiten)", e)
            }
        }
        if (geaendert) {
            refreshMessages()
            refreshConversations()
        }
    }

    /** DM entschluesseln (Eintrag fuer dieses Geraet); sonst unveraendert ("🔒 Nicht entschlüsselbar"). */
    private fun klartext(chat: RwChat, d: RwNachrichtDaten): RwNachrichtDaten {
        if (chat.kind != "dm" || d.ciphertext == null || d.deleted) return d
        val klar = try {
            schluessel?.entschluessele(d.ciphertext)
        } catch (e: Exception) {
            Log.w(TAG, "DM nicht entschluesselbar", e)
            null
        } ?: return d
        val medien = RwKrypto.medienAusKlartext(klar)
        return d.copy(
            body = medien?.first ?: klar,
            plain = klar,
            mediaJson = medien?.second ?: d.mediaJson,
            mediaName = medien?.second?.let { medienNameAusJson(it) } ?: d.mediaName,
        )
    }

    /** Verlauf, den andere Geraete fuer dieses neu verschluesselt haben, abholen und anwenden. */
    private fun holeBackfill() {
        val k = konto ?: return
        val s = schluessel ?: return
        // Neuer Geraeteschluessel (z.B. geteiltes Telefon nach Neuanmeldung): DMs, die lokal nur als Chiffrat da sind.
        // Der Server liest keine DMs; ein anderes Geraet dieser Person muss den Verlauf bestaetigen und nachschieben.
        if (speicher.hatUnlesbareDms()) verlaufAnfragen(k, s)
        try {
            speicher.speichereBackfill(RosenwegApi(k).backfillHolen(s.geraeteId))
        } catch (e: Exception) {
            Log.w(TAG, "Verlauf fuer neues Geraet nicht abholbar", e)
        }
        val n = speicher.wendeBackfillAn { s.entschluessele(it) }
        if (n > 0) {
            Log.i(TAG, "$n Direktnachrichten aus dem Verlauf anderer Geraete lesbar")
            refreshMessages()
            refreshConversations()
        }
    }

    /** Mediendatei im Hintergrund holen (+ DM entschluesseln), danach Thread neu zeichnen */
    private fun ladeMedien(m: RwMessage) {
        val b = RosenwegMedien.lies(m.media) ?: return
        if (m.deleted || RosenwegMedien.vorhanden(this, b.mediaId)) return
        if (b.size > RosenwegMedien.MAX_BYTES) return
        if (!ladeAuftraege.add(b.mediaId)) return
        val k = konto ?: return
        lader.execute {
            try {
                RosenwegMedien.lade(this, RosenwegApi(k), b)
                speicher.spiegleNeu(m.rowId)
                refreshMessages()
            } catch (e: Exception) {
                Log.w(TAG, "Medien ${b.mediaId} nicht ladbar", e)
            } finally {
                ladeAuftraege.remove(b.mediaId)
            }
        }
    }

    private var inboxGeplant: ScheduledFuture<*>? = null

    // ── Verlaufsanfragen (neues Geraet braucht Bestaetigung durch ein anderes Geraet) ──

    private fun hinweisKanal(nm: NotificationManager) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(KANAL_SICHERHEIT, "Sicherheitshinweise", NotificationManager.IMPORTANCE_HIGH)
            )
        }
    }

    private fun zeigeHinweis(
        id: Int,
        titel: String,
        text: String,
        aktionen: List<Pair<String, PendingIntent>> = emptyList(),
    ) {
        val nm = notificationManagerOderNull() ?: return
        hinweisKanal(nm)
        val b = NotificationCompat.Builder(this, KANAL_SICHERHEIT)
            .setSmallIcon(R.drawable.ic_verbindung)
            .setContentTitle(titel)
            .setContentText(text)
            .setStyle(NotificationCompat.BigTextStyle().bigText(text))
            .setAutoCancel(true)
        aktionen.forEach { (name, pi) -> b.addAction(0, name, pi) }
        try {
            nm.notify(id, b.build())
        } catch (e: SecurityException) {
            Log.w(TAG, "Hinweis nicht anzeigbar", e)
        }
    }

    /** Angezeigte Anfragen (Benachrichtigungs-ID = Anfrage-ID.hashCode): nur diese lassen sich entscheiden. */
    private val angezeigteAnfragen = java.util.concurrent.ConcurrentHashMap<String, RwVerlaufAnfrage>()

    /**
     * Eigener PendingIntent je Anfrage UND Aktion: die Anfrage-ID steckt in der Data-URI
     * (rosenweg://verlauf/<id>/confirm|deny), der requestCode ist je ID/Aktion eindeutig, damit eine
     * zweite Anfrage die Intents der ersten nicht ueberschreibt.
     */
    private fun aktionIntent(aktion: String, anfrage: RwVerlaufAnfrage): PendingIntent {
        val art = if (aktion == AKTION_BESTAETIGEN) "confirm" else "deny"
        val code = anfrage.id.hashCode() * 2 + (if (art == "confirm") 1 else 0)
        return PendingIntent.getService(
            this, code,
            Intent(this, MessengerVerbindung::class.java).setAction(aktion)
                .setData(android.net.Uri.parse("rosenweg://verlauf/${android.net.Uri.encode(anfrage.id)}/$art"))
                .putExtra(EXTRA_ANFRAGE_ID, anfrage.id),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    /** Anderes Geraet fragt nach Verlauf: fester Warntext zuerst, dann Geraet/Zeit/Fingerprint (lokal berechnet). */
    private fun zeigeAnfrage(a: RwVerlaufAnfrage) {
        if (a.geraeteId.startsWith("hist-")) return
        val fp = try {
            RwFingerprint.kurz(a.pubkey)
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "Verlaufsanfrage mit ungueltigem Schluessel", e)
            return
        }
        angezeigteAnfragen[a.id] = a
        val zeit = if (a.erstelltMs > 0) {
            java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(java.util.Date(a.erstelltMs))
        } else {
            "?"
        }
        val text = "Nur bestätigen, wenn du dich gerade selbst auf einem neuen Gerät angemeldet hast.\n" +
            "Gerät: ${a.label ?: "unbekannt"}\nZeit: $zeit\nSchlüssel: $fp"
        zeigeHinweis(
            a.id.hashCode(), "Neues Gerät will deinen Verlauf sehen", text,
            listOf(
                "Bestätigen" to aktionIntent(AKTION_BESTAETIGEN, a),
                "Ablehnen" to aktionIntent(AKTION_ABLEHNEN, a),
            )
        )
    }

    /**
     * Knopf in der Benachrichtigung. Die ID aus der Data-URI muss zu Extra UND zu einer wirklich angezeigten
     * Anfrage passen (sonst wird nachgeladen, sonst abgebrochen). Entscheid mit Besitzbeweis: Server-Nonce,
     * Signatur ueber Anfrage, Entscheid, Nonce, LOKAL berechneten Fingerprint und eigene Geraete-ID.
     * Nur nach Bestaetigen: Verlauf NUR an dieses eine Geraet nachschieben.
     */
    private fun entscheideAnfrage(id: String, bestaetigen: Boolean) {
        val k = konto ?: return
        val s = schluessel ?: return
        val a = angezeigteAnfragen[id]
            ?: try {
                RosenwegApi(k).offeneAnfragen(s.geraeteId).firstOrNull { it.id == id }
            } catch (e: Exception) {
                Log.w(TAG, "offene Verlaufsanfragen nicht abrufbar", e)
                null
            }
        if (a == null || a.id != id) {
            Log.w(TAG, "Verlaufsanfrage $id unbekannt - keine Entscheidung")
            notificationManagerOderNull()?.cancel(id.hashCode())
            return
        }
        notificationManagerOderNull()?.cancel(a.id.hashCode())
        try {
            val api = RosenwegApi(k)
            val fp = RwFingerprint.kurz(a.pubkey)
            val nonce = api.anfrageChallenge(a.id, s.geraeteId)
            val text = RwFingerprint.entscheidText(a.id, if (bestaetigen) "confirm" else "deny", nonce, fp, s.geraeteId)
            api.anfrageEntscheiden(a.id, s.geraeteId, bestaetigen, nonce, RwGeraeteSignatur.signiere(s.geraeteId, text))
            angezeigteAnfragen.remove(a.id)
            if (bestaetigen) schiebeBackfill(nur = a)
        } catch (e: Exception) {
            Log.w(TAG, "Verlaufsanfrage nicht entschieden", e)
            zeigeHinweis(a.id.hashCode(), "Verlaufsanfrage", "Die Anfrage ist nicht mehr offen oder nicht erreichbar.")
        }
    }

    /** Offene Anfragen anderer Geraete holen (nach Verbindungsaufbau, falls das Inbox-Ereignis verpasst wurde). */
    private fun pruefeOffeneAnfragen() {
        val k = konto ?: return
        val s = schluessel ?: return
        try {
            RosenwegApi(k).offeneAnfragen(s.geraeteId).forEach { zeigeAnfrage(it) }
        } catch (e: Exception) {
            Log.w(TAG, "offene Verlaufsanfragen nicht abrufbar", e)
        }
    }

    /** Dieses (neue) Geraet: Verlauf anfragen und Stand anzeigen; ohne anderes Geraet klar sagen, was nicht geht. */
    private fun verlaufAnfragen(k: RosenwegKonto, s: RwGeraeteSchluessel) {
        val prefs = getSharedPreferences("rosenweg_verlauf_${k.userId}", MODE_PRIVATE)
        try {
            val e = RosenwegApi(k).verlaufAnfragen(s.geraeteId)
            when (e.status) {
                "open" -> {
                    val fp = RwFingerprint.kurz(s.oeffentlichRoh)   // eigener Schluessel, lokal berechnet
                    if (prefs.getString("anfrage_gezeigt", null) != e.anfrage?.id) {
                        prefs.edit().putString("anfrage_gezeigt", e.anfrage?.id).apply()
                        zeigeHinweis(
                            NOTIF_WARTEN, "Verlauf",
                            "Warte auf Bestätigung durch dein anderes Gerät …\nSchlüssel: $fp"
                        )
                    }
                }
                "none" -> if (prefs.getString("anfrage_gezeigt", null) != "none") {
                    prefs.edit().putString("anfrage_gezeigt", "none").apply()
                    zeigeHinweis(
                        NOTIF_WARTEN, "Verlauf nicht wiederherstellbar",
                        "Auf keinem anderen Gerät von dir bist du angemeldet. " +
                            "Alte Einzelchats können nicht wiederhergestellt werden. " +
                            "Gruppen und Kanäle sind vollständig."
                    )
                }
            }
        } catch (e: RosenwegApi.HttpFehler) {
            Log.w(TAG, "Verlaufsanfrage abgelehnt (${e.code})", e)
        } catch (e: Exception) {
            Log.w(TAG, "Verlaufsanfrage nicht gesendet", e)
        }
    }

    /** Entscheid (auch von Ablauf) ueber eine Anfrage: alle Geraete erhalten einen Hinweis. */
    private fun verlaufEntschieden(entscheid: String, a: RwVerlaufAnfrage) {
        val meins = a.geraeteId == schluessel?.geraeteId
        val geraet = "Gerät: ${a.label ?: "unbekannt"}"
        notificationManagerOderNull()?.cancel(a.id.hashCode())   // offene Frage auf anderen Geraeten wegnehmen
        when (entscheid) {
            "confirmed" -> {
                val text = if (meins) {
                    "Dein Verlauf wird übertragen."
                } else {
                    "Verlauf für ein neues Gerät bestätigt. $geraet"
                }
                zeigeHinweis(NOTIF_WARTEN, "Verlauf bestätigt", text)
                if (meins) {
                    for (verzoegerung in BACKFILL_VERZOEGERUNGEN_MS) {
                        arbeiter.schedule({ holeBackfill() }, verzoegerung, TimeUnit.MILLISECONDS)
                    }
                }
            }
            "denied" -> zeigeHinweis(
                NOTIF_WARTEN, "Verlauf abgelehnt",
                if (meins) "Es wird nichts übertragen." else "Verlaufsanfrage abgelehnt. $geraet"
            )
            "expired" -> zeigeHinweis(
                NOTIF_WARTEN, "Verlaufsanfrage abgelaufen",
                if (meins) {
                    "Es wurde nichts übertragen. Beim nächsten Verbinden kannst du erneut anfragen."
                } else {
                    "Verlaufsanfrage abgelaufen. $geraet"
                }
            )
        }
    }

    private fun notificationManagerOderNull() = getSystemService(NotificationManager::class.java)

    private var backfillGeschoben = 0L

    /**
     * Wie autoBackfillDevices der PWA: lesbare DMs fuer eigene andere Geraete und die
     * Geraete des Gegenuebers (zuletzt gesehen < 45 Tage) neu verschluesseln und unter
     * /api/link/backfill ablegen. Wasserzeichen je (Chat, Geraet); hoechstens stuendlich.
     */
    private fun schiebeBackfill(nur: RwVerlaufAnfrage? = null) {
        val jetzt = System.currentTimeMillis()
        // nur != null: gerade bestaetigt, NUR an dieses eine Geraet (und diesen Schluessel) nachschieben
        if (nur == null) {
            if (jetzt - backfillGeschoben < BACKFILL_INTERVALL_MS) return
            backfillGeschoben = jetzt
        }
        val k = konto ?: return
        val s = schluessel ?: return
        val api = RosenwegApi(k)
        val prefs = getSharedPreferences("rosenweg_backfill_${k.userId}", MODE_PRIVATE)
        val eigene = eigeneZiele(api, s.geraeteId, jetzt, nur)
        for (chat in chatsNachId.values.filter { it.kind == "dm" }) {
            val partner = speicher.dmPartner(chat)
            val fremde = if (nur != null) emptyList() else fremdeZiele(partner, jetzt)
            // je Geraet gilt der neueste Schluessel (Server liefert aufsteigend nach added_at)
            val ziele = (eigene + fremde).reversed().distinctBy { it.deviceId }.filter { it.deviceId != s.geraeteId }
            val lesbar = speicher.lesbareDms(chat.id)
            val maxId = lesbar.maxOfOrNull { it.serverId ?: 0L }
            if (ziele.isEmpty() || maxId == null) continue
            for (ziel in ziele) {
                val besitzer = if (eigene.any { it.deviceId == ziel.deviceId }) k.userId else partner
                if (besitzer != null) backfillFuerZiel(api, prefs, chat, ziel, besitzer, lesbar, maxId, nur)
            }
        }
    }

    private fun backfillZielGeeignet(g: RwGeraet, jetzt: Long): Boolean =
        !g.deviceId.startsWith("hist-") && (g.lastSeen == null || g.lastSeen >= jetzt - BACKFILL_AKTIV_MS)

    private fun eigeneZiele(
        api: RosenwegApi,
        eigeneId: String,
        jetzt: Long,
        nur: RwVerlaufAnfrage?,
    ): List<RwGeraet> = try {
        api.eigeneGeraete().filter {
            it.deviceId != eigeneId && backfillZielGeeignet(it, jetzt) &&
                (nur == null || (it.deviceId == nur.geraeteId && it.pubkey == nur.pubkey))
        }
    } catch (e: Exception) {
        Log.w(TAG, "eigene Geraete nicht abrufbar", e)
        emptyList()
    }

    private fun fremdeZiele(partner: String?, jetzt: Long): List<RwGeraet> = try {
        partner?.let { geraeteVon(it) }?.filter { backfillZielGeeignet(it, jetzt) } ?: emptyList()
    } catch (e: Exception) {
        Log.w(TAG, "Geraete des Gegenuebers nicht abrufbar", e)
        emptyList()
    }

    @Suppress("LongParameterList")
    private fun backfillFuerZiel(
        api: RosenwegApi,
        prefs: android.content.SharedPreferences,
        chat: RwChat,
        ziel: RwGeraet,
        besitzer: String,
        lesbar: List<RwMessage>,
        maxId: Long,
        nur: RwVerlaufAnfrage?,
    ) {
        // Schluessel gehoert zum Wasserzeichen: gleiche Geraete-ID mit NEUEM Schluessel (geteiltes Telefon)
        // braucht den Verlauf erneut
        val wmKey = "${chat.id}|${ziel.deviceId}|${ziel.pubkey.takeLast(WM_SCHLUESSEL_ZEICHEN)}"
        val wm = prefs.getLong(wmKey, 0L)
        if (wm >= maxId) return
        // Direkt vor dem Verschluesseln: aktueller Schluessel des Zielgeraets frisch vom Server noch derselbe
        // (bei Bestaetigung zusaetzlich: lokal berechneter Fingerprint gleich dem bestaetigten)?
        if (!schluesselUnveraendert(api, besitzer, ziel, nur)) {
            Log.w(TAG, "Schluessel von ${ziel.deviceId.take(LOG_ID_ZEICHEN)}… hat sich geaendert - kein Nachschieben")
            return
        }
        val offen = lesbar.filter { (it.serverId ?: 0L) > wm }
        try {
            for (teil in offen.chunked(BACKFILL_PAKET)) {
                val eintraege = teil.mapNotNull { backfillEintrag(chat, it, ziel) }
                if (eintraege.isNotEmpty()) {
                    api.backfillSenden(ziel.deviceId, ziel.pubkey, JsonArray(eintraege).toString())
                }
            }
            prefs.edit().putLong(wmKey, maxId).apply()
            val kurz = ziel.deviceId.take(LOG_ID_ZEICHEN)
            Log.i(TAG, "Verlauf ${chat.id}: ${offen.size} DMs fuer Geraet $kurz… abgelegt")
        } catch (e: Exception) {
            Log.w(TAG, "Verlauf fuer Geraet ${ziel.deviceId.take(LOG_ID_ZEICHEN)}… nicht abgelegt", e)
        }
    }

    private fun backfillEintrag(chat: RwChat, m: RwMessage, ziel: RwGeraet): kotlinx.serialization.json.JsonObject? {
        val klar = m.plain ?: return null
        val buendel = try {
            RwKrypto.verschluessele(klar, mapOf(ziel.deviceId to ziel.pubkey))
        } catch (_: Exception) {
            return null
        }
        return buildJsonObject {
            put("convId", chat.id)
            put("origMsgId", m.serverId)
            put("senderId", m.senderId)
            put("createdAt", java.time.Instant.ofEpochMilli(m.ts).toString())
            put("ciphertext", parseJson(buendel)!!)
        }
    }

    private fun schluesselUnveraendert(
        api: RosenwegApi,
        besitzer: String,
        ziel: RwGeraet,
        nur: RwVerlaufAnfrage?,
    ): Boolean {
        val frisch = try {
            api.schluessel(besitzer).reversed().distinctBy { it.deviceId }
                .firstOrNull { it.deviceId == ziel.deviceId }?.pubkey
        } catch (e: Exception) {
            Log.w(TAG, "Schluessel nicht abrufbar", e)
            null
        }
        return frisch != null && frisch == ziel.pubkey &&
            (nur == null || RwFingerprint.kurz(frisch) == RwFingerprint.kurz(nur.pubkey))
    }

    /** Geraeteschluessel eines Benutzers (hoechstens 1 min zwischengespeichert, neuester je Geraet). */
    private fun geraeteVon(userId: String): List<RwGeraet> {
        val jetzt = System.currentTimeMillis()
        schluesselCache[userId]?.takeIf { jetzt - it.first < 60_000 }?.let { return it.second }
        val k = konto ?: return emptyList()
        val liste = RosenwegApi(k).schluessel(userId)
        schluesselCache[userId] = jetzt to liste
        return liste
    }

    private fun trenne(sauber: Boolean) {
        generation++
        verbunden = false
        quittungenUnterwegs.clear()
        erneuerung?.cancel(false)
        pingBackup?.cancel(false)
        val c = client ?: return
        client = null
        try {
            if (sauber && c.istVerbunden) {
                konto?.let { c.publish(RosenwegTopics.presence(it.userId), bauePresence(false).toByteArray(), 1, true) }
                c.trenne()
            } else {
                c.abbrechen()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Trennen", e)
        }
    }

    // ── Lebenszeichen (PINGREQ) ─────────────────────────────────────────

    private fun pingIntent(): PendingIntent = PendingIntent.getBroadcast(
        this, 0,
        Intent(this, RosenwegPingReceiver::class.java).setAction(AKTION_PING),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    private fun planePingAlarm() {
        val am = getSystemService(AlarmManager::class.java) ?: return
        val zeit = SystemClock.elapsedRealtime() + PING_ALLE_MS
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !am.canScheduleExactAlarms()) {
                am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, zeit, pingIntent())
            } else {
                am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, zeit, pingIntent())
            }
        } catch (e: Exception) {
            Log.w(TAG, "Ping-Alarm", e)
        }
    }

    private fun stoppePingAlarm() {
        try {
            getSystemService(AlarmManager::class.java)?.cancel(pingIntent())
        } catch (_: Exception) {
        }
    }

    /** Ersatz im Prozess, falls der (ungenaue) Alarm sich verspaetet. */
    private fun planePingBackup() {
        pingBackup?.cancel(false)
        pingBackup = arbeiter.scheduleWithFixedDelay({ pinge(null) }, PING_ALLE_MS, PING_ALLE_MS, TimeUnit.MILLISECONDS)
    }

    /** Arbeits-Thread: PINGREQ senden, nach 10 s PINGRESP pruefen, sonst neu verbinden. */
    private fun pinge(wachhalten: PowerManager.WakeLock?) {
        fun freigeben() {
            if (wachhalten?.isHeld == true) wachhalten.release()
        }
        val c = client
        if (!verbunden || c == null) {
            freigeben()
            return
        }
        if (wachhalten != null) planePingAlarm()
        if (!c.ping()) {
            freigeben()
            Log.w(TAG, "PINGREQ nicht sendbar - neu verbinden")
            verbinde()
            return
        }
        val gen = generation
        arbeiter.schedule({
            if (gen == generation && c.pingAusstehend() &&
                System.currentTimeMillis() - c.letzterPingMs >= PING_ANTWORT_MS
            ) {
                Log.w(TAG, "kein PINGRESP - neu verbinden")
                verbinde()
            }
            freigeben()
        }, PING_ANTWORT_MS, TimeUnit.MILLISECONDS)
    }

    private fun planeNeuversuch(art: RwZurueckhalten.Art = RwZurueckhalten.Art.SERVER) {
        if (arbeiter.isShutdown) return
        if (RosenwegPrivatAnmeldung.privat(this) && RosenwegPrivatAnmeldung.abgelehnt(this)) {
            Log.i(TAG, "Anmeldung abgelehnt - kein neuer Versuch, Dienst endet")
            stopSelf()
            return
        }
        geplant?.cancel(false)
        val warte = zurueck.fehler(art)
        Log.i(TAG, "neuer Versuch in ${warte / 1000} s ($art)")
        geplant = arbeiter.schedule({ if (!verbunden && !verbindetGerade) verbinde() }, warte, TimeUnit.MILLISECONDS)
    }

    // ── Eingang (Arbeits-Thread) ────────────────────────────────────────

    private fun eingang(topic: String, text: String) {
        try {
            when {
                topic == RosenwegTopics.KRISE -> {
                    val aktiv = (parseJson(text) as? kotlinx.serialization.json.JsonObject)?.bool("active") == true
                    Log.i(TAG, "sys/crisis: aktiv=$aktiv")
                    RosenwegNotfall.krise(this, aktiv)
                }

                topic.startsWith("inbox/") -> {
                    Log.i(TAG, "inbox: $text")
                    when (val i = parseInbox(text)) {
                        // auf einem anderen Geraet gelesen: nur ungelesen zuruecksetzen
                        is RwInbox.Gelesen -> speicher.chatGelesen(i.convId, i.lastReadMsgId)?.let { chat ->
                            notificationManagerOderNull()?.cancel(chat.threadId.hashCode())
                            refreshConversations()
                        }
                        is RwInbox.VerlaufAnfrage -> zeigeAnfrage(i.anfrage)
                        is RwInbox.VerlaufEntscheid -> arbeiter.execute { verlaufEntschieden(i.entscheid, i.anfrage) }
                        // neues/entferntes Gespraech: (entprellt) Token + Gespraeche neu, neu verbinden
                        RwInbox.Gespraeche -> {
                            inboxGeplant?.cancel(false)
                            inboxGeplant = arbeiter.schedule({ verbinde() }, 1500, TimeUnit.MILLISECONDS)
                        }
                    }
                }

                topic.startsWith("keys/") -> {
                    Log.i(TAG, "Schluesselaenderung: $topic")
                    schluesselCache.clear()
                }

                topic.startsWith("presence/") -> RosenwegLive.nimmPraesenz(topic, text)

                topic.startsWith("typing/") -> RosenwegLive.nimmTippen(topic, text, speicher.eigeneId)

                topic.startsWith("receipt/") -> {
                    val q = RwQuittung.parse(topic, text) ?: return
                    if (q.chatId !in chatsNachId) return
                    if (q.userId == speicher.eigeneId && q.stufe >= RwQuittung.GELESEN) {
                        RosenwegNotfall.gelesenErkannt(this, q.chatId, q.clientMsgId)
                    }
                    if (speicher.nimmQuittung(q)) refreshMessages()
                }

                topic.startsWith("control/") -> {
                    val chat = chatsNachId[topic.removePrefix("control/")] ?: return
                    val s = parseSteuerung(text) ?: return
                    if (s is RwSteuerung.Gruppe) {
                        // Titel/Mitglieder geaendert → neu abgleichen (neues JWT fuer neue Rechte)
                        arbeiter.execute { verbinde() }
                        return
                    }
                    if (speicher.wendeAn(chat, s)) {
                        refreshMessages()
                        refreshConversations()
                    }
                }

                else -> {
                    val (prefix, _) = RosenwegTopics.nachrichtTopic(topic) ?: return
                    val chat = chatsNachPrefix[prefix] ?: return
                    val d = parseLiveNachricht(topic, text) ?: return
                    val dk = klartext(chat, d)
                    val e = speicher.nimmAuf(speicher.chat(chat.id) ?: chat, dk, ausVerlauf = false, gelesen = false)
                    refreshMessages()
                    refreshConversations()
                    RosenwegLive.nachrichtVon(chat.id, e.nachricht.senderId)
                    if (e.nachricht.media != null) ladeMedien(e.nachricht)
                    // Notfall/Entwarnung nur fuer frische Live-Nachrichten (nicht < 10 min alt)
                    if (e.neu && System.currentTimeMillis() - d.ts < 10 * 60_000) {
                        val eigen = e.nachricht.senderId == speicher.eigeneId
                        val istEntwarnung = chat.id == "notfall" && (d.clear || RosenwegNotfall.istEntwarnung(d.body))
                        if (!eigen || istEntwarnung) {
                            RosenwegNotfall.pruefe(this, chat, dk.copy(body = e.nachricht.body ?: dk.body), speicher.titel(chat), e.absenderName)
                        }
                    }
                    if (e.neu && e.nachricht.senderId != speicher.eigeneId) {
                        sendeQuittungen()
                        benachrichtige(e)
                    }
                }
            }
        } catch (ex: Exception) {
            Log.w(TAG, "Eingang $topic", ex)
        }
    }

    private fun benachrichtige(e: RosenwegSpeicher.Eingang) {
        val titel = speicher.titel(e.chat)
        val absender = if (e.chat.kind == "dm") e.absenderName else "${e.absenderName} · $titel"
        showReceivedMessageNotification(
            messageId = e.nachricht.mirroredMessageId,
            isMms = false,
            address = RW_ADRESSE + e.chat.id,
            senderName = absender,
            body = ausschnitt(e.anzeige),
            threadId = e.chat.threadId,
            bitmap = getNotificationBitmap(
                speicher.personenBildFuer(e.nachricht.senderId).ifEmpty { speicher.gespraechsBild(e.chat) }
            ),
        )
    }

    // ── Senden (Arbeits-Thread) ─────────────────────────────────────────

    /** Quittungen in Arbeit (rowId → Stufe), damit nichts doppelt rausgeht */
    private val quittungenUnterwegs = HashMap<Long, Int>()

    /** Arbeits-Thread: "zugestellt"/"gelesen" fuer fremde Nachrichten an receipt/<conv>/<ich>. */
    private fun sendeQuittungen() {
        val c = client ?: return
        if (!verbunden || !c.istVerbunden) return
        val ich = konto?.userId ?: return
        for (m in speicher.offeneQuittungen()) {
            if (m.senderId == ich) {
                speicher.quittungGesendet(m.rowId, 2)
                continue
            }
            val id = m.clientMsgId ?: continue
            if ((quittungenUnterwegs[m.rowId] ?: 0) >= m.rcptSoll) continue
            if (m.chatId !in chatsNachId) continue
            quittungenUnterwegs[m.rowId] = m.rcptSoll
            val topic = RwQuittung.topic(m.chatId, ich)
            // "gelesen" schliesst "zugestellt" ein; fehlt "zugestellt" noch, zuerst senden
            if (m.rcptGesendet < RwQuittung.ZUGESTELLT && m.rcptSoll >= RwQuittung.GELESEN) {
                c.publish(topic, RwQuittung.nutzlast(id, RwQuittung.ZUGESTELLT).toByteArray(), 1, false)
            }
            val stufe = m.rcptSoll
            c.publish(topic, RwQuittung.nutzlast(id, stufe).toByteArray(), 1, false) { ok ->
                arbeiter.execute {
                    if (quittungenUnterwegs[m.rowId] == stufe) quittungenUnterwegs.remove(m.rowId)
                    if (ok) speicher.quittungGesendet(m.rowId, stufe)
                }
            }
        }
    }

    private fun sendeAusstehendeJetzt() {
        val c = client ?: return
        if (!verbunden || !c.istVerbunden) return
        val ich = konto?.userId ?: return
        sendeQuittungen()
        for (m in speicher.ausstehende()) {
            val chat = chatsNachId[m.chatId]
            if (chat == null || !chat.canWrite || m.body == null) {
                speicher.setzeStatus(m.rowId, RwStatus.FEHLER)
                continue
            }
            val nutzlast = if (chat.kind == "dm") {
                // E2E: fuer alle Geraete des Gegenuebers und alle eigenen (auch dieses)
                val partner = speicher.dmPartner(chat)
                // vor jeder DM frisch: ein veralteter Schluessel (Neuanmeldung des Gegenuebers)
                // ergaebe eine fuer ihn unlesbare Nachricht
                partner?.let { schluesselCache.remove(it) }
                schluesselCache.remove(ich)
                val ziele = try {
                    val fremde = partner?.let { geraeteVon(it) } ?: emptyList()
                    if (fremde.isEmpty()) {
                        Log.w(TAG, "DM: Gegenueber hat noch kein Geraet registriert")
                        speicher.setzeStatus(m.rowId, RwStatus.FEHLER)
                        toast("Gegenüber hat den Messenger noch nicht geöffnet – Nachricht nicht gesendet")
                        refreshMessages()
                        continue
                    }
                    (fremde + geraeteVon(ich)).associate { it.deviceId to it.pubkey } +
                        (schluessel?.let { mapOf(it.geraeteId to it.oeffentlichRoh) } ?: emptyMap())
                } catch (e: Exception) {
                    // Netz/Server: ausstehend lassen, naechster Versuch bei der naechsten Verbindung
                    Log.w(TAG, "DM: Schluessel nicht abrufbar", e)
                    continue
                }
                try {
                    baueAusgehendDm(ich, m.clientMsgId ?: continue, m.ts, RwKrypto.verschluessele(m.plain ?: m.body, ziele), m.replyTo)
                } catch (e: Exception) {
                    Log.w(TAG, "DM: Verschluesselung fehlgeschlagen", e)
                    speicher.setzeStatus(m.rowId, RwStatus.FEHLER)
                    continue
                }
            } else {
                baueAusgehend(ich, m.clientMsgId ?: continue, m.ts, m.body, m.replyTo, m.media)
            }
            // QoS 1: PUBACK → gesendet; ohne PUBACK bleibt sie ausstehend und geht bei der
            // naechsten Verbindung erneut raus (Server entdoppelt am clientMsgId)
            c.publish(RosenwegTopics.sendeTopic(chat.topicPrefix, ich), nutzlast.toByteArray(Charsets.UTF_8), 1, false) { ok ->
                if (ok) {
                    arbeiter.execute {
                        speicher.setzeStatus(m.rowId, RwStatus.GESENDET)
                        refreshMessages()
                    }
                }
            }
        }
    }
}

/** Ping-Alarm: kurzer WakeLock, dann PINGREQ im Dienst. */
class RosenwegPingReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val pm = context.getSystemService(PowerManager::class.java) ?: return
        val wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "RosenwegMessenger:mqtt-ping")
        wl.acquire(15_000L)
        MessengerVerbindung.pingVomAlarm(context, wl)
    }
}
