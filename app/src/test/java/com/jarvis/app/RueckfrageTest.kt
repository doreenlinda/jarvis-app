package com.jarvis.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.security.MessageDigest

/**
 * Die Rueckfrage nach dem Weckwort kommt VOR ihrer Frage - lokal.
 *
 * ANLASS (07.09.2026, Doreens Beobachtung im Wortlaut): "Das 'Was wollen
 * Sie denn schon wieder' muesste ja vor meiner Frage kommen. So waere doch
 * die klaffende Luecke weg oder nicht?"
 *
 * Ihre ERKLAERUNG traf nicht zu (der Statustext blockiert nichts), ihre
 * BEOBACHTUNG aber sehr wohl - und der gemessene Befund war schlimmer als
 * vermutet: Ruft sie und schweigt, laeuft die Aufnahme bis
 * AUFNAHME_MAX_MS, also 30 Sekunden. Danach steht "if (!gesprochen) return
 * null" - es geht nicht einmal etwas an den Server, und die serverseitige
 * Rueckfrage vom 05.09. kann deshalb gar nicht greifen.
 *
 * EHRLICHE GRENZE: Dieser Test liest QUELLTEXT. Kotlin laesst sich auf dem
 * Laptop nicht ausfuehren, und AudioRecord gibt es im Unit-Test nicht - ein
 * echter Ablauftest ist hier unmoeglich. Was er kann, ist die drei Gefahren
 * abdecken, die im Quelltext unsichtbar sind:
 *
 *   1. Jarvis' EIGENE Stimme darf nicht als ihre Frage ankommen. Der
 *      Mikrofonpuffer laeuft waehrend des Abspielens weiter; wird er nicht
 *      verworfen, transkribiert Groq die Rueckfrage und der Server
 *      beantwortet sie. Das ist die teuerste Gefahr hier.
 *   2. Im NACHFASS-Fenster darf sie nie kommen. Dort wird dieselbe Funktion
 *      erst gerufen, nachdem Doreen schon spricht - eine Rueckfrage fiele
 *      ihr ins Wort.
 *   3. Die Obergrenze ohne gesprochenes Wort muss deutlich unter
 *      AUFNAHME_MAX_MS liegen, sonst bleibt es beim 30-Sekunden-Fall.
 *
 * Der Arbeitsordner der Unit-Tests ist der Modulordner (app/).
 */
class RueckfrageTest {

    private val dienst =
        File("src/main/java/com/jarvis/app/WakeWordService.kt").readText()
    private val modul =
        File("src/main/java/com/jarvis/app/Rueckfrage.kt").readText()

    /** Der Block einer Funktion ab ihrer Signatur bis zur naechsten. */
    private fun abschnitt(quelle: String, ab: String, bis: String): String {
        val a = quelle.indexOf(ab)
        assertTrue("Anker fehlt: " + ab, a >= 0)
        val b = quelle.indexOf(bis, a + ab.length)
        return if (b > a) quelle.substring(a, b) else quelle.substring(a)
    }

    private fun zahl(name: String): Int {
        val marke = "val " + name + " = "
        val i = dienst.indexOf(marke)
        assertTrue("Konstante fehlt: " + name, i >= 0)
        val roh = dienst.substring(i + marke.length)
            .takeWhile { it.isDigit() || it == '_' }
        return roh.replace("_", "").toInt()
    }

    // ---- 1. Der Mikrofonpuffer wird verworfen --------------------------
    @Test
    fun nachDemAbspielenWirdDerMikrofonpufferVerworfen() {
        val block = abschnitt(
            dienst, "if (Rueckfrage.abspielen(this))", "if (!rueckfrageOffen"
        )
        assertTrue(
            "Der Mikrofonpuffer muss nach dem Abspielen verworfen werden - " +
                "sonst kommt Jarvis' eigene Stimme als ihre Frage an.",
            block.contains("rec.stop()") && block.contains("rec.startRecording()")
        )
        assertTrue(
            "Das schon Aufgenommene faellt ebenfalls weg (daten.reset()).",
            block.contains("daten.reset()")
        )
    }

