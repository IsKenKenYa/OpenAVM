package org.openavm.ui

// 仅细化机型显示，不把 MT6989 当作 9300+ 的充分条件，也不改变原生策略。
// https://www.vivo.com.cn/vivo/param/iqooz9turboplus
internal fun hostSocLabel(family: String, model: String, device: String, soc: String): String {
    if (family != "dimensity9300") return family
    return if (model.trim().equals("V2417A", ignoreCase = true) &&
        device.trim().equals("PD2417", ignoreCase = true) &&
        soc.trim().equals("MT6989", ignoreCase = true)
    ) "天玑 9300+（V2417A）" else "天玑 9300 系列"
}

private val driverName = Regex("""[A-Za-z0-9][A-Za-z0-9_.-]{0,47}""")

internal fun hostEglDriverLabel(property: String): String {
    val driver = property.trim()
    return when {
        !driverName.matches(driver) || driver.equals("unknown", ignoreCase = true) -> "未读取到配置"
        driver.equals("mali", ignoreCase = true) -> "Mali"
        driver.equals("adreno", ignoreCase = true) -> "Adreno"
        driver.equals("angle", ignoreCase = true) -> "ANGLE"
        else -> driver
    }
}

internal fun hypervisorLabel(hypervisor: String): String = when (hypervisor) {
    "", "unknown" -> "未识别"
    "pkvm" -> "pKVM"
    "genie_zone" -> "GenieZone"
    "gunyah" -> "Gunyah"
    "halla" -> "Halla"
    else -> hypervisor
}
