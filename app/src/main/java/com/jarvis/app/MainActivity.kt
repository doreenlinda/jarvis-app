package com.jarvis.app

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.os.Bundle
import android.util.Base64
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.exifinterface.media.ExifInterface
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.asRequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Etappe 2, Schicht 1: Sprechen mit Jarvis.
 * - Text senden bleibt erhalten (Schicht 0).
 * - NEU: Aufnahme-Knopf -> Mikrofon aufnehmen (MediaRecorder, .m4a) ->
 *   multipart-Upload an /assistant -> Antwort als Text anzeigen UND
 *   Jarvis' Stimmantwort (audio_base64 vom Server) abspielen.
 * Beide Wege laufen jetzt ueber OkHttp (ein HTTP-Client, multipart).
 */
class MainActivity : AppCompatActivity() {

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .writeTimeout(60, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)   // Whisper + Antwort kann dauern
        .build()

    private var recorder: MediaRecorder? = null
    private var audioFile: File? = null
    private var isRecording = false
    private var player: MediaPlayer? = null

    // Live-Diagnose des "Hey Jarvis"-Dienstes: Der Dienst schreibt seinen
    // Zustand (laeuft / Erkennungswert / Fehler im Klartext) in die
    // SharedPreferences, wir zeigen ihn jede Sekunde an. Ohne das waren
    // Dienst-Fehler auf dem Handy komplett unsichtbar (v0.6-Lektion).
    private val statusHandler = android.os.Handler(android.os.Looper.getMainLooper())
    private var statusView: TextView? = null
    private var orbView: VoiceOrbView? = null
    private val statusRunnable = object : Runnable {
        override fun run() {
            val prefs = getSharedPreferences("jarvis", Context.MODE_PRIVATE)
            if (prefs.getBoolean("wake_aktiv", false)) {
                val status = prefs.getString("wake_status", "") ?: ""
                // Lebenszeichen pruefen: Der Dienst meldet sich beim Lauschen
                // etwa alle 2,5 s. Bleibt das laenger aus, LÄUFT ER NICHT –
                // dann darf hier nicht die alte Meldung stehen bleiben und
                // Betrieb vortäuschen (genau dieser Trugschluss kostete am
                // 25.07.2026 Zeit: Knopf auf "aktiv", aber nichts lauschte).
                val letztes = prefs.getLong("wake_heartbeat", 0L)
                val alter = System.currentTimeMillis() - letztes
                // 60 s Toleranz: Der Dienst meldet sich alle 5 s. Grosszuegig
                // gewaehlt, damit eine kurz angehaltene Hintergrund-Aktivitaet
                // (Handy im Tiefschlaf, gerade aufgeweckt) keinen Fehlalarm
                // ausloest – ein wirklich beendeter Dienst faellt trotzdem
                // binnen einer Minute auf.
                // Version mit anzeigen: Nach einem Sideload-Update war bisher
                // nicht erkennbar, ob die neue Fassung wirklich laeuft - man
                // musste in die Android-Einstellungen (Doreen, 26.07.2026).
                val version = "v" + BuildConfig.VERSION_NAME
                statusView?.text = when {
                    letztes > 0L && alter > 60_000 ->
                        "Hey Jarvis ($version): DIENST LÄUFT NICHT (keine Rückmeldung seit " +
                        "${alter / 1000} s) – einmal stoppen und neu aktivieren."
                    status.isEmpty() -> "Hey Jarvis ($version): (noch keine Meldung vom Dienst)"
                    else -> "Hey Jarvis ($version): $status"
                }
                // Der Orb bekommt DENSELBEN Befund wie die Statuszeile:
                // "Lebenszeichen zu alt" heisst hier wie dort, dass der
                // Dienst nicht laeuft - sonst zeigte der Orb munter
                // "lauscht", waehrend die Zeile darunter das Gegenteil sagt.
                orbView?.setzeZustand(
                    OrbZustand.ausStatus(
                        status = status,
                        dienstLebt = !(letztes > 0L && alter > 60_000),
                        sprichtSeit = OrbZustand.sprichtSeit(this@MainActivity),
                        jetzt = System.currentTimeMillis(),
                    )
                )
                statusHandler.postDelayed(this, 1000)
            } else {
                statusView?.text = ""
                orbView?.setzeZustand(OrbZustand.AUS)
            }
        }
    }

    private lateinit var urlField: EditText
    private lateinit var keyField: EditText
    private lateinit var e2eField: EditText
    private lateinit var textField: EditText
    private lateinit var answerView: TextView
    private lateinit var talkButton: Button

    // v0.68: das zuletzt gefundene Angebot vom Server (null = nichts Neues bekannt).
    private var updateStand: AppUpdate.Stand? = null
    private var updateLaeuft = false

    // --- Kamera ("Zeigen/Scannen"): System-Kamera macht das Foto in voller
    // Aufloesung in eine FileProvider-Datei, danach wird es verkleinert und
    // an Jarvis geschickt. Eine Frage im Nachrichten-Feld geht mit. ---
    private var fotoRoh: File? = null