    // ---- 2. Nur beim Weckwort, nie im Nachfass-Fenster -----------------
    @Test
    fun nurDerWeckwortFallBekommtDieRueckfrage() {
        assertTrue(
            "aufnehmenAusStrom muss die Rueckfrage abschalten koennen.",
            dienst.contains("mitRueckfrage: Boolean = false")
        )
        assertTrue(
            "Der Weckwort-Fall schaltet sie ein.",
            abschnitt(dienst, "private fun nimmFrageAufAusStrom", "\n    /**")
                .contains("mitRueckfrage = true")
        )
        val nachfass = abschnitt(
            dienst, "private fun nachfassFenster", "private fun alsWav"
        )
        assertTrue(
            "Im Nachfass-Fenster spricht sie schon - dort darf keine " +
                "Rueckfrage dazwischenfahren.",
            !nachfass.contains("mitRueckfrage = true")
        )
    }

    // ---- 3. Der 30-Sekunden-Fall ist weg ------------------------------
    @Test
    fun ohneGesprochenesWortIstFrueherSchluss() {
        val ohneWort = zahl("OHNE_WORT_ENDE_MS")
        val deckel = zahl("AUFNAHME_MAX_MS")
        assertTrue(
            "Ohne ein einziges Wort darf das Mikrofon nicht bis zum " +
                "Deckel offen bleiben (Livefall: " + deckel + " ms).",
            ohneWort < deckel / 2
        )
        assertTrue(
            "Aber lang genug, dass sie nach der Rueckfrage antworten kann.",
            ohneWort >= 3_000
        )
        assertTrue(
            "Die Obergrenze muss im Code auch geprueft werden.",
            dienst.contains("laufzeitMs >= OHNE_WORT_ENDE_MS")
        )
    }

    @Test
    fun dieRueckfrageKommtVorDerObergrenze() {
        assertTrue(
            "Erst nachfragen, dann aufgeben - sonst wird sie nie gestellt.",
            zahl("RUECKFRAGE_NACH_MS") < zahl("OHNE_WORT_ENDE_MS")
        )
        assertTrue(
            "Und nicht so frueh, dass ein in einem Zug gesprochenes " +
                "'Hey Jarvis, wann ...' sie zu hoeren bekommt.",
            zahl("RUECKFRAGE_NACH_MS") >= 1_000
        )
    }

    // ---- 4. Sie feuert nur, solange nicht gesprochen wurde -------------
    @Test
    fun werSprichtBekommtKeineRueckfrage() {
        val schleife = abschnitt(
            dienst,
            "var rueckfrageOffen = mitRueckfrage",
            "if (!gesprochen) return null"
        )
        val sprungMarke = schleife.indexOf("if (gesprochen) continue")
        val rueckfrage = schleife.indexOf("rueckfrageOffen && laufzeitMs")
        assertTrue(
            "Beide Stellen muessen vorhanden sein.",
            sprungMarke >= 0 && rueckfrage >= 0
        )
        assertTrue(
            "Der Rueckfrage-Zweig gehoert HINTER die Pegelauswertung - " +
                "sonst feuert er im selben Block, in dem sie zu sprechen " +
                "beginnt.",
            sprungMarke < rueckfrage
        )
        assertTrue(
            "Sie wird genau einmal gestellt.",
            schleife.contains("rueckfrageOffen = false")
        )
    }

