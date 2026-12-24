package com.jarvis.app

import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.URLEncoder
import java.security.MessageDigest

/**
 * v0.68: Die App aktualisiert sich per Knopf (Doreens Wunsch vom 24.12.2026) -
 * vorher kam jede Version als Datei ueber Telegram.
 *
 * Ablauf: /app-version fragen, bei einer neueren Version die Datei von /app
 * holen, Pruefsumme vergleichen und sie Android uebergeben. Installiert wird
 * NIE von selbst: Android zeigt seine eigene Rueckfrage, und es lehnt eine
 * Datei mit fremder Signatur ab.
 *
 * Hier steht nur, was sich ohne Handy pruefen laesst (AppUpdateTest); die
 * Taste selbst sitzt in MainActivity.
 */
object AppUpdate {

    data class Stand(val version: String, val code: Int, val sha256: String, val groesse: Long)

    /** Antwort von /app-version; null = kein (vollstaendiges) Angebot. */
    fun lies(json: String): Stand? = try {
        val o = JSONObject(json)
        val s = Stand(
            version = o.optString("version"),
            code = o.optInt("code", 0),
            sha256 = o.optString("sha256"),
            groesse = o.optLong("groesse", 0L),
        )
        if (s.version.isEmpty() || s.code <= 0 || s.sha256.length != 64 || s.groesse <= 0L) null
        else s
    } catch (_: Exception) {
        null
    }

    fun istNeuer(stand: Stand?, installiert: Int): Boolean =
        stand != null && stand.code > installiert

    /** Was auf der Taste steht. */
    fun beschriftung(stand: Stand?, installiert: Int, version: String): String =
        if (stand != null && istNeuer(stand, installiert)) "Neue Version v${stand.version} installieren"
        else "App aktualisieren (installiert: v$version)"

    fun pruefsumme(datei: File): String {
        val rechner = MessageDigest.getInstance("SHA-256")
        datei.inputStream().use { ein ->
            val puffer = ByteArray(64 * 1024)
            while (true) {
                val n = ein.read(puffer)
                if (n < 0) break
                rechner.update(puffer, 0, n)
            }
        }
        return rechner.digest().joinToString("") { "%02x".format(it) }
    }

    /** Ist das GENAU die angekuendigte Datei? Ein Abbruch unterwegs faellt hier auf. */
    fun passt(datei: File, stand: Stand): Boolean =
        datei.length() == stand.groesse && pruefsumme(datei).equals(stand.sha256, ignoreCase = true)

    private fun anfrage(basis: String, pfad: String, key: String): Request =
        Request.Builder()
            .url(basis.trimEnd('/') + pfad + "?key=" + URLEncoder.encode(key, "UTF-8"))
            // Ohne diese Kopfzeile liefert der Tunnel seine Warnseite statt der Datei.
            .addHeader("ngrok-skip-browser-warning", "true")
            .build()

    /** Fragt den Server. Wirft IOException, wenn er nicht erreichbar ist. */
    fun frage(client: OkHttpClient, basis: String, key: String): Stand? =
        client.newCall(anfrage(basis, "/app-version", key)).execute().use { antwort ->
            if (!antwort.isSuccessful) throw IOException("Antwort ${antwort.code}")
            lies(antwort.body?.string() ?: "")
        }

    /** Laedt nach `ziel`; `fortschritt` bekommt 0..100. Wirft bei jedem Fehler. */
    fun lade(
        client: OkHttpClient, basis: String, key: String, stand: Stand, ziel: File,
        fortschritt: (Int) -> Unit,
    ) {
        client.newCall(anfrage(basis, "/app", key)).execute().use { antwort ->
            val rumpf = antwort.body
            if (!antwort.isSuccessful || rumpf == null) throw IOException("Antwort ${antwort.code}")
            var geladen = 0L
            var zuletzt = -1
            rumpf.byteStream().use { ein ->
                ziel.outputStream().use { aus ->
                    val puffer = ByteArray(64 * 1024)
                    while (true) {
                        val n = ein.read(puffer)
                        if (n < 0) break
                        aus.write(puffer, 0, n)
                        geladen += n
                        val prozent = (geladen * 100 / stand.groesse).toInt().coerceIn(0, 100)
                        if (prozent != zuletzt) {
                            zuletzt = prozent
                            fortschritt(prozent)
                        }
                    }
                }
            }
        }
        if (!passt(ziel, stand)) {
            ziel.delete()
            throw IOException("Datei unvollständig")
        }
    }
}