    private val takePicture =
        registerForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
            val roh = fotoRoh
            if (!ok || roh == null || !roh.exists() || roh.length() == 0L) {
                answerView.text = "Kein Foto aufgenommen."
                return@registerForActivityResult
            }
            answerView.text = "Foto wird vorbereitet …"
            val frage = textField.text.toString().trim()
            thread {
                val klein = skaliereFoto(roh)
                if (klein == null) {
                    runOnUiThread { answerView.text = "Foto konnte nicht verarbeitet werden." }
                } else {
                    runOnUiThread { answerView.text = "Sende …" }
                    requestJarvis(
                        text = if (frage.isEmpty()) null else frage,
                        audio = null,
                        image = klein,
                    )
                }
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        urlField = findViewById(R.id.serverUrl)
        keyField = findViewById(R.id.accessKey)
        e2eField = findViewById(R.id.e2eKey)
        textField = findViewById(R.id.messageText)
        answerView = findViewById(R.id.answerView)
        talkButton = findViewById(R.id.talkButton)
        statusView = findViewById(R.id.wakeStatusView)
        orbView = findViewById(R.id.voiceOrb)
        val sendButton = findViewById<Button>(R.id.sendButton)

        // URL und Schluessel merken - nur einmal eintippen.
        val prefs = getSharedPreferences("jarvis", Context.MODE_PRIVATE)
        urlField.setText(prefs.getString("url", ""))
        keyField.setText(prefs.getString("key", ""))
        e2eField.setText(prefs.getString(Krypto.FELD, ""))

        // Zugangsdaten standardmaessig ZU. Sie braucht sie nur einmal je
        // Installation, aber sie landen sonst auf jedem Screenshot - und
        // Screenshots sind ihr wichtigstes Diagnosewerkzeug.
        // Beim ERSTEN Start (nichts gespeichert) klappt der Bereich von selbst
        // auf, sonst stuende sie vor einer App ohne sichtbare Eingabefelder.
        val zugangBereich = findViewById<android.widget.LinearLayout>(R.id.zugangBereich)
        val zugangToggle = findViewById<Button>(R.id.zugangToggle)
        val nochNichtEingerichtet = (prefs.getString("url", "") ?: "").isEmpty()
        zugangBereich.visibility =
            if (nochNichtEingerichtet) android.view.View.VISIBLE else android.view.View.GONE
        zugangToggle.text =
            if (nochNichtEingerichtet) "Zugangsdaten ausblenden" else "Zugangsdaten einblenden"
        zugangToggle.setOnClickListener {
            val zu = zugangBereich.visibility != android.view.View.VISIBLE
            zugangBereich.visibility =
                if (zu) android.view.View.VISIBLE else android.view.View.GONE
            zugangToggle.text = if (zu) "Zugangsdaten ausblenden" else "Zugangsdaten einblenden"
        }

        // Seit v0.44 steht der Zugangsbereich UNTEN (Doreens Vorschlag: der
        // Platz oben gehoert dem Orb). Beim ersten Start liegt er damit
        // ausserhalb des Bildes - die Seite muss also hinscrollen, sonst
        // sieht sie eine App ohne Eingabefelder und weiss nicht, wohin.
        // post{}, weil vor dem ersten Layoutdurchgang niemand weiss, wo der
        // Knopf sitzt.
        if (nochNichtEingerichtet) {
            val seite = findViewById<android.widget.ScrollView>(R.id.seite)
            seite.post { seite.smoothScrollTo(0, zugangToggle.top) }
        }

        // Dieselbe Mechanik fuer die drei Schalter (v0.42, Doreens Wunsch:
        // "damit die App nicht so ueberladen wirkt"). Anders als bei den
        // Zugangsdaten klappt hier nie etwas von selbst auf - die Schalter
        // sind einmal gesetzt und bleiben es.
        val einstellungenBereich =
            findViewById<android.widget.LinearLayout>(R.id.einstellungenBereich)
        val einstellungenToggle = findViewById<Button>(R.id.einstellungenToggle)
        einstellungenToggle.setOnClickListener {
            val zu = einstellungenBereich.visibility != android.view.View.VISIBLE
            einstellungenBereich.visibility =
                if (zu) android.view.View.VISIBLE else android.view.View.GONE
            aktualisiereEinstellungsUebersicht()
        }

        sendButton.setOnClickListener {
            val msg = textField.text.toString().trim()
            if (msg.isEmpty()) { answerView.text = "Bitte eine Nachricht eingeben."; return@setOnClickListener }
            if (!checkFields()) return@setOnClickListener
            answerView.text = "Sende …"
            thread { requestJarvis(text = msg, audio = null) }
        }

        talkButton.setOnClickListener {
            if (isRecording) {
                stopAndSend()
            } else {
                startRecording()
            }
        }

        findViewById<Button>(R.id.cameraButton).setOnClickListener {
            if (!checkFields()) return@setOnClickListener
            try {
                val f = File(cacheDir, "foto_roh.jpg")
                if (f.exists()) f.delete()
                fotoRoh = f
                val uri = FileProvider.getUriForFile(this, "com.jarvis.app.fileprovider", f)
                takePicture.launch(uri)
            } catch (e: Exception) {
                answerView.text = "Kamera konnte nicht gestartet werden: ${e.message}"
            }
        }

        // --- v0.68: App per Knopf aktualisieren ---------------------------
        beschrifteUpdate()
        findViewById<Button>(R.id.updateButton).setOnClickListener {
            if (!checkFields()) return@setOnClickListener
            val stand = updateStand
            if (stand != null && AppUpdate.istNeuer(stand, BuildConfig.VERSION_CODE)) {
                beginneInstallation(stand)
            } else {
                sucheUpdate(true)
            }
        }

        // --- v0.31: Standort mitschicken -----------------------------------
        // Zwei Schalter muessen an sein: die Android-Berechtigung UND dieser
        // hier. Tippt sie ihn an, ohne dass die Berechtigung vorliegt, wird
        // sie danach gefragt; lehnt sie ab, bleibt der Haken einfach aus.
        findViewById<android.widget.Button>(R.id.zoneSetzenButton)?.let { b ->
            b.graphit()
            b.setOnClickListener { zoneSetzen() }
        }

        val standortSchalter = findViewById<android.widget.CheckBox>(R.id.standortSchalter)
        standortSchalter.isChecked = Standort.eingeschaltet(this) && Standort.erlaubt(this)
        standortSchalter.setOnClickListener {
            if (standortSchalter.isChecked && !Standort.erlaubt(this)) {
                standortSchalter.isChecked = false
                requestPermissions(
                    arrayOf(
                        Manifest.permission.ACCESS_FINE_LOCATION,
                        Manifest.permission.ACCESS_COARSE_LOCATION,
                    ), 3
                )
                answerView.text = "Bitte den Standortzugriff erlauben – danach den Haken erneut setzen."
                return@setOnClickListener
            }
            Standort.schalte(this, standortSchalter.isChecked)
            if (standortSchalter.isChecked) {
                Standort.anstossen(this)
                // Der Lausch-Dienst muss neu starten: Er darf nur dann orten,
                // wenn er beim Start als ortender Vordergrunddienst angemeldet
                // wurde (siehe WakeWordService.starteVordergrund).
                if (prefs.getBoolean("wake_aktiv", false)) {
                    try {
                        stopService(Intent(this, WakeWordService::class.java))
                        ContextCompat.startForegroundService(
                            this, Intent(this, WakeWordService::class.java)
                        )
                    } catch (_: Exception) {
                    }
                }
            }
            zeigeStandort()
        }

        // --- v0.32: WhatsApp mitlesen --------------------------------------
        // Gleiche Bauart wie der Standort-Schalter: Der SYSTEMzugriff auf
        // Benachrichtigungen laesst sich nur in den Android-Einstellungen
        // erteilen, deshalb fuehrt der Haken dorthin, wenn er noch fehlt.
        //
        // Die Berechtigung ist ALLES ODER NICHTS - die App koennte damit
        // technisch jede Benachrichtigung lesen. Beschraenkt wird sie im Code
        // (WhatsAppFilter), und dieser Haken ist der schnelle Ausschalter.
        val whatsappSchalter = findViewById<android.widget.CheckBox>(R.id.whatsappSchalter)
        zeigeWhatsAppStatus()

        whatsappSchalter.setOnClickListener {
            if (whatsappSchalter.isChecked && !WhatsAppLauscher.zugriffErteilt(this)) {
                whatsappSchalter.isChecked = false
                try {
                    startActivity(Intent("android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS"))
                    answerView.text =
                        "Bitte Jarvis in der Liste freigeben – danach den Haken erneut setzen."
                } catch (e: Exception) {
                    answerView.text = "Einstellungen nicht erreichbar: ${e.message}"
                }
                return@setOnClickListener
            }
            WhatsAppLauscher.setzeSchalter(this, whatsappSchalter.isChecked)
            // MESSUNG (v0.38): Ohne Lese-Recht auf Audio kann die Probe nicht
            // feststellen, ob die App an eine Sprachnachricht heraenkaeme -
            // sie meldete dann immer nur "keine Berechtigung", und die Frage
            // bliebe offen. Deshalb hier EINMAL fragen, wenn sie das
            // Mitlesen einschaltet. Lehnt sie ab, laeuft alles unveraendert
            // weiter: Die Messung meldet den Zustand, und das Mitlesen
            // haengt nicht daran.
            if (whatsappSchalter.isChecked) frageAudioRecht()
            zeigeWhatsAppStatus()
        }

        // --- v0.33: Inhalt einer dringenden Meldung laut vorlesen? ---------
        // Standard AUS. Eine dringende Meldung kann eine sehr persoenliche
        // Notlage betreffen; im Kundengespraech laut vorgelesen waere das der
        // teure Fehler. Ohne den Haken sagt Jarvis nur, DASS etwas vorliegt.
        val vorlesenSchalter = findViewById<android.widget.CheckBox>(R.id.inhaltVorlesenSchalter)
        zeigeVorlesenStatus()
        vorlesenSchalter.setOnClickListener {
            DringendAusgabe.setzeInhaltVorlesen(this, vorlesenSchalter.isChecked)
            zeigeVorlesenStatus()
        }

        // --- "Hey Jarvis" im Hintergrund: startet/stoppt den Lausch-Dienst.
        // Seit v0.6 ueber openWakeWord - KEIN Picovoice-AccessKey mehr noetig
        // (Picovoice hat sein kostenloses Konto zum 30.06.2026 abgeschafft).
        val wakeButton = findViewById<Button>(R.id.wakeButton)

        fun setzeWakeText() {
            // Kurz und ohne Symbol: Die vier Haupttasten stehen seit v0.44
            // nebeneinander, da passt keine lange Beschriftung mehr hinein.
            // Was der Knopf betrifft, sagt die Statuszeile darunter.
            wakeButton.text = if (prefs.getBoolean("wake_aktiv", false))
                "Stoppen" else "Aktivieren"
        }
        setzeWakeText()

        wakeButton.setOnClickListener {
            if (prefs.getBoolean("wake_aktiv", false)) {
                stopService(Intent(this, WakeWordService::class.java))
                prefs.edit().putBoolean("wake_aktiv", false).apply()
                setzeWakeText()
                answerView.text = "Hintergrund-Lauschen gestoppt."
                return@setOnClickListener
            }
            if (!checkFields()) return@setOnClickListener

            // Noetige Berechtigungen: Mikrofon + (ab Android 13) Benachrichtigung
            val fehlend = mutableListOf<String>()
            if (checkSelfPermission(Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED
            ) fehlend += Manifest.permission.RECORD_AUDIO
            if (Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS)
                != PackageManager.PERMISSION_GRANTED
            ) fehlend += Manifest.permission.POST_NOTIFICATIONS
            if (fehlend.isNotEmpty()) {
                requestPermissions(fehlend.toTypedArray(), 2)
                answerView.text = "Bitte die Berechtigungen erlauben und dann erneut aktivieren."
                return@setOnClickListener
            }

            prefs.edit().putString("wake_status", "").apply()
            ContextCompat.startForegroundService(this, Intent(this, WakeWordService::class.java))
            prefs.edit().putBoolean("wake_aktiv", true).apply()
            setzeWakeText()
            answerView.text = "Jarvis lauscht jetzt im Hintergrund. Sagen Sie „Hey Jarvis”, " +
                "warten Sie auf den Piep, und sprechen Sie dann Ihre Frage. " +
                "Der Dienst-Zustand erscheint unter den Knöpfen."
            statusHandler.removeCallbacks(statusRunnable)
            statusHandler.post(statusRunnable)
        }
    }