    // ---- 5. Assets und Rotation ---------------------------------------
    @Test
    fun esGibtSoVieleDateienWieDasModulErwartet() {
        // ANGEPASST 09.09.2026 - die ANFORDERUNG ist dieselbe geblieben
        // ("jeder Platz braucht seine Tondatei"), nur die Zuordnung ist
        // nicht mehr zu erraten: Platz 8 hat zwei Dateien (Morgen/Abend).
        // Gefragt wird deshalb dateiFuer statt "rueckfrage_$nr.mp3"
        // anzunehmen - damit prueft der Test die ECHTE Zuordnung.
        val marke = "val ANZAHL = "
        val i = modul.indexOf(marke)
        assertTrue("ANZAHL fehlt", i >= 0)
        val anzahl = modul.substring(i + marke.length)
            .takeWhile { it.isDigit() }.toInt()
        val ordner = File("src/main/assets")
        val fehlend = mutableListOf<String>()
        for (nr in 0 until anzahl) {
            for (stunde in intArrayOf(9, 14, 20)) {
                val name = Rueckfrage.dateiFuer(nr, stunde) ?: continue
                val f = File(ordner, name)
                if (!f.isFile || f.length() <= 5_000) fehlend.add(name)
            }
        }
        assertEquals(
            "Jede Wendung braucht ihre Tondatei - eine fehlende faellt " +
                "sonst erst im Alltag auf, und zwar als Schweigen.",
            emptyList<String>(), fehlend.distinct()
        )
    }

    // ---- 5b. Jeder Platz spielt genau IHRE gewaehlte Aufnahme ------------
    //
    // 26.11.2026 (v0.65): Neu vertont mit "Hey Jarvis!" als Kontext, Auswahl
    // nach ihrem Ohr (Hoerproben "Floskeln 26.11"). sha256 je Datei, damit
    // ein Vertauschen oder ein stiller Neubau auffaellt - dann bitte erneut
    // hoeren lassen, nicht einfach die Zahl hier nachtragen.
    @Test
    fun jederPlatzSpieltIhreGewaehlteAufnahme() {
        val gewaehlt = mapOf(
            "rueckfrage_0.mp3" to "11615653b92a5e49",        // Was wollen Sie?
            "rueckfrage_1.mp3" to "f22061f529878c6e",        // Was wollen Sie denn schon wieder? (B)
            "rueckfrage_2.mp3" to "2a796c0baaeb7bb3",        // Womit kann ich helfen? (B)
            "rueckfrage_3.mp3" to "72a45ac194312892",        // Ich hoere Sie, laut und deutlich ... (C)
            "rueckfrage_4.mp3" to "43c42545056cdfa3",        // Was liegt an? (ersetzt "Ich hoere, Chefin.")
            "rueckfrage_5.mp3" to "2a796c0baaeb7bb3",        // Womit kann ich helfen? (B) - 24.12.2026 ihr Wunsch statt "dienen"
            "rueckfrage_6.mp3" to "a893491dde0d384b",        // Schiessen Sie los. (B)
            "rueckfrage_7.mp3" to "624526f0c7d4e954",        // Was brauchen Sie? (B)
            "rueckfrage_8_morgen.mp3" to "87003808792bc6db",
            "rueckfrage_8_abend.mp3" to "414ab86a9b78ad30",
            "rueckfrage_9.mp3" to "8f0a9cb7141947b5",        // Ganz Ohr meine Loewin (C)
            "rueckfrage_10.mp3" to "0e0172bc2144e0a5",       // Sie wuenschen?
            "rueckfrage_11.mp3" to "d8079173b3f56dbd",       // Was kann ich fuer Sie tun?
            "rueckfrage_12.mp3" to "58cb9103b40b5056",       // Na? Mal sehen, was es jetzt wieder ist.
        )
        val falsch = gewaehlt.filter { (name, soll) ->
            val f = File("src/main/assets", name)
            val ist = if (f.isFile) MessageDigest.getInstance("SHA-256").digest(f.readBytes())
                .joinToString("") { "%02x".format(it) }.substring(0, 16) else "fehlt"
            ist != soll
        }.keys
        assertEquals("Diese Plaetze spielen nicht ihre gewaehlte Aufnahme",
            emptySet<String>(), falsch)
        val marke = "val ANZAHL = "
        val anzahl = modul.substring(modul.indexOf(marke) + marke.length)
            .takeWhile { it.isDigit() }.toInt()
        val plaetze = (0 until anzahl).mapNotNull { nr ->
            listOf(9, 20).mapNotNull { Rueckfrage.dateiFuer(nr, it) } }.flatten().toSet()
        assertEquals("Jede gewaehlte Datei ist auch ein Rotationsplatz",
            gewaehlt.keys, plaetze)
    }

