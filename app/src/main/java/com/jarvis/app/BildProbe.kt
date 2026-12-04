package com.jarvis.app

import android.app.Notification
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Bundle
import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import kotlin.concurrent.thread

/**
 * MESSUNG (v0.66, 04.12.2026): Steckt in WhatsApps Benachrichtigung ein
 * LESBARES Bild?
 *
 * WOZU
 * ----
 * Bei Fotos und Videos bekommt Jarvis heute nur den Platzhalter ("📷 Foto",
 * "🎥 Video (0:21)"). An WhatsApps Medienordner kommt die App nachweislich
 * nicht heran (Messung v0.38, 11./12.08.2026: Ordner sichtbar, kein
 * Unterordner lesbar, Medienspeicher 0). Ungeprueft ist der zweite Ort:
 * WhatsApp zeigt in der Benachrichtigung oft ein Vorschaubild. Ob die App das
 * oeffnen darf, entscheidet Android auf IHREM Geraet - also wird dort gemessen.
 *
 * Zwei moegliche Stellen:
 *   1. EXTRA_MESSAGES: Nachrichten des Chats als Bundle, je mit Feldern
 *      "type" (z. B. image/jpeg) und "uri" (content://...). Ob die URI fuer
 *      einen Benachrichtigungs-Lauscher freigegeben ist, ist die eigentliche
 *      Frage.
 *   2. EXTRA_PICTURE: ein fertiges Bild (BigPictureStyle).
 *
 * WAS HIER PASSIERT: NICHTS AUSSER MESSEN
 * ---------------------------------------
 * Ein Bild wird hoechstens GEOEFFNET und seine Groesse gezaehlt - nichts davon
 * wird gespeichert oder uebertragen. An den Server gehen ein Ergebniswort und
 * eine technische Notiz: Dateiart, Anbieter der URI (ohne Pfad), Bytezahl,
 * Fehlerklasse. KEIN Bild, KEIN Absender, KEIN Text.
 */
object BildProbe {

    private val MEDIUM = Regex(
        """(📷|🎥|📹|👾|\bfoto\b|\bphoto\b|\bvideo\b|\bbild\b|\bgif\b)""",
        RegexOption.IGNORE_CASE,
    )

    /**
     * Sieht dieser Benachrichtigungstext nach Foto/Video aus?
     * Oeffentlich fuer den Test im Cloud-Build (Laptop hat keine Java-Kette).
     */
    fun istMedium(text: String): Boolean = MEDIUM.containsMatchIn(text)

    /** Hoechstens alle 10 Minuten eine Messung - genug Proben ueber ein paar
     *  Tage, ohne dass jedes Foto eines Gruppenchats eine Zeile erzeugt. */
    private const val ABSTAND_MS = 10L * 60 * 1000
    private const val PREFS = "jarvis"
    private const val ZULETZT = "bildprobe_zuletzt"

    /** Hoechstens so viele Bytes lesen - zum Zaehlen, verworfen sofort. */
    private const val LESE_DECKEL = 20L * 1024 * 1024

    private val client = OkHttpClient()

    fun vielleichtMessen(ctx: Context, text: String, n: Notification?) {
        if (n == null || !istMedium(text)) return
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val jetzt = System.currentTimeMillis()
        if (jetzt - prefs.getLong(ZULETZT, 0L) < ABSTAND_MS) return
        prefs.edit().putLong(ZULETZT, jetzt).apply()
        val art = artVon(text)
        thread {
            try {
                val (ergebnis, detail) = messen(ctx, n)
                melden(ctx, ergebnis, "art=$art; $detail")
            } catch (_: Throwable) {
                // Eine verlorene Messzeile ist folgenlos - die Messung darf
                // das Mitlesen nie stoeren.
            }
        }
    }

    /** Foto, Video oder sonstiges - nur das Wort, nie der Text. */
    fun artVon(text: String): String {
        val t = text.lowercase()
        return when {
            "🎥" in t || "📹" in t || "video" in t -> "video"
            "📷" in t || "foto" in t || "photo" in t || "bild" in t -> "foto"
            else -> "sonst"
        }
    }

