package com.drmohammed.antiporn.provisioning.coach

import com.drmohammed.antiporn.provisioning.coach.data.OemRomDetector
import org.junit.Assert.assertEquals
import org.junit.Test

class OemRomDetectorTest {

    @Test
    fun resolveOemInfo_detectsHyperOsAndMiui() {
        val hyper = OemRomDetector.resolveOemInfo(
            manufacturer = "Xiaomi",
            brand = "Redmi",
            propReader = { key -> if (key == "ro.mi.os.version.name") "OS2.0.3" else null }
        )
        assertEquals("redmi", hyper.oemBrand)
        assertEquals("HyperOS 2.0.3", hyper.romSkin)

        val miui = OemRomDetector.resolveOemInfo(
            manufacturer = "Xiaomi",
            brand = "POCO",
            propReader = { key -> if (key == "ro.miui.ui.version.name") "V14.0" else null }
        )
        assertEquals("poco", miui.oemBrand)
        assertEquals("MIUI 14.0", miui.romSkin)
    }

    @Test
    fun resolveOemInfo_detectsOneUiNumericVersion() {
        val info = OemRomDetector.resolveOemInfo(
            manufacturer = "samsung",
            brand = "samsung",
            propReader = { key -> if (key == "ro.build.version.oneui") "70000" else null }
        )
        assertEquals("samsung", info.oemBrand)
        assertEquals("One UI 7.0", info.romSkin)
    }

    @Test
    fun resolveOemInfo_detectsColorOsAndRealmeUi() {
        val colorOs = OemRomDetector.resolveOemInfo(
            manufacturer = "OPPO",
            brand = "OPPO",
            propReader = { key -> if (key == "ro.build.version.oplusrom") "V15.0.0" else null }
        )
        assertEquals("oppo", colorOs.oemBrand)
        assertEquals("ColorOS 15.0.0", colorOs.romSkin)

        val realmeUi = OemRomDetector.resolveOemInfo(
            manufacturer = "realme",
            brand = "realme",
            propReader = { key -> if (key == "ro.build.version.oplusrom") "V6.0" else null }
        )
        assertEquals("realme", realmeUi.oemBrand)
        assertEquals("Realme UI 6.0", realmeUi.romSkin)
    }

    @Test
    fun resolveOemInfo_detectsMagicOsEmuiFuntouchXos() {
        val magic = OemRomDetector.resolveOemInfo(
            manufacturer = "HONOR",
            brand = "HONOR",
            propReader = { key -> if (key == "ro.build.version.magic") "MagicOS_9.0" else null }
        )
        assertEquals("MagicOS 9.0", magic.romSkin)

        val emui = OemRomDetector.resolveOemInfo(
            manufacturer = "HUAWEI",
            brand = "HUAWEI",
            propReader = { key -> if (key == "ro.build.version.emui") "EmotionUI_14.2" else null }
        )
        assertEquals("EMUI 14.2", emui.romSkin)

        val funtouch = OemRomDetector.resolveOemInfo(
            manufacturer = "vivo",
            brand = "vivo",
            propReader = { key -> if (key == "ro.vivo.os.version") "15.0" else null }
        )
        assertEquals("FuntouchOS 15.0", funtouch.romSkin)

        val xos = OemRomDetector.resolveOemInfo(
            manufacturer = "INFINIX",
            brand = "Infinix",
            propReader = { key -> if (key == "ro.os_product.version") "14.5" else null }
        )
        assertEquals("XOS 14.5", xos.romSkin)
    }

    @Test
    fun resolveOemInfo_fallsBackToStock() {
        val stock = OemRomDetector.resolveOemInfo(
            manufacturer = "Google",
            brand = "google",
            propReader = { null }
        )
        assertEquals("google", stock.oemBrand)
        assertEquals("Stock", stock.romSkin)
    }
}