    /**
     * Zeigt an, welchen Ort die App gerade kennt - damit im Alltag ohne
     * Rateraten pruefbar ist, ob die Ortung liefert. Sie sieht hier genau
     * den Text, der an Jarvis geht.
     */
    /**
     * Beschriftet den Einstellungs-Knopf - im zugeklappten Zustand MIT dem
     * Stand der drei Schalter.
     *
     * WARUM DIE UEBERSICHT (18.08.2026): Die drei Schalter standen bisher
     * offen da, damit Doreen SIEHT, was gerade laeuft. Sie hinter einen Knopf
     * zu legen war ihr Wunsch - ohne Kurzuebersicht waere es aber ein
     * Rueckschritt: "Liest er WhatsApp gerade mit?" war im Alltag schon die
     * entscheidende Frage. Aufgeklappt entfaellt die Uebersicht, dann stehen
     * die Schalter samt ihren Erklaerungen ohnehin darunter.
     */
    private fun aktualisiereEinstellungsUebersicht() {
        val knopf = findViewById<Button>(R.id.einstellungenToggle) ?: return
        val bereich =
            findViewById<android.widget.LinearLayout>(R.id.einstellungenBereich) ?: return
        if (bereich.visibility == android.view.View.VISIBLE) {
            knopf.text = "Einstellungen ausblenden"
            return
        }
        val teile = listOf(
            "Standort" to R.id.standortSchalter,
            "WhatsApp" to R.id.whatsappSchalter,
            "Vorlesen" to R.id.inhaltVorlesenSchalter,
        ).joinToString(", ") { (name, id) ->
            val an = findViewById<android.widget.CheckBox>(id)?.isChecked == true
            name + (if (an) " an" else " aus")
        }
        knopf.text = "Einstellungen einblenden (" + teile + ")"
    }