    // ---- 6. Die tageszeitabhaengige Begruessung -----------------------
    //
    // Doreens Wunsch vom 09.09.2026: "Guten Morgen / Abend Chefin (je nach
    // Tageszeit)". Sie folgt der Regel, die im Projekt seit dem 06.07.
    // gilt - dazwischen GAR KEINE Begruessung.
    @Test
    fun dieBegruessungFolgtDerTageszeit() {
        assertEquals("rueckfrage_8_morgen.mp3", Rueckfrage.dateiFuer(8, 9))
        assertEquals("rueckfrage_8_abend.mp3", Rueckfrage.dateiFuer(8, 20))
        assertEquals(
            "Mittags gibt es im Projekt keine Begruessung - dann wird der " +
                "Platz uebersprungen, statt um drei Uhr nachmittags " +
                "'Guten Morgen' zu sagen.",
            null, Rueckfrage.dateiFuer(8, 14)
        )
    }

    @Test
    fun dieGrenzenSitzenWieImRestDesProjekts() {
        assertEquals("rueckfrage_8_morgen.mp3", Rueckfrage.dateiFuer(8, 10))
        assertEquals(null, Rueckfrage.dateiFuer(8, 11))
        assertEquals(null, Rueckfrage.dateiFuer(8, 17))
        assertEquals("rueckfrage_8_abend.mp3", Rueckfrage.dateiFuer(8, 18))
        assertEquals("rueckfrage_8_morgen.mp3", Rueckfrage.dateiFuer(8, 0))
        assertEquals("rueckfrage_8_abend.mp3", Rueckfrage.dateiFuer(8, 23))
    }

    @Test
    fun dieUebrigenPlaetzeKennenKeineUhrzeit() {
        // Gegenprobe: Nur die Begruessung haengt an der Zeit. Wuerde die
        // Bedingung versehentlich fuer alle gelten, kaeme mittags gar
        // keine Rueckfrage mehr.
        for (nr in intArrayOf(0, 4, 7, 9)) {
            val a = Rueckfrage.dateiFuer(nr, 3)
            assertEquals(a, Rueckfrage.dateiFuer(nr, 14))
            assertEquals(a, Rueckfrage.dateiFuer(nr, 22))
            assertTrue("Platz " + nr + " braucht eine Datei", a != null)
        }
    }

    @Test
    fun einUebersprungenerPlatzKostetKeineRueckfrage() {
        // Liefert dateiFuer null, muss der Abspielweg einen zweiten Zug
        // machen - sonst schweigt Jarvis mittags jedes zehnte Mal.
        val block = abschnitt(modul, "fun abspielen", "private fun naechsteNummer")
        assertEquals(
            "Es braucht genau zwei Zuege plus einen Rueckfall - lieber " +
                "eine Wendung doppelt als gar keine Rueckfrage.",
            2, block.split("dateiFuer(naechsteNummer").size - 1
        )
        assertTrue(
            "Ohne Rueckfall koennte ein durcheinandergeratener Zaehler " +
                "die Rueckfrage ganz ausfallen lassen.",
            block.contains("?: \"rueckfrage_0.mp3\"")
        )
    }

    @Test
    fun dieWendungenWechselnSichAb() {
        assertTrue(
            "Dieselbe Wendung jedes Mal nutzt sich ab - dieselbe Lektion " +
                "wie bei der Anrede und den Abschluss-Wendungen.",
            modul.contains("% ANZAHL")
        )
        assertTrue(
            "Ein Fehlschlag darf das Zuhoeren nie mitreissen.",
            modul.contains("catch (_: Throwable)")
        )
        assertTrue(
            "Der Fokus wird in JEDEM Fall wieder freigegeben - ein " +
                "haengender liesse die Musik dauerhaft leise.",
            abschnitt(modul, "} finally {", "private fun naechsteNummer")
                .contains("fokusFreigeben")
        )
    }
}
