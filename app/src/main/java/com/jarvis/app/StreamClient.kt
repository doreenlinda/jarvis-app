package com.jarvis.app

import android.content.Context
import android.media.MediaPlayer
import android.util.Base64
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch

/**
 * Satzweises Antworten ("erst reden, dann zu Ende denken").
 *
 * Der Server (/assistant-stream) schickt die Antwort nicht mehr als EIN
 * fertiges Paket, sondern als Strom von JSON-Zeilen: sobald der erste Satz
 * gedacht UND vertont ist, geht er los, der Rest folgt waehrend des Hoerens.
 * Server-seitig gemessen: erster Ton nach ~4,9 s statt ~9,2 s.
 *
 * Zeilen-Typen: transcript | chunk | done | error
 *
 * Faellt irgendetwas aus, BEVOR der erste Block da war, meldet ask() false –
 * der Aufrufer nutzt dann den bewaehrten /assistant-Weg. Das Streaming kann
 * also nie zu "gar keiner Antwort" fuehren.
 */
object StreamClient {

    /** Spielt eintreffende Audio-Bloecke LUECKENLOS nacheinander ab. */
    class AudioQueue(
        private val cacheDir: File,
        private val context: Context? = null,
        quelle: String = TonProbe.QUELLE_STROM,
    ) {
        // MESSUNG (v0.56) - veraendert am Abspielen NICHTS, sie zaehlt nur
        // mit. Bis heute war ein gescheiterter Block hier unsichtbar: Der
        // catch-Zweig unten loescht ihn und macht weiter, ohne dass irgendwo
        // etwas stuende.
        private val probe = TonProbe.Lauf(quelle)
        private val warteschlange = ArrayDeque<File>()
        private var spieler: MediaPlayer? = null
        private var laeuft = false
        private var zaehler = 0
        private var stromFertig = false
        private val fertig = CountDownLatch(1)

        @Synchronized
        fun hinzufuegen(bytes: ByteArray) {
            val datei = File(cacheDir, "stream_${zaehler++}.mp3")
            datei.writeBytes(bytes)
            warteschlange.addLast(datei)
            if (!laeuft) starteNaechsten()
        }

        @Synchronized
        private fun starteNaechsten() {
            val datei = warteschlange.removeFirstOrNull()
            if (datei == null) {
                laeuft = false
                // Nichts mehr in der Warteschlange UND der Server ist fertig
                // -> die Antwort ist vollstaendig gesprochen.
                if (stromFertig) {
                    // Die Antwort ist vollstaendig gesprochen -
                    // ab hier darf die Musik wieder laut werden.
                    context?.let { Sprachausgabe.fokusFreigeben(it) }
                    context?.let { probe.melden(it) }
                    fertig.countDown()
                }
                return
            }
            laeuft = true
            probe.uebergeben()
            try {
                // Musik leiser, solange Jarvis spricht.
                context?.let { Sprachausgabe.fokusAnfordern(it) }
                val mp = MediaPlayer()
                mp.setAudioAttributes(Sprachausgabe.attribute(context))
                mp.setDataSource(datei.absolutePath)
                // Ein Block, der ASYNCHRON scheitert, loest trotzdem
                // onCompletion aus (siehe Listener darunter). Ohne diesen
                // Merker wuerde er als "gespielt" gezaehlt - und der Befund
                // saegte "teilweise abgespielt", wo nichts zu hoeren war.
                var fehlgeschlagen = false
                mp.setOnCompletionListener {
                    if (!fehlgeschlagen) probe.gespielt(it)
                    it.release()
                    datei.delete()
                    starteNaechsten()
                }
                // VERHALTENSNEUTRAL: `false` heisst "nicht behandelt" -
                // Android ruft dann denselben OnCompletionListener auf wie
                // ohne Listener. Er protokolliert also nur, was ohnehin
                // passiert waere. Am Audio-Weg wird NICHTS veraendert,
                // solange die Messung nicht vorliegt.
                mp.setOnErrorListener { _, was, extra ->
                    fehlgeschlagen = true
                    probe.gescheitert("abspielen", "what=" + was + " extra=" + extra)
                    false
                }
                mp.prepare()
                // Landet der Ton im framework-internen Nirgendwo (im Auto
                // gemessen), auf einen echten Ausgang umlenken. Greift NUR
                // dort - sonst aendert sich nichts.
                context?.let { probe.umgeleitet(Sprachausgabe.umleitenWennNoetig(mp, it)) }
                mp.start()
                spieler = mp
            } catch (e: Exception) {
                // Ein kaputter Block darf den Rest nicht aufhalten.
                probe.gescheitert("vorbereiten", e.toString())
                datei.delete()
                starteNaechsten()
            }
        }

        /** Der Server hat alles geschickt – ab jetzt darf die Warteschlange
         *  leerlaufen und awaitEnde() zurueckkehren. */
        @Synchronized
        fun stromBeendet() {
            stromFertig = true
            if (!laeuft && warteschlange.isEmpty()) {
                context?.let { probe.melden(it) }
                fertig.countDown()
            }
        }

        /** Blockiert, bis alles abgespielt ist (fuer den Weckwort-Dienst,
         *  der erst danach weiterlauschen darf). */
        fun awaitEnde(maxMillis: Long = 180_000) {
            fertig.await(maxMillis, java.util.concurrent.TimeUnit.MILLISECONDS)
        }

        @Synchronized
        fun abbrechen() {
            context?.let { Sprachausgabe.fokusFreigeben(it) }
            context?.let { probe.melden(it) }
            try { spieler?.release() } catch (_: Exception) {}
            spieler = null
            warteschlange.forEach { it.delete() }
            warteschlange.clear()
            laeuft = false
            fertig.countDown()
        }
    }

