package com.jarvis.app

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * v0.68: Aktualisieren per Knopf.
 *
 * EHRLICHE GRENZE: Ob Android die Rueckfrage "App aktualisieren?" zeigt, laesst
 * sich hier nicht ausfuehren - geprueft wird die Entscheidung (neuer? richtige
 * Datei?) und dass Manifest und Taste verdrahtet sind.
 */
class AppUpdateTest {

    private val summe = "a".repeat(64)

    private fun json(code: Int = 69, sha: String = summe, groesse: Long = 10) =
        "{\"version\":\"0.69\",\"code\":$code,\"sha256\":\"$sha\",\"groesse\":$groesse}"

    @Test
    fun einVollstaendigesAngebotWirdGelesen() {
        val s = AppUpdate.lies(json())
        assertNotNull(s)
        assertEquals("0.69", s!!.version)
        assertEquals(69, s.code)
        assertEquals(10L, s.groesse)
    }

    @Test
    fun unvollstaendigesIstKeinAngebot() {
        assertNull(AppUpdate.lies("{}"))
        assertNull(AppUpdate.lies("<html>Warnseite</html>"))
        assertNull(AppUpdate.lies(json(sha = "kurz")))
        assertNull(AppUpdate.lies(json(groesse = 0)))
    }

    @Test
    fun nurEineHoehereNummerIstNeuer() {
        val s = AppUpdate.lies(json(code = 69))
        assertTrue(AppUpdate.istNeuer(s, 68))
        assertFalse(AppUpdate.istNeuer(s, 69))
        assertFalse(AppUpdate.istNeuer(s, 70))
        assertFalse(AppUpdate.istNeuer(null, 68))
    }

    @Test
    fun dieTasteSagtWasPassiert() {
        val s = AppUpdate.lies(json())
        assertEquals("Neue Version v0.69 installieren", AppUpdate.beschriftung(s, 68, "0.68"))
        assertEquals(
            "App aktualisieren (installiert: v0.69)", AppUpdate.beschriftung(s, 69, "0.69")
        )
    }

    @Test
    fun nurDieAngekuendigteDateiPasst() {
        val datei = File.createTempFile("jarvis", ".apk")
        try {
            datei.writeText("abc")
            val echt = "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad"
            assertTrue(AppUpdate.passt(datei, AppUpdate.Stand("0.69", 69, echt, 3)))
            assertFalse(AppUpdate.passt(datei, AppUpdate.Stand("0.69", 69, summe, 3)))
            assertFalse(AppUpdate.passt(datei, AppUpdate.Stand("0.69", 69, echt, 4)))
        } finally {
            datei.delete()
        }
    }

    @Test
    fun manifestUndTasteSindVerdrahtet() {
        val manifest = File("src/main/AndroidManifest.xml").readText()
        assertTrue(
            "Ohne diese Berechtigung oeffnet Android die Installation nicht",
            manifest.contains("android.permission.REQUEST_INSTALL_PACKAGES")
        )
        val quelle = File("src/main/java/com/jarvis/app/MainActivity.kt").readText()
        val oeffnen = quelle.substringAfter("private fun beginneInstallation", "")
        assertTrue("Die Erlaubnis wird nicht geprueft", oeffnen.contains("canRequestPackageInstalls()"))
        assertTrue(
            "Android bekaeme kein Leserecht auf die Datei",
            oeffnen.contains("FLAG_GRANT_READ_URI_PERMISSION")
        )
        val sichtbar = quelle.substringAfter("override fun onResume()", "").substringBefore("\n    }")
        assertTrue("Beim Oeffnen wird nicht nachgesehen", sichtbar.contains("sucheUpdate(false)"))
    }
}