    /** Nur der Anbieter einer content://-URI, ohne Pfad (kein Dateiname). */
    fun anbieter(uri: String): String {
        val ohne = uri.substringAfter("://", uri)
        return ohne.substringBefore('/').ifEmpty { "?" }
    }

    /** Ergebniswort aus den Einzelbefunden - rein, damit testbar.
     *  lesbar   = mindestens eine Bild-URI liess sich oeffnen (Bytes > 0)
     *  bild_da  = fertiges Bild (EXTRA_PICTURE) liegt bei
     *  gesperrt = URI vorhanden, Oeffnen verweigert
     *  kein_bild = weder URI noch Bild in der Benachrichtigung */
    fun ergebnis(urisLesbar: Int, urisGesperrt: Int, bildDa: Boolean): String = when {
        urisLesbar > 0 -> "lesbar"
        bildDa -> "bild_da"
        urisGesperrt > 0 -> "gesperrt"
        else -> "kein_bild"
    }

    @Suppress("DEPRECATION")
    fun messen(ctx: Context, n: Notification): Pair<String, String> {
        val extras = n.extras ?: Bundle()
        val notizen = StringBuilder()
        var lesbar = 0
        var gesperrt = 0

        val nachrichten = try {
            extras.getParcelableArray(Notification.EXTRA_MESSAGES)
        } catch (_: Throwable) { null }
        notizen.append("nachrichten=").append(nachrichten?.size ?: 0)
        var mitDaten = 0
        nachrichten?.forEach { p ->
            val b = p as? Bundle ?: return@forEach
            val typ = b.getString("type") ?: return@forEach
            val uri = try { b.getParcelable<Uri>("uri") } catch (_: Throwable) { null }
            mitDaten++
            notizen.append("; ").append(typ)
            if (uri == null) {
                notizen.append(" ohne uri")
                return@forEach
            }
            notizen.append(" @").append(anbieter(uri.toString()))
            try {
                val bytes = ctx.contentResolver.openInputStream(uri)?.use { ein ->
                    val puffer = ByteArray(64 * 1024)
                    var summe = 0L
                    while (summe < LESE_DECKEL) {
                        val r = ein.read(puffer)
                        if (r < 0) break
                        summe += r
                    }
                    summe
                } ?: -1L
                if (bytes > 0) {
                    lesbar++
                    notizen.append(" lesbar ").append(bytes).append(" B")
                } else {
                    gesperrt++
                    notizen.append(" leer")
                }
            } catch (e: Throwable) {
                gesperrt++
                notizen.append(" Fehler(").append(e.javaClass.simpleName).append(")")
            }
        }
        notizen.append("; mit_daten=").append(mitDaten)

        val bild = try { extras.getParcelable<Bitmap>(Notification.EXTRA_PICTURE) } catch (_: Throwable) { null }
        val bildDa = bild != null
        notizen.append("; picture=")
        if (bild != null) notizen.append(bild.width).append("x").append(bild.height) else notizen.append("nein")

        // Welche Felder WhatsApp ueberhaupt mitgibt - nur die NAMEN, falls das
        // Bild unter einem unerwarteten Schluessel steckt.
        val namen = try {
            extras.keySet().filter { it.startsWith("android.") }.map { it.removePrefix("android.") }.sorted()
        } catch (_: Throwable) { emptyList() }
        notizen.append("; felder=").append(namen.joinToString(","))

        return ergebnis(lesbar, gesperrt, bildDa) to notizen.toString()
    }

    private fun melden(ctx: Context, ergebnis: String, detail: String) {
        val prefs = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val basis = (prefs.getString("url", "") ?: "").trim().trimEnd('/')
        val key = prefs.getString("key", "") ?: ""
        if (basis.isEmpty() || key.isEmpty()) return
        client.newCall(
            Request.Builder()
                .url("$basis/whatsapp-bild-messung")
                .addHeader("ngrok-skip-browser-warning", "true")
                .post(
                    FormBody.Builder()
                        .add("key", key)
                        .add("ergebnis", ergebnis)
                        .add("detail", detail.take(600))
                        .build()
                )
                .build()
        ).execute().close()
    }
}
