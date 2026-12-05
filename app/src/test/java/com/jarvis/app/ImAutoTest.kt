package com.jarvis.app

import android.media.AudioDeviceInfo
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/**
 * Im Auto geht Jarvis' Antwort zusaetzlich an Telegram (v0.67, 05.12.2026).
 *
 * Ihre Meldung: "wenn ich im Auto sitze, kann ich ihn nicht hoeren ...
 * navigier mich zu ... hoere ich nie sein Feedback, sehe aber in Maps, dass
 * er es macht." Android Auto verschluckt den App-Ton; Telegram ist dort
 * hoerbar. Erkennung: REMOTE_SUBMIX unter den verfuegbaren Ausgaengen -
 * gemessen 49/49 im Auto, 0/768 sonst.
 *
 * Geprueft: die reine Erkennung und dass ALLE DREI Anfragewege (Strom,
 * Weckwort-Rueckfall, App-Fenster) das Feld "auto" mitschicken.
 */
class ImAutoTest {

    @Test
    fun submixHeisstAuto() {
        assertTrue(Sprachausgabe.imAuto(intArrayOf(
            AudioDeviceInfo.TYPE_BUILTIN_EARPIECE,
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            AudioDeviceInfo.TYPE_REMOTE_SUBMIX,
            AudioDeviceInfo.TYPE_TELEPHONY,
        )))
    }

    @Test
    fun zuhauseNichtAuto() {
        // Zu Hause: Hoermuschel, Lautsprecher, Bluetooth A2DP + SCO, Telefonie.
        assertFalse(Sprachausgabe.imAuto(intArrayOf(
            AudioDeviceInfo.TYPE_BUILTIN_EARPIECE,
            AudioDeviceInfo.TYPE_BUILTIN_SPEAKER,
            AudioDeviceInfo.TYPE_BLUETOOTH_SCO,
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP,
            AudioDeviceInfo.TYPE_TELEPHONY,
        )))
        assertFalse(Sprachausgabe.imAuto(intArrayOf()))
    }

    private fun quelle(name: String): String {
        val kandidaten = listOf(
            File("src/main/java/com/jarvis/app/$name"),
            File("app/src/main/java/com/jarvis/app/$name"),
        )
        return kandidaten.first { it.exists() }.readText()
    }

    @Test
    fun alleDreiWegeSchickenDasFeld() {
        for (datei in listOf("StreamClient.kt", "WakeWordService.kt", "MainActivity.kt")) {
            val q = quelle(datei)
            assertTrue(
                "$datei schickt auto=1 nicht mit",
                Regex("""Sprachausgabe\.imAuto\([a-z]+\)\)\s*\w+\.addFormDataPart\("auto", "1"\)""")
                    .containsMatchIn(q)
            )
        }
    }
}