    /**
     * v0.45: Die Zone "Zuhause" wird gesetzt, indem sie DORT STEHT.
     *
     * Kein Kartendienst, keine Adresse - die Position kommt vom Geraet und
     * bleibt darauf. Gemessen wird synchron in einem Hintergrund-Thread
     * (bis zu 20 Sekunden), deshalb die Zwischenmeldung: Ohne sie sieht ein
     * laufender Fix nach einem toten Knopf aus.
     */
    private fun zoneSetzen() {
        val feld = findViewById<TextView>(R.id.zoneInfo)
        if (!Standort.erlaubt(this) || !Standort.eingeschaltet(this)) {
            feld?.text = "Zone: erst den Standort einschalten."
            return
        }
        feld?.text = "Zone: Position wird gemessen …"
        val app = applicationContext
        Thread {
            val pos = try { Standort.positionJetzt(app) } catch (_: Throwable) { null }
            runOnUiThread {
                if (pos == null) {
                    feld?.text = "Zone: keine Position bekommen – draussen noch einmal versuchen."
                    return@runOnUiThread
                }
                val genau = if (pos.hasAccuracy()) pos.accuracy else -1f
                // Ist der Fix ungenauer als der Radius, saesse die Zone
                // irgendwo - und jede spaetere Entscheidung waere geraten.
                if (genau > Geofence.RADIUS_STANDARD_M) {
                    feld?.text = "Zone: Ortung zu ungenau (" + genau.toInt() +
                                 " m) – bitte draussen erneut versuchen."
                    return@runOnUiThread
                }
                Geofence.setzeZone(app, "Zuhause", pos)
                zeigeZonen()
            }
        }.start()
    }

    /**
     * Zeigt, welche Zonen es gibt und wo Jarvis sie gerade sieht.
     *
     * Ohne diese Anzeige waere im Alltag nicht pruefbar, ob die Zonen
     * ueberhaupt etwas tun - dieselbe Ueberlegung wie bei der Standort- und
     * der WhatsApp-Zeile. Auf dem Handy gibt es kein lesbares Log.
     */
    private fun zeigeZonen() {
        val feld = findViewById<TextView>(R.id.zoneInfo) ?: return
        val liste = Geofence.zonen(this)
        // NICHT MEHR ALLE AUFZAEHLEN: Seit dem 30.08.2026 sind es 22 statt
        // einer - eine Zeile mit 22 Namen ist unlesbar. Interessant ist,
        // wie viele es gibt und wo Jarvis sie gerade sieht.
        val hier = liste.filter { Geofence.zustand(this, it.name) == "drin" }
        feld.text = if (liste.isEmpty()) {
            "Zone: noch keine – in der Wohnung auf „Hier ist Zuhause“ tippen."
        } else {
            val vomServer = Geofence.serverZonen(this).size
            val wo = when {
                hier.isEmpty() -> "gerade in keiner"
                else -> "gerade in: " + hier.joinToString(", ") { it.name }
            }
            "Zonen: " + liste.size + " (" + vomServer + " vom Server) – " + wo
        }
    }

    private fun zeigeStandort() {
        aktualisiereEinstellungsUebersicht()
        zeigeZonen()
        val feld = findViewById<TextView>(R.id.standortInfo) ?: return
        val schalter = findViewById<android.widget.CheckBox>(R.id.standortSchalter)
        schalter?.isChecked = Standort.eingeschaltet(this) && Standort.erlaubt(this)
        feld.text = when {
            !Standort.erlaubt(this) -> "Standort: nicht erlaubt – Jarvis fragt unterwegs nach dem Ort."
            !Standort.eingeschaltet(this) -> "Standort: abgeschaltet."
            else -> {
                val ort = Standort.text(this)
                val alter = Standort.alterMinuten(this)
                when {
                    ort.isNotEmpty() && alter <= 0 -> "Standort: $ort (gerade eben)"
                    ort.isNotEmpty() -> "Standort: $ort (vor $alter Min.)"
                    else -> "Standort: wird ermittelt …"
                }
            }
        }
    }

