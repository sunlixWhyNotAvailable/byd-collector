package com.bydcollector.collector.telegram

internal fun resolveTelegramChargingType(chargingType: String?, gunType: String?): ChargingType {
    val primary = when (chargingType) {
        "ac", "gb_non_dc" -> ChargingType.AC
        "gb_dc" -> ChargingType.DC
        else -> ChargingType.UNKNOWN
    }
    val gun = when (gunType) {
        "ac" -> ChargingType.AC
        "dc" -> ChargingType.DC
        else -> ChargingType.UNKNOWN
    }
    return when {
        primary != ChargingType.UNKNOWN && gun != ChargingType.UNKNOWN && primary != gun -> ChargingType.CONFLICT
        primary != ChargingType.UNKNOWN -> primary
        else -> gun
    }
}

internal fun formatTelegramChargeType(type: ChargingType?, language: TelegramTemplateLanguage): String = when (type) {
    ChargingType.AC -> if (language == TelegramTemplateLanguage.UK) "AC (повільний)" else "AC (slow)"
    ChargingType.DC -> if (language == TelegramTemplateLanguage.UK) "DC (швидкий)" else "DC (fast)"
    else -> "—"
}
