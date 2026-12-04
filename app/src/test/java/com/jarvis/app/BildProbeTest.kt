package com.jarvis.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Prueft die reinen Teile der Bild-Messung (v0.66). Laeuft im Cloud-Build VOR
 * dem Bauen (der Laptop hat keine Java-Werkzeugkette).
 *
 * Was auf dem Spiel steht: Erkennt istMedium nichts, laeuft die Messung nie.
 * Gibt anbieter() den Pfad mit, kaeme ein Dateiname beim Server an.
 */
class BildProbeTest {

    @Test
    fun platzhalterWerdenErkannt() {
        assertTrue(BildProbe.istMedium("📷 Foto"))
        assertTrue(BildProbe.istMedium("🎥 Video (0:21)"))
        assertTrue(BildProbe.istMedium("📷 Schau mal, die neue Farbe"))
        assertTrue(BildProbe.istMedium("👾 GIF"))
        assertTrue(BildProbe.istMedium("📷 Photo"))
    }

    @Test
    fun normalerTextNicht() {
        assertFalse(BildProbe.istMedium("Passt Donnerstag 10 Uhr?"))
        assertFalse(BildProbe.istMedium("🎤 Sprachnachricht (0:29)"))
        assertFalse(BildProbe.istMedium("Fotografin kommt morgen"))
    }

    @Test
    fun artWirdUnterschieden() {
        assertEquals("foto", BildProbe.artVon("📷 Foto"))
        assertEquals("video", BildProbe.artVon("🎥 Video (0:21)"))
        assertEquals("sonst", BildProbe.artVon("👾 GIF"))
    }

    @Test
    fun anbieterOhnePfad() {
        assertEquals("com.whatsapp.provider.media",
            BildProbe.anbieter("content://com.whatsapp.provider.media/item/12345/IMG-2026.jpg"))
        assertFalse(BildProbe.anbieter("content://a.b/x/geheim.jpg").contains("geheim"))
    }

    @Test
    fun ergebnisWort() {
        assertEquals("lesbar", BildProbe.ergebnis(1, 2, false))
        assertEquals("bild_da", BildProbe.ergebnis(0, 1, true))
        assertEquals("gesperrt", BildProbe.ergebnis(0, 1, false))
        assertEquals("kein_bild", BildProbe.ergebnis(0, 0, false))
    }
}