    /**
     * Skaliert das Kamerafoto auf maximal ~2000 Pixel Kante (haelt es unter
     * dem Server-Limit, reicht fuer Kleingedrucktes auf Etiketten) und
     * wendet die EXIF-Drehung an - sonst kaeme ein hochkant aufgenommenes
     * Dokument um 90 Grad gedreht bei der Auswertung an.
     */
    private fun skaliereFoto(roh: File): File? {
        return try {
            val grenzen = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(roh.absolutePath, grenzen)
            val maxKante = maxOf(grenzen.outWidth, grenzen.outHeight)
            var sample = 1
            while (maxKante / sample > 2000) sample *= 2
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            var bmp = BitmapFactory.decodeFile(roh.absolutePath, opts) ?: return null

            val drehung = when (
                ExifInterface(roh.absolutePath).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL
                )
            ) {
                ExifInterface.ORIENTATION_ROTATE_90 -> 90f
                ExifInterface.ORIENTATION_ROTATE_180 -> 180f
                ExifInterface.ORIENTATION_ROTATE_270 -> 270f
                else -> 0f
            }
            if (drehung != 0f) {
                val m = Matrix().apply { postRotate(drehung) }
                bmp = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
            }

            val ziel = File(cacheDir, "foto_klein.jpg")
            ziel.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 85, it) }
            bmp.recycle()
            ziel
        } catch (e: Exception) {
            null
        }
    }

    /** Prueft URL+Key, speichert sie und gibt true zurueck, wenn beides da ist. */
    private fun checkFields(): Boolean {
        val base = urlField.text.toString().trim().trimEnd('/')
        val key = keyField.text.toString().trim()
        if (base.isEmpty() || key.isEmpty()) {
            answerView.text = "Bitte Server-URL und Schluessel ausfuellen."
            return false
        }
        // Der E2E-Schluessel ist FREIWILLIG: leer bedeutet unverschluesselt
        // wie bisher. Ein offensichtlich falscher Wert wird aber sofort
        // gemeldet statt erst beim naechsten Zuruf - eine verschluckte
        // Antwort waere schwer zuzuordnen.
        val e2e = e2eField.text.toString().trim()
        if (e2e.isNotEmpty()) {
            val laenge = try {
                android.util.Base64.decode(e2e, android.util.Base64.NO_WRAP).size
            } catch (ex: Exception) {
                -1
            }
            if (laenge != 32) {
                answerView.text =
                    "Der E2E-Schlüssel sieht nicht richtig aus (erwartet: 32 Byte als " +
                    "base64, wie von crypto_utils.py erzeugt). Feld leeren = unverschlüsselt."
                return false
            }
        }
        getSharedPreferences("jarvis", Context.MODE_PRIVATE).edit()
            .putString("url", base).putString("key", key)
            .putString(Krypto.FELD, e2e).apply()
        return true
    }

    // --- Aufnahme -----------------------------------------------------------

    private fun startRecording() {
        if (!checkFields()) return
        // Mikrofon-Berechtigung sicherstellen.
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), 1)
            answerView.text = "Bitte die Mikrofon-Berechtigung erlauben und dann erneut auf Sprechen tippen."
            return
        }
        try {
            val file = File(cacheDir, "aufnahme.m4a")
            @Suppress("DEPRECATION")
            val rec = MediaRecorder()
            rec.setAudioSource(MediaRecorder.AudioSource.MIC)
            rec.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            rec.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            rec.setAudioEncodingBitRate(128000)
            rec.setAudioSamplingRate(44100)
            rec.setOutputFile(file.absolutePath)
            rec.prepare()
            rec.start()
            recorder = rec
            audioFile = file
            isRecording = true
            talkButton.text = "Beenden"
            answerView.text = "Ich höre zu …"
        } catch (e: Exception) {
            answerView.text = "Aufnahme konnte nicht starten: ${e.message}"
            releaseRecorder()
        }
    }

    private fun stopAndSend() {
        val file = try {
            recorder?.stop()
            audioFile
        } catch (e: Exception) {
            null
        } finally {
            releaseRecorder()
        }
        talkButton.text = "Sprechen"
        if (file == null || !file.exists() || file.length() == 0L) {
            answerView.text = "Die Aufnahme war leer – bitte nochmal versuchen."
            return
        }
        answerView.text = "Sende …"
        thread { requestJarvis(text = null, audio = file) }
    }

    private fun releaseRecorder() {
        try { recorder?.release() } catch (_: Exception) {}
        recorder = null
        isRecording = false
    }

    // --- Anfrage an den Server ---------------------------------------------

    private fun requestJarvis(text: String?, audio: File?, image: File? = null) {
        val base = urlField.text.toString().trim().trimEnd('/')
        val key = keyField.text.toString().trim()

        // Satzweise Antwort: Jarvis faengt an zu sprechen, sobald der erste
        // Satz steht, statt die komplette Antwort abzuwarten (server-seitig
        // ~4,9 s statt ~9,2 s bis zum ersten Ton). Auch Fotos laufen hier
        // durch: deren Auswertung selbst streamt zwar nicht (Vision braucht
        // die komplette Antwort inkl. Werkzeugen), aber die Vertonung erfolgt
        // blockweise – bei langen Bildbeschreibungen mehrere Sekunden frueher.
        // Kommt kein einziger Block an, faellt es unten auf /assistant
        // zurueck – die Antwort kann also nie ganz ausbleiben.
        // v0.31: Was die App an Ort kennt, geht mit - leer, wenn die Ortung
        // aus oder nicht erlaubt ist (dann fragt Jarvis wie bisher nach).
        val ort = Standort.text(this)

        run {
            val gestreamt = StreamClient.ask(
                ctx = this, client = client, base = base, key = key,
                text = text, audio = audio, cacheDir = cacheDir,
                blockiereBisGesprochen = false, image = image,
                standort = ort,
                onText = { laufend -> runOnUiThread { answerView.text = laufend } },
            )
            if (gestreamt) return
            runOnUiThread { answerView.text = "Sende … (klassisch)" }
        }
        // Eine Kennung fuer diese Sende-Aktion - bleibt ueber alle Wiederhol-
        // Versuche GLEICH, damit der Server bei einem Retry die schon fertige
        // Antwort zurueckgibt statt neu zu verarbeiten (Idempotenz).
        val requestId = UUID.randomUUID().toString()
        val maxVersuche = 3
        var letzterFehler = ""

        for (versuch in 1..maxVersuche) {
            try {
                val e2e = Krypto.aktiv(this)
                val bodyBuilder = MultipartBody.Builder().setType(MultipartBody.FORM)
                    .addFormDataPart("key", key)
                    .addFormDataPart("request_id", requestId)
                if (e2e) bodyBuilder.addFormDataPart("e2e", "1")
                if (Sprachausgabe.imAuto(this)) bodyBuilder.addFormDataPart("auto", "1")
                if (!text.isNullOrEmpty()) bodyBuilder.addFormDataPart(
                    "text", if (e2e) Krypto.verschluesselnText(this, text) else text
                )
                if (ort.isNotEmpty()) bodyBuilder.addFormDataPart(
                    "standort", if (e2e) Krypto.verschluesselnText(this, ort) else ort
                )
                if (audio != null) bodyBuilder.addFormDataPart(
                    "audio", "aufnahme.m4a",
                    if (e2e) Krypto.verschluesselnRoh(this, audio.readBytes())
                        .toRequestBody("audio/mp4".toMediaType())
                    else audio.asRequestBody("audio/mp4".toMediaType())
                )
                if (image != null) bodyBuilder.addFormDataPart(
                    "image", "foto.jpg",
                    if (e2e) Krypto.verschluesselnRoh(this, image.readBytes())
                        .toRequestBody("image/jpeg".toMediaType())
                    else image.asRequestBody("image/jpeg".toMediaType())
                )

                val request = Request.Builder()
                    .url("$base/assistant")
                    .addHeader("ngrok-skip-browser-warning", "true")
                    .post(bodyBuilder.build())
                    .build()

                client.newCall(request).execute().use { resp ->
                    val respBody = resp.body?.string() ?: ""
                    if (!resp.isSuccessful) {
                        runOnUiThread { answerView.text = "Fehler ${resp.code}: $respBody" }
                        return
                    }
                    val json = Krypto.auspacken(this, JSONObject(respBody))
                    val answer = json.optString("text", respBody)
                    val audioB64 = if (json.isNull("audio_base64")) null
                                   else json.optString("audio_base64", null)
                    runOnUiThread { answerView.text = answer }
                    if (audioB64 != null) playAudio(audioB64)
                }
                return  // Erfolg
            } catch (e: IOException) {
                // Verbindungsabbruch (z. B. kurzer VPN-Aussetzer). Kurz warten
                // und mit DERSELBEN request_id erneut versuchen.
                letzterFehler = e.message ?: "Verbindung unterbrochen"
                if (versuch < maxVersuche) {
                    runOnUiThread {
                        answerView.text = "Verbindung kurz gestört – ich versuche es erneut … ($versuch)"
                    }
                    try { Thread.sleep(2500) } catch (_: InterruptedException) {}
                }
            } catch (e: Exception) {
                runOnUiThread { answerView.text = "Fehler: ${e.message}" }
                return
            }
        }
        runOnUiThread {
            answerView.text = "Verbindung ließ sich nicht stabil aufbauen: $letzterFehler"
        }
    }

    // --- Sprachantwort abspielen -------------------------------------------

    private fun playAudio(b64: String) {
        try {
            val bytes = Base64.decode(b64, Base64.DEFAULT)
            val tmp = File(cacheDir, "antwort.mp3")
            tmp.writeBytes(bytes)
            player?.release()
            Sprachausgabe.fokusAnfordern(this)
            val mp = MediaPlayer()
            mp.setAudioAttributes(Sprachausgabe.attribute(this))
            mp.setDataSource(tmp.absolutePath)
            mp.setOnCompletionListener {
                it.release()
                if (player === it) player = null
                Sprachausgabe.fokusFreigeben(this)
            }
            mp.prepare()
            mp.start()
            player = mp
        } catch (e: Exception) {
            // Antworttext steht ja schon da - Tonausfall ist nicht schlimm.
            // Der Fokus muss trotzdem zurueck, sonst bleibt die Musik leise.
            Sprachausgabe.fokusFreigeben(this)
        }
    }

    override fun onResume() {
        super.onResume()
        // SELBSTHEILUNG: Ein App-Update oder ein Neustart des Handys beendet
        // laufende Hintergrunddienste – der Schalter stand danach weiter auf
        // "aktiv", aber es lauschte nichts mehr (genau so am 25.07.2026
        // passiert: "Hey Jarvis" blieb stumm, beim Server kam gar keine
        // Anfrage an). Ist das Lauschen eingeschaltet, wird der Dienst beim
        // Öffnen der App daher vorsorglich neu gestartet. Läuft er bereits,
        // ist das ein No-Op (WakeWordService.starteLauschen steigt bei
        // aktivem Dienst sofort wieder aus).
        val prefs = getSharedPreferences("jarvis", Context.MODE_PRIVATE)
        if (prefs.getBoolean("wake_aktiv", false)) {
            try {
                ContextCompat.startForegroundService(
                    this, Intent(this, WakeWordService::class.java)
                )
            } catch (_: Exception) {
            }
        }
        statusHandler.removeCallbacks(statusRunnable)
        statusHandler.post(statusRunnable)
        // Beim Oeffnen der App gleich einen frischen Ort anstossen (v0.31) -
        // dann steht er schon bereit, wenn sie direkt danach etwas fragt.
        Standort.anstossen(this)
        zeigeStandort()
        // Der Benachrichtigungs-Zugriff wird in den SYSTEMeinstellungen
        // erteilt - beim Zurueckkommen muss der Haken das widerspiegeln,
        // sonst sieht es aus, als haette das Freigeben nichts bewirkt.
        zeigeWhatsAppStatus()
        zeigePostfach()
        sucheUpdate(false)
    }

    // --- v0.68: Aktualisieren per Knopf ---------------------------------------

    private fun beschrifteUpdate() {
        findViewById<Button>(R.id.updateButton)?.text = AppUpdate.beschriftung(
            updateStand, BuildConfig.VERSION_CODE, BuildConfig.VERSION_NAME
        )
    }

    /**
     * Fragt den Server nach einer neueren Version. `vonHand` = sie hat getippt
     * und bekommt in jedem Fall eine Antwort; beim Oeffnen der App bleibt es
     * still, sonst meldete jeder Funkloch-Start einen Fehler.
     */
    private fun sucheUpdate(vonHand: Boolean) {
        if (updateLaeuft) return
        val prefs = getSharedPreferences("jarvis", Context.MODE_PRIVATE)
        val basis = prefs.getString("url", "") ?: ""
        val key = prefs.getString("key", "") ?: ""
        if (basis.isEmpty() || key.isEmpty()) return
        if (vonHand) answerView.text = "Ich sehe nach einer neuen Version …"
        thread {
            val meldung = try {
                val stand = AppUpdate.frage(client, basis, key)
                updateStand = stand
                if (stand != null && AppUpdate.istNeuer(stand, BuildConfig.VERSION_CODE))
                    "Version ${stand.version} liegt bereit. Bitte noch einmal auf den Knopf tippen."
                else "Sie haben die neueste Version (v${BuildConfig.VERSION_NAME})."
            } catch (_: Exception) {
                "Der Server ist gerade nicht erreichbar – bitte später noch einmal."
            }
            runOnUiThread {
                if (!updateLaeuft) beschrifteUpdate()
                if (vonHand) answerView.text = meldung
            }
        }
    }

    /** Laedt die neue Version und uebergibt sie Android; dort bestaetigt SIE. */
    private fun beginneInstallation(stand: AppUpdate.Stand) {
        if (updateLaeuft) return
        // Einmalige Android-Erlaubnis "Installieren aus dieser Quelle" - VOR
        // dem Herunterladen, sonst laedt sie 20 MB fuer nichts.
        if (!packageManager.canRequestPackageInstalls()) {
            answerView.text = "Android fragt einmalig um Erlaubnis: Bitte bei Jarvis den Schalter " +
                "einschalten, zurückgehen und noch einmal auf den Knopf tippen."
            try {
                startActivity(
                    Intent(
                        android.provider.Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                        android.net.Uri.parse("package:$packageName")
                    )
                )
            } catch (e: Exception) {
                answerView.text = "Einstellungen nicht erreichbar: ${e.message}"
            }
            return
        }
        val prefs = getSharedPreferences("jarvis", Context.MODE_PRIVATE)
        val basis = prefs.getString("url", "") ?: ""
        val key = prefs.getString("key", "") ?: ""
        val knopf = findViewById<Button>(R.id.updateButton)
        updateLaeuft = true
        knopf.isEnabled = false
        answerView.text = "Version ${stand.version} wird geladen …"
        thread {
            val ziel = File(cacheDir, "jarvis-update.apk")
            val fehler = try {
                AppUpdate.lade(client, basis, key, stand, ziel) { prozent ->
                    runOnUiThread { knopf.text = "Wird geladen … $prozent %" }
                }
                null
            } catch (e: Exception) {
                e.message ?: "unbekannter Fehler"
            }
            runOnUiThread {
                updateLaeuft = false
                knopf.isEnabled = true
                beschrifteUpdate()
                if (fehler != null) {
                    answerView.text =
                        "Das Laden hat nicht geklappt ($fehler). Bitte noch einmal versuchen."
                    return@runOnUiThread
                }
                try {
                    val uri = FileProvider.getUriForFile(
                        this, "com.jarvis.app.fileprovider", ziel
                    )
                    startActivity(
                        Intent(Intent.ACTION_VIEW)
                            .setDataAndType(uri, "application/vnd.android.package-archive")
                            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    )
                    answerView.text = "Bitte im Android-Fenster auf „Aktualisieren“ tippen."
                } catch (e: Exception) {
                    answerView.text = "Installation konnte nicht geöffnet werden: ${e.message}"
                }
            }
        }
    }

    /** Haken und Hinweis zum lauten Vorlesen dringender Meldungen. */
    private fun zeigeVorlesenStatus() {
        aktualisiereEinstellungsUebersicht()
        val schalter = findViewById<android.widget.CheckBox>(R.id.inhaltVorlesenSchalter) ?: return
        val info = findViewById<TextView>(R.id.inhaltVorlesenInfo) ?: return
        val an = DringendAusgabe.inhaltVorlesen(this)
        schalter.isChecked = an
        // Die Beschriftung sagt, WAS der Schalter tut; diese Zeile, was
        // gerade PASSIERT. Frueher stand in der Beschriftung "(nur wenn Sie
        // allein sind)" - das las sich wie eine Bedingung, die die App
        // pruefen wuerde, und stand im Widerspruch zur Warnung darunter.
        // Ob jemand danebensteht, kann die App nicht wissen.
        info.text = if (an)
            "Achtung: Der Inhalt wird jedes Mal laut vorgelesen – auch wenn " +
                "jemand daneben steht. Die App kann das nicht erkennen."
        else
            "Jarvis meldet nur, dass etwas vorliegt. Den Inhalt sehen Sie hier."
    }

    /**
     * Einmal nach dem Lese-Recht fuer Audio fragen (v0.38, nur fuer die
     * Sprachnachrichten-MESSUNG).
     *
     * Ohne dieses Recht kann die Probe nicht unterscheiden, ob WhatsApps
     * Ordner unerreichbar IST oder ob nur uns die Berechtigung fehlt - die
     * Messung waere wertlos. Eine Ablehnung ist folgenlos: Es wird dann
     * "berechtigung=nein" gemeldet, und Mitlesen, Antworten und alles
     * uebrige laufen unveraendert.
     */
    private fun frageAudioRecht() {
        val recht = if (Build.VERSION.SDK_INT >= 33) {
            Manifest.permission.READ_MEDIA_AUDIO
        } else {
            @Suppress("DEPRECATION")
            Manifest.permission.READ_EXTERNAL_STORAGE
        }
        if (checkSelfPermission(recht) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(recht), 4)
        }
    }

    /** Haken und Hinweis zum WhatsApp-Mitlesen auf den aktuellen Stand bringen. */
    private fun zeigeWhatsAppStatus() {
        aktualisiereEinstellungsUebersicht()
        val schalter = findViewById<android.widget.CheckBox>(R.id.whatsappSchalter) ?: return
        val info = findViewById<TextView>(R.id.whatsappInfo) ?: return
        val erteilt = WhatsAppLauscher.zugriffErteilt(this)
        schalter.isChecked = WhatsAppLauscher.istEingeschaltet(this) && erteilt
        info.text = when {
            !erteilt -> "Zugriff auf Benachrichtigungen fehlt noch."
            WhatsAppLauscher.istEingeschaltet(this) ->
                "Liest eingehende WhatsApp-Nachrichten mit. Sagt eine Kundin " +
                    "einen Termin von heute oder morgen ab, klingelt es."
            else -> "Zugriff erteilt, Mitlesen ist aus."
        }
    }

    /**
     * Faerbt eine zur Laufzeit erzeugte Taste im Graphit der App
     * (Doreens Wahl vom 18.08.2026). Die Tasten im Layout tragen dasselbe
     * ueber android:background - hier geht das nicht, weil die Tasten des
     * Postfachs erst beim Anzeigen entstehen.
     *
     * Ohne diese Funktion haette die App graphitfarbene Haupttasten ueber
     * hellgrauen Postfach-Tasten - genau der halbe Anstrich, der schlimmer
     * aussieht als gar keiner.
     *
     * stateListAnimator = null: Die Standard-Taste hebt sich beim Antippen
     * leicht an (Schattenwurf). Mit einer flachen eigenen Hintergrundgrafik
     * sieht das nach einem Fehler aus; die Rueckmeldung liefert stattdessen
     * der Gedrueckt-Zustand der Grafik selbst.
     */
    private fun Button.graphit(): Button = apply {
        setBackgroundResource(R.drawable.taste_graphit)
        setTextColor(context.getColor(R.color.taste_schrift))
        stateListAnimator = null
        // Keine Versalien: AppCompat schreibt Tastentexte sonst gross,
        // was im Layout eigens abgeschaltet wird. Ohne diese Zeile
        // saehen die Postfach-Tasten anders aus als alle anderen.
        isAllCaps = false
    }

    /**
     * Zeigt die Nachrichten, die Jarvis von sich aus geschickt hat
     * (Briefings, Manus-Ergebnisse) - seit v0.22 an Telegrams Stelle.
     * Bewusst programmatisch statt mit einer Listen-Mechanik: Es sind
     * hoechstens ein paar Dutzend Eintraege in einer ohnehin scrollenden
     * Seite.
     */
    private fun zeigePostfach() {
        val liste = findViewById<android.widget.LinearLayout>(R.id.postfachListe) ?: return
        liste.removeAllViews()
        val nachrichten = Postfach.alle(this)
        if (nachrichten.isEmpty()) {
            liste.addView(TextView(this).apply {
                text = "Noch nichts. Briefings und fertige Manus-Aufträge landen hier."
                textSize = 13f
                setTypeface(null, android.graphics.Typeface.ITALIC)
            })
            return
        }
        // "Alle löschen" nur zeigen, wenn es etwas zu löschen gibt. Anders als
        // beim Löschen einer einzelnen Nachricht wird hier nachgefragt - ein
        // Fehlgriff würde sonst ein noch ungelesenes Manus-Ergebnis mitnehmen.
        liste.addView(Button(this).apply {
            text = "Alle löschen"
            graphit()
            setOnClickListener {
                android.app.AlertDialog.Builder(this@MainActivity)
                    .setTitle("Alle Nachrichten löschen?")
                    .setMessage(
                        "Entfernt ${nachrichten.size} Nachricht(en) aus dieser " +
                        "Anzeige. Jarvis' Gedächtnis bleibt davon unberührt."
                    )
                    .setPositiveButton("Löschen") { _, _ ->
                        Postfach.alleLoeschen(this@MainActivity)
                        zeigePostfach()
                    }
                    .setNegativeButton("Abbrechen", null)
                    .show()
            }
        })
        val format = java.text.SimpleDateFormat("dd.MM., HH:mm", java.util.Locale.GERMANY)
        nachrichten.forEach { n ->
            liste.addView(TextView(this).apply {
                text = "${n.titel} · ${format.format(java.util.Date(n.zeit))}"
                textSize = 15f
                setTypeface(null, android.graphics.Typeface.BOLD)
                setPadding(0, 20, 0, 2)
            })
            liste.addView(TextView(this).apply {
                text = n.text
                textSize = 15f
                setTextIsSelectable(true)   // zum Kopieren, z. B. Einkaufsliste
                // Internetadressen antippbar machen (Doreens Entscheidung vom
                // 30.07.2026). Bis v0.27 standen Links hier nur als Text -
                // sie haette sie abtippen muessen.
                //
                // WICHTIG: Linkify NACH dem Setzen von `text` aufrufen. Die
                // XML-/Property-Variante `autoLink` wirkt nur auf Text, der
                // DANACH gesetzt wird - hier waere sie wirkungslos geblieben.
                // addLinks setzt die LinkMovementMethod gleich mit.
                //
                // Serverseitig entstehen solche Nachrichten NICHT, wenn die
                // Antwort aus ihrem Postfach gebaut wurde (main._aus_dem_postfach) -
                // ein Link aus einer fremden Mail wird hier also gar nicht
                // erst antippbar.
                android.text.util.Linkify.addLinks(
                    this, android.text.util.Linkify.WEB_URLS
                )
            })
            // Anhören und Löschen nebeneinander, damit eine Nachricht nicht
            // über zwei Knopfreihen auseinanderläuft.
            liste.addView(android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                val audio = n.audioDatei
                if (audio != null && File(audio).exists()) {
                    addView(Button(this@MainActivity).apply {
                        text = "▶ Anhören"
                        graphit()
                        setOnClickListener { spieleDatei(audio) }
                    })
                }
                addView(Button(this@MainActivity).apply {
                    text = "Löschen"
                    graphit()
                    // Bewusst ohne Rückfrage: Es geht um EINE Zeile in einer
                    // Anzeige, nichts Unwiederbringliches - eine Nachfrage bei
                    // jedem Antippen wäre genau die Zumutung, die sie am
                    // 27.07. gerügt hat.
                    setOnClickListener {
                        Postfach.loeschen(this@MainActivity, n.id)
                        zeigePostfach()
                    }
                })
            })
        }
    }

    /** Spielt eine lokal abgelegte Nachricht (z. B. das Briefing) ab. */
    private fun spieleDatei(pfad: String) {
        try {
            player?.release()
            Sprachausgabe.fokusAnfordern(this)
            player = MediaPlayer().apply {
                setAudioAttributes(Sprachausgabe.attribute(this@MainActivity))
                setDataSource(pfad)
                setOnCompletionListener {
                    Sprachausgabe.fokusFreigeben(this@MainActivity)
                }
                prepare()
                start()
            }
        } catch (e: Exception) {
            Sprachausgabe.fokusFreigeben(this)
            answerView.text = "Konnte die Aufnahme nicht abspielen: $e"
        }
    }

    override fun onPause() {
        super.onPause()
        statusHandler.removeCallbacks(statusRunnable)
    }

    override fun onDestroy() {
        super.onDestroy()
        statusHandler.removeCallbacks(statusRunnable)
        releaseRecorder()
        try { player?.release() } catch (_: Exception) {}
        player = null
    }
}
