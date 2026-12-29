package org.openavm.ui

import org.junit.Assert.assertEquals
import org.junit.Test

class HostHardwareLabelsTest {
    @Test
    fun exactModelDeviceAndChipRefineTheFamilyOnlyForTheDocumentedPhone() {
        val expected = "天玑 9300+（V2417A）"
        assertEquals(expected, hostSocLabel("dimensity9300", "V2417A", "PD2417", "MT6989"))
        assertEquals(expected, hostSocLabel("dimensity9300", " v2417a ", "pd2417", "mt6989"))
        assertEquals("generic_arm64", hostSocLabel("generic_arm64", "V2417A", "PD2417", "MT6989"))
    }

    @Test
    fun nearbyOrMissingIdentifiersCannotSelectThePlusModel() {
        for ((model, device, soc) in listOf(
            Triple("V2417AB", "PD2417", "MT6989"),
            Triple("V2417A", "PD24170", "MT6989"),
            Triple("V2417A", "PD2417", "MT69890"),
            Triple("V2417A", "PD2417", "Dimensity 9300"),
            Triple("V2417A", "", "MT6989"),
            Triple("", "PD2417", "MT6989"),
            Triple("V2417A", "PD2417", ""),
        )) assertEquals("天玑 9300 系列", hostSocLabel("dimensity9300", model, device, soc))
    }

    @Test
    fun driverLabelOnlyReflectsTheHostProperty() {
        assertEquals("Mali", hostEglDriverLabel(" mali "))
        assertEquals("Adreno", hostEglDriverLabel("adreno"))
        assertEquals("ANGLE", hostEglDriverLabel("angle"))
        assertEquals("vendor.v2_1", hostEglDriverLabel("vendor.v2_1"))
        for (unknown in listOf("", " ", "UNKNOWN", "mali\nother", "/vendor/lib", "a".repeat(49))) {
            assertEquals("未读取到配置", hostEglDriverLabel(unknown))
        }
    }

    @Test
    fun anUnknownHypervisorIsReportedIndependentlyOfTheChipAndDriver() {
        assertEquals("未识别", hypervisorLabel("unknown"))
        assertEquals("未识别", hypervisorLabel(""))
        assertEquals("GenieZone", hypervisorLabel("genie_zone"))
        assertEquals("pKVM", hypervisorLabel("pkvm"))
    }
}