    /**
     * Schickt Text ODER Sprachaufnahme an /assistant-stream und spielt die
     * Antwort satzweise ab.
     *
     * @return true, wenn mindestens ein Block ankam (Erfolg). false heisst:
     *         der Aufrufer soll auf den klassischen /assistant-Weg zurueckfallen.
     */
    fun ask(
        ctx: Context,
        client: OkHttpClient,
        base: String,
        key: String,
        text: String?,
        audio: File?,
        cacheDir: File,
        blockiereBisGesprochen: Boolean,
        image: File? = null,
        /** true, wenn die Aufnahme aus dem Nachfass-Fenster stammt: Dann wird
         *  ein "nichts verstanden" stillschweigend verworfen, statt es
         *  vorzulesen - sie hat Jarvis in dem Moment ja nicht gerufen. */
        stillBeiUnverstanden: Boolean = false,
        /** Aufenthaltsort als Adresstext (v0.31), leer = wie bisher. Der
         *  Server nimmt dann ortsbezogene Fragen auf DIESEN Ort statt
         *  nachzufragen. */
        standort: String = "",
        /** v0.61: Meldet, ob der Server das Gespraech fuer offen haelt
         *  ("gespraech_offen" in der done-Zeile). Fehlt das Feld, kommt
         *  false - aeltere Server verhalten sich damit wie vor v0.61. */
        onGespraechOffen: (Boolean) -> Unit = {},
        onTranscript: (String) -> Unit = {},
        onText: (String) -> Unit = {},
    ): Boolean {
        val requestId = UUID.randomUUID().toString()
        // Verschluesselt wird nur, wenn ein Schluessel hinterlegt ist. Ohne
        // ihn laeuft alles wie bisher - so legt ein vergessener Schluessel
        // den Assistenten nicht lahm.
        val e2e = Krypto.aktiv(ctx)
        val body = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("key", key)
            .addFormDataPart("request_id", requestId)
        if (e2e) body.addFormDataPart("e2e", "1")
        // Im Auto (Android Auto) zusaetzlich per Telegram - siehe Sprachausgabe.imAuto.
        if (Sprachausgabe.imAuto(ctx)) body.addFormDataPart("auto", "1")
        if (!text.isNullOrEmpty()) {
            body.addFormDataPart("text", if (e2e) Krypto.verschluesselnText(ctx, text) else text)
        }
        // Der Ort ist so schuetzenswert wie das gesprochene Wort und laeuft
        // deshalb durch dieselbe Verschluesselung.
        if (standort.isNotEmpty()) {
            body.addFormDataPart(
                "standort",
                if (e2e) Krypto.verschluesselnText(ctx, standort) else standort
            )
        }
        // Dateiname/Typ folgen der ENDUNG: Der Sprechen-Knopf liefert .m4a
        // (MediaRecorder), der Weckwort-Dienst seit v0.19 .wav (direkt aus
        // dem Mikrofonstrom). Der Server leitet das Format aus dem Namen ab -
        // ein fest verdrahtetes ".m4a" wuerde die WAV-Datei falsch benennen.
        // Der Name bleibt auch verschluesselt lesbar; er ist Metadatum, kein
        // Inhalt (siehe Krypto.kt).
        if (audio != null) {
            val wav = audio.name.endsWith(".wav", ignoreCase = true)
            val typ = (if (wav) "audio/wav" else "audio/mp4").toMediaType()
            body.addFormDataPart(
                "audio",
                if (wav) "aufnahme.wav" else "aufnahme.m4a",
                if (e2e) Krypto.verschluesselnRoh(ctx, audio.readBytes()).toRequestBody(typ)
                else audio.asRequestBody(typ)
            )
        }
        // Ein Foto laeuft serverseitig NICHT als Wort-fuer-Wort-Strom (Vision
        // braucht die komplette Auswertung inkl. Werkzeugen), aber die
        // fertige Antwort wird blockweise vertont – der Ton startet dadurch
        // deutlich frueher als bei der Vertonung des ganzen Textes.
        if (image != null) body.addFormDataPart(
            "image", "foto.jpg",
            if (e2e) Krypto.verschluesselnRoh(ctx, image.readBytes())
                .toRequestBody("image/jpeg".toMediaType())
            else image.asRequestBody("image/jpeg".toMediaType())
        )

        val request = Request.Builder()
            .url("$base/assistant-stream")
            .addHeader("ngrok-skip-browser-warning", "true")
            .post(body.build())
            .build()

        // Die Quelle unterscheidet Zuruf von Sprechen-Knopf: Nur der
        // Weckwort-Dienst wartet, bis alles gesprochen ist.
        val queue = AudioQueue(
            cacheDir, ctx,
            if (blockiereBisGesprochen) TonProbe.QUELLE_WECKWORT
            else TonProbe.QUELLE_KNOPF,
        )
        var bloecke = 0
        val gesamttext = StringBuilder()

        try {
            client.newCall(request).execute().use { resp ->
                if (!resp.isSuccessful) return false
                val quelle = resp.body?.source() ?: return false
                while (true) {
                    val zeile = quelle.readUtf8Line() ?: break
                    if (zeile.isBlank()) continue
                    // Jede Zeile wird EINZELN ausgepackt - so bleibt das
                    // satzweise Sprechen erhalten. Eine Zeile, die sich nicht
                    // entschluesseln laesst, wird uebersprungen statt den
                    // ganzen Strom abzubrechen.
                    val ev = try { Krypto.auspacken(ctx, JSONObject(zeile)) }
                             catch (e: Exception) { continue }
                    when (ev.optString("type")) {
                        "transcript" -> onTranscript(ev.optString("text", ""))
                        "chunk" -> {
                            // Hat Whisper nichts verstanden, sagt der Server das
                            // mit "anlass": "nichts_verstanden". Kam die Aufnahme
                            // aus dem NACHFASS-Fenster, hat Doreen Jarvis gar
                            // nicht gerufen - das Fenster stand nur offen und hat
                            // ein Geraeusch aufgeschnappt. Dann bleibt er still
                            // und lauscht weiter; sonst wuerde er jedes Rascheln
                            // im Raum kommentieren.
                            // WICHTIG: bloecke wird trotzdem hochgezaehlt, damit
                            // der Aufrufer NICHT auf /assistant zurueckfaellt -
                            // sonst liefe dieselbe Aufnahme ein zweites Mal durch
                            // Whisper (am 29.07.2026 als Ursache fuer spuerbar
                            // spaete Antworten nachgewiesen).
                            val unverstanden = ev.optString("anlass") == "nichts_verstanden"
                            if (unverstanden && stillBeiUnverstanden) {
                                bloecke++
                                continue
                            }
                            val stueck = ev.optString("text", "")
                            if (stueck.isNotEmpty()) {
                                if (gesamttext.isNotEmpty()) gesamttext.append(" ")
                                gesamttext.append(stueck)
                                onText(gesamttext.toString())
                            }
                            val b64 = if (ev.isNull("audio_base64")) null
                                      else ev.optString("audio_base64", null)
                            if (!b64.isNullOrEmpty()) {
                                // Ab dem ERSTEN Block ist Jarvis' Stimme zu
                                // hoeren - der Orb darf ab hier "spricht"
                                // zeigen. Am Statustext ist das nicht
                                // ablesbar, dort steht weiter "Antwort läuft".
                                OrbZustand.spricht(ctx)
                                queue.hinzufuegen(Base64.decode(b64, Base64.DEFAULT))
                            }
                            bloecke++
                        }
                        // WHATSAPP-ANTWORT ABSCHICKEN (v0.38). Der Server kann
                        // nicht senden - er kann nur bitten; gesendet wird
                        // hier, ueber die Antwort-Aktion der Benachrichtigung.
                        //
                        // Warum ueber diesen Strom und nicht ueber den
                        // Postausgang: Der wird einmal pro Minute abgefragt,
                        // die Antwort-Aktion lebt laut Messung im Median 72
                        // Sekunden. Ueber die bereits offene Verbindung ist
                        // der Befehl in Millisekunden da.
                        //
                        // Der Server WARTET auf die Rueckmeldung und sagt ihr
                        // erst danach, was Sache ist - deshalb laeuft das
                        // Senden hier auf dem Lese-Thread und nicht nebenher:
                        // Erst wenn gemeldet ist, geht der Strom weiter.
                        "whatsapp_senden" -> {
                            val id = ev.optString("sende_id", "")
                            val an = ev.optString("empfaenger", "")
                            val was = ev.optString("text", "")
                            val (status, detail) =
                                try { WhatsAppAntwort.senden(ctx, an, was) }
                                catch (e: Throwable) {
                                    WhatsAppAntwort.FEHLER to
                                        (e.javaClass.simpleName).take(60)
                                }
                            try {
                                melden(client, base, key, id, status, detail)
                            } catch (_: Throwable) {
                                // Bleibt die Meldung aus, sagt Jarvis ehrlich,
                                // dass er den Ausgang nicht kennt - besser als
                                // ein behaupteter Erfolg.
                            }
                        }
                        // ZIELFUEHRUNG STARTEN (v0.60). Wie beim
                        // WhatsApp-Versand kann der Server nicht selbst
                        // handeln - Maps oeffnet sich hier.
                        //
                        // Anders als dort wird NICHT auf eine Rueckmeldung
                        // gewartet: Ob Maps aufgeht, sieht sie in derselben
                        // Sekunde auf dem Bildschirm. Ein Warten waere
                        // Latenz ohne Erkenntnisgewinn - und der Strom
                        // stuende so lange still.
                        "navigation" -> {
                            try {
                                Navigation.starten(
                                    ctx,
                                    ev.optString("ziel", ""),
                                    ev.optString("abfrage", "")
                                )
                            } catch (_: Throwable) {
                                // Ein Fehler darf die restliche Antwort
                                // nicht abschneiden - sie soll zu Ende
                                // hoeren, auch wenn Maps nicht aufgeht.
                            }
                        }
                        "done" -> {
                            val voll = ev.optString("text", "")
                            if (voll.isNotEmpty()) onText(voll)
                            onGespraechOffen(ev.optBoolean("gespraech_offen", false))
                        }
                        "error" -> {
                            // Nur wenn noch NICHTS ankam, lohnt der Rueckfall.
                            if (bloecke == 0) { queue.abbrechen(); return false }
                        }
                    }
                }
            }
        } catch (e: Exception) {
            if (bloecke == 0) { queue.abbrechen(); return false }
            // Mitten im Strom abgebrochen: das bereits Gesprochene bleibt.
        }

        queue.stromBeendet()
        if (bloecke == 0) {
            OrbZustand.sprichtNicht(ctx)
            return false
        }
        if (blockiereBisGesprochen) queue.awaitEnde()
        // Nur hier verlaesslich: Ohne blockiereBisGesprochen (der
        // Sprechen-Knopf in der MainActivity) laeuft die Warteschlange noch
        // weiter. Dann greift die Hoechstdauer aus OrbZustand als Netz -
        // der Orb faellt spaeter von selbst zurueck, statt haengenzubleiben.
        if (blockiereBisGesprochen) OrbZustand.sprichtNicht(ctx)
        return true
    }

    /**
     * Dem Server sagen, was aus dem Sendebefehl geworden ist.
     *
     * Hier gehen NUR eine Kennung und ein Ergebniswort raus, kein Inhalt und
     * kein Empfaenger - deshalb auch nichts zu verschluesseln.
     */
    private fun melden(
        client: OkHttpClient,
        base: String,
        key: String,
        sendeId: String,
        status: String,
        detail: String,
    ) {
        client.newCall(
            Request.Builder()
                .url("$base/whatsapp-gesendet")
                .addHeader("ngrok-skip-browser-warning", "true")
                .post(
                    okhttp3.FormBody.Builder()
                        .add("key", key)
                        .add("sende_id", sendeId)
                        .add("status", status)
                        .add("detail", detail.take(120))
                        .build()
                )
                .build()
        ).execute().close()
    }
}
