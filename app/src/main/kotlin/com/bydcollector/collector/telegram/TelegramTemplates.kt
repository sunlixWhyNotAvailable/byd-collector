package com.bydcollector.collector.telegram

const val TELEGRAM_MESSAGE_MAX_CHARS = 4_096

enum class TelegramEventType(val key: String) {
    CHARGING_STARTED("charging-started"),
    CHARGING_PROGRESS("charging-progress"),
    CHARGED_TO_100("charged-full"),
    CHARGING_STOPPED("charging-stopped"),
    CHARGE_GUN_CONNECTED("charge-gun-connected"),
    CHARGE_GUN_DISCONNECTED("charge-gun-disconnected"),
    LOW_12V_VOLTAGE("low-12v"),
    TELEMETRY_UNAVAILABLE("telemetry-unavailable"),
    TRIP_SUMMARY("trip-summary");

    companion object {
        fun fromKey(value: String): TelegramEventType? = entries.firstOrNull { it.key == value }
    }
}

data class TelegramTemplateSpec(
    val defaultTemplate: String,
    val allowedVariables: Set<String>
)

enum class TelegramTemplateLanguage {
    UK,
    EN
}

data class TelegramBuiltInTemplateMatch(
    val language: TelegramTemplateLanguage,
    val historic: Boolean
)

object TelegramBuiltInTemplates {
    const val CHARGING_STARTED_UK = "⚡ Заряджання розпочато\n🔋 SOC: {soc}%\n🕒 Час: {time}"
    const val CHARGING_STARTED_EN = "⚡ Charging started\n🔋 SOC: {soc}%\n🕒 Time: {time}"
    val CHARGING_PROGRESS_UK = chargingProgressTemplate(TelegramTemplateLanguage.UK)
    val CHARGING_PROGRESS_EN = chargingProgressTemplate(TelegramTemplateLanguage.EN)
    private const val PRE_ETA_CHARGING_PROGRESS_UK = "🔋 Заряд: {soc}%\n⚡ Потужність: {battery_power_kw} кВт\n📈 За крок: +{charge_step_added_percent}% / +{charge_step_added_kwh} кВт·год\n⏱️ Час кроку: {charge_step_duration}\n📊 За сесію: +{charge_added_percent}% / +{charge_added_kwh} кВт·год\n⏱️ Час сесії: {charge_duration}\n🕒 Час: {time}"
    private const val PRE_ETA_CHARGING_PROGRESS_EN = "🔋 Charge: {soc}%\n⚡ Power: {battery_power_kw} kW\n📈 This step: +{charge_step_added_percent}% / +{charge_step_added_kwh} kWh\n⏱️ Step time: {charge_step_duration}\n📊 Session total: +{charge_added_percent}% / +{charge_added_kwh} kWh\n⏱️ Session time: {charge_duration}\n🕒 Time: {time}"
    private const val CHARGE_SUMMARY_UK = "📈 Заряджено: {charge_added_percent}% / {charge_added_kwh} кВт·год\n⏱️ Час заряджання: {charge_start_time} → {charge_end_time} ({charge_duration_hhmm})\n🔋 Енергія: {remaining_energy_kwh} кВт·год\n🛣️ Запас ходу: {range_km} км"
    private const val CHARGE_SUMMARY_EN = "📈 Charged: {charge_added_percent}% / {charge_added_kwh} kWh\n⏱️ Charging time: {charge_start_time} → {charge_end_time} ({charge_duration_hhmm})\n🔋 Energy: {remaining_energy_kwh} kWh\n🛣️ Range: {range_km} km"
    const val CHARGED_TO_100_UK = "✅ Авто заряджено до 100%\n$CHARGE_SUMMARY_UK"
    const val CHARGED_TO_100_EN = "✅ Vehicle charged to 100%\n$CHARGE_SUMMARY_EN"
    const val CHARGING_STOPPED_UK = "⏹️ Заряджання зупинено на {soc}%\n$CHARGE_SUMMARY_UK"
    const val CHARGING_STOPPED_EN = "⏹️ Charging stopped at {soc}%\n$CHARGE_SUMMARY_EN"
    private const val PRE_SUMMARY_CHARGING_STOPPED_UK = "⏹️ Заряджання зупинено\n🔋 SOC: {soc}%\n⏱️ Тривалість: {charge_duration}\n🕒 Час: {time}"
    private const val PRE_SUMMARY_CHARGING_STOPPED_EN = "⏹️ Charging stopped\n🔋 SOC: {soc}%\n⏱️ Duration: {charge_duration}\n🕒 Time: {time}"
    const val CHARGE_GUN_CONNECTED_UK = "🔌 Зарядний кабель підключено\n🔋 SOC: {soc}%\n🕒 Час: {time}"
    const val CHARGE_GUN_CONNECTED_EN = "🔌 Charge gun connected\n🔋 SOC: {soc}%\n🕒 Time: {time}"
    const val CHARGE_GUN_DISCONNECTED_UK = "🔌 Зарядний кабель відключено\n🔋 SOC: {soc}%\n🕒 Час: {time}"
    const val CHARGE_GUN_DISCONNECTED_EN = "🔌 Charge gun disconnected\n🔋 SOC: {soc}%\n🕒 Time: {time}"
    const val LOW_12V_VOLTAGE_UK = "⚠️ Низька напруга 12V акумулятора\n🔋 Напруга: {battery_12v} В\n🕒 Час: {time}"
    const val LOW_12V_VOLTAGE_EN = "⚠️ Low 12V battery voltage\n🔋 Voltage: {battery_12v} V\n🕒 Time: {time}"
    const val TELEMETRY_UNAVAILABLE_UK = "⚠️ Телеметрія недоступна\n🕒 Останні дані: {last_data_time}\n❌ Помилка: {error}"
    const val TELEMETRY_UNAVAILABLE_EN = "⚠️ Telemetry unavailable\n🕒 Last data: {last_data_time}\n❌ Error: {error}"
    private const val STOP_HEADING_UK = "📊 Поточна зупинка."
    private const val STOP_HEADING_EN = "📊 Current stop."
    private const val TRIP_HEADING_UK = "📈 Вся поїздка."
    private const val TRIP_HEADING_EN = "📈 Entire trip."
    const val TRIP_SUMMARY_UK = "🏁 Поїздку завершено\n\n$STOP_HEADING_UK\n" +
        "🚗 Поїздка: {trip_distance_km} км / {trip_duration} ({trip_start_time} → {trip_end_time})\n" +
        "⚡ Витрачено: {trip_discharged_kwh} кВт·год\n" +
        "    у т.ч. рух: {trip_driving_kwh} кВт·год\n" +
        "    у т.ч. компресор: {trip_compressor_kwh} кВт·год\n" +
        "♻️ Рекуперовано: {trip_regenerated_kwh} кВт·год\n" +
        "🔋 Баланс АКБ: {trip_net_kwh} кВт·год ({trip_net_kwh_per_100km} кВт·год/100 км), SOC: {soc_start}% → {soc_end}%\n\n" +
        "$TRIP_HEADING_UK\n" +
        "🚗 Поїздка: {total_distance_km} км / {total_duration} ({total_start_time} → {total_end_time})\n" +
        "⚡ Витрачено: {total_discharged_kwh} кВт·год\n" +
        "    у т.ч. рух: {total_driving_kwh} кВт·год\n" +
        "    у т.ч. компресор: {total_compressor_kwh} кВт·год\n" +
        "♻️ Рекуперовано: {total_regenerated_kwh} кВт·год\n" +
        "🔋 Баланс АКБ: {total_net_kwh} кВт·год ({total_net_kwh_per_100km} кВт·год/100 км), SOC: {total_soc_start}% → {total_soc_end}%"
    const val TRIP_SUMMARY_EN = "🏁 Trip complete\n\n$STOP_HEADING_EN\n" +
        "🚗 Trip: {trip_distance_km} km / {trip_duration} ({trip_start_time} → {trip_end_time})\n" +
        "⚡ Used: {trip_discharged_kwh} kWh\n" +
        "    incl. driving: {trip_driving_kwh} kWh\n" +
        "    incl. compressor: {trip_compressor_kwh} kWh\n" +
        "♻️ Recovered: {trip_regenerated_kwh} kWh\n" +
        "🔋 Battery net: {trip_net_kwh} kWh ({trip_net_kwh_per_100km} kWh/100 km), SOC: {soc_start}% → {soc_end}%\n\n" +
        "$TRIP_HEADING_EN\n" +
        "🚗 Trip: {total_distance_km} km / {total_duration} ({total_start_time} → {total_end_time})\n" +
        "⚡ Used: {total_discharged_kwh} kWh\n" +
        "    incl. driving: {total_driving_kwh} kWh\n" +
        "    incl. compressor: {total_compressor_kwh} kWh\n" +
        "♻️ Recovered: {total_regenerated_kwh} kWh\n" +
        "🔋 Battery net: {total_net_kwh} kWh ({total_net_kwh_per_100km} kWh/100 km), SOC: {total_soc_start}% → {total_soc_end}%"

    internal const val PREVIOUS_TRIP_SUMMARY_UK = "🏁 Поїздку завершено\n\n📊 Поточна статистика.\n🚗 Поїздка: {trip_distance_km} км / {trip_duration} ({trip_start_time} → {trip_end_time})\n⚡ Витрачено: {trip_discharged_kwh} кВт·год\n♻️ Рекуперовано: {trip_regenerated_kwh} кВт·год\n🔋 Баланс АКБ: {trip_net_kwh} кВт·год ({trip_net_kwh_per_100km} кВт·год/100 км), SOC: {soc_start}% → {soc_end}%\n\n📈 Загальна статистика.\n🚗 Поїздка: {total_distance_km} км / {total_duration} ({total_start_time} → {total_end_time})\n⚡ Витрачено: {total_discharged_kwh} кВт·год\n♻️ Рекуперовано: {total_regenerated_kwh} кВт·год\n🔋 Баланс АКБ: {total_net_kwh} кВт·год ({total_net_kwh_per_100km} кВт·год/100 км), SOC: {total_soc_start}% → {total_soc_end}%"
    internal const val PREVIOUS_TRIP_SUMMARY_EN = "🏁 Trip complete\n\n📊 Current statistics.\n🚗 Trip: {trip_distance_km} km / {trip_duration} ({trip_start_time} → {trip_end_time})\n⚡ Used: {trip_discharged_kwh} kWh\n♻️ Recovered: {trip_regenerated_kwh} kWh\n🔋 Battery net: {trip_net_kwh} kWh ({trip_net_kwh_per_100km} kWh/100 km), SOC: {soc_start}% → {soc_end}%\n\n📈 Total statistics.\n🚗 Trip: {total_distance_km} km / {total_duration} ({total_start_time} → {total_end_time})\n⚡ Used: {total_discharged_kwh} kWh\n♻️ Recovered: {total_regenerated_kwh} kWh\n🔋 Battery net: {total_net_kwh} kWh ({total_net_kwh_per_100km} kWh/100 km), SOC: {total_soc_start}% → {total_soc_end}%"

    internal val PRE_SPLIT_TRIP_UK = PREVIOUS_TRIP_SUMMARY_UK
        .replace("📊 Поточна статистика.", STOP_HEADING_UK).replace("📈 Загальна статистика.", TRIP_HEADING_UK)
    internal val PRE_SPLIT_TRIP_EN = PREVIOUS_TRIP_SUMMARY_EN
        .replace("📊 Current statistics.", STOP_HEADING_EN).replace("📈 Total statistics.", TRIP_HEADING_EN)

    private const val PRE_EMOJI_CHARGING_STARTED_UK = "Заряджання розпочато\nSOC: {soc}%\nЧас: {time}"
    private const val PRE_EMOJI_CHARGING_STARTED_EN = "Charging started\nSOC: {soc}%\nTime: {time}"
    private const val PRE_EMOJI_CHARGING_PROGRESS_UK =
        "Заряд: {soc}%\nПотужність: {battery_power_kw} кВт\nЗа крок: +{charge_step_added_percent}% / +{charge_step_added_kwh} кВт·год\nЧас кроку: {charge_step_duration}\nЗа сесію: +{charge_added_percent}% / +{charge_added_kwh} кВт·год\nЧас сесії: {charge_duration}\nЧас: {time}"
    private const val PRE_EMOJI_CHARGING_PROGRESS_EN =
        "Charge: {soc}%\nPower: {battery_power_kw} kW\nThis step: +{charge_step_added_percent}% / +{charge_step_added_kwh} kWh\nStep time: {charge_step_duration}\nSession total: +{charge_added_percent}% / +{charge_added_kwh} kWh\nSession time: {charge_duration}\nTime: {time}"
    private const val PRE_EMOJI_CHARGED_TO_100_UK =
        "Авто заряджено до 100%\nЗаряджено: {charge_added_percent}% / {charge_added_kwh} кВт·год\n" +
            "Час заряджання: {charge_start_time} → {charge_end_time} ({charge_duration_hhmm})\n" +
            "Енергія: {remaining_energy_kwh} кВт·год\nЗапас ходу: {range_km} км"
    private const val PRE_EMOJI_CHARGED_TO_100_EN =
        "Vehicle charged to 100%\nCharged: {charge_added_percent}% / {charge_added_kwh} kWh\n" +
            "Charging time: {charge_start_time} → {charge_end_time} ({charge_duration_hhmm})\n" +
            "Energy: {remaining_energy_kwh} kWh\nRange: {range_km} km"
    private const val HISTORIC_CHARGED_TO_100_UK =
        "Авто заряджено до 100%\nЕнергія: {remaining_energy_kwh} кВт·год\nЗапас ходу: {range_km} км"
    private const val HISTORIC_CHARGED_TO_100_EN =
        "Vehicle charged to 100%\nEnergy: {remaining_energy_kwh} kWh\nRange: {range_km} km"
    private const val PRE_EMOJI_CHARGING_STOPPED_UK = "Заряджання зупинено\nSOC: {soc}%\nТривалість: {charge_duration}\nЧас: {time}"
    private const val PRE_EMOJI_CHARGING_STOPPED_EN = "Charging stopped\nSOC: {soc}%\nDuration: {charge_duration}\nTime: {time}"
    private const val PRE_EMOJI_CHARGE_GUN_CONNECTED_UK = "Зарядний кабель підключено\nSOC: {soc}%\nЧас: {time}"
    private const val PRE_EMOJI_CHARGE_GUN_CONNECTED_EN = "Charge gun connected\nSOC: {soc}%\nTime: {time}"
    private const val PRE_EMOJI_CHARGE_GUN_DISCONNECTED_UK = "Зарядний кабель відключено\nSOC: {soc}%\nЧас: {time}"
    private const val PRE_EMOJI_CHARGE_GUN_DISCONNECTED_EN = "Charge gun disconnected\nSOC: {soc}%\nTime: {time}"
    private const val PRE_EMOJI_LOW_12V_VOLTAGE_UK = "Низька напруга 12V акумулятора\nНапруга: {battery_12v} В\nЧас: {time}"
    private const val PRE_EMOJI_LOW_12V_VOLTAGE_EN = "Low 12V battery voltage\nVoltage: {battery_12v} V\nTime: {time}"
    private const val PRE_EMOJI_TELEMETRY_UNAVAILABLE_UK = "Телеметрія недоступна\nОстанні дані: {last_data_time}\nПомилка: {error}"
    private const val PRE_EMOJI_TELEMETRY_UNAVAILABLE_EN = "Telemetry unavailable\nLast data: {last_data_time}\nError: {error}"
    private const val PRE_EMOJI_TRIP_SUMMARY_UK =
        "Поїздку завершено\nПоточна поїздка: {trip_distance_km} км / {trip_duration}\n\n" +
            "Поточна статистика.\nВитрачено: {trip_discharged_kwh} кВт·год\nРекуперовано: {trip_regenerated_kwh} кВт·год\n" +
            "Баланс АКБ: {trip_net_kwh} кВт·год ({trip_net_kwh_per_100km} кВт·год/100 км), SOC: {soc_start}% -> {soc_end}%\n" +
            "Загалом: {total_distance_km} км / {total_duration}\n\n" +
            "Загальна статистика.\nВитрачено: {total_discharged_kwh} кВт·год\nРекуперовано: {total_regenerated_kwh} кВт·год\n" +
            "Баланс АКБ: {total_net_kwh} кВт·год ({total_net_kwh_per_100km} кВт·год/100 км), SOC: {total_soc_start}% -> {total_soc_end}%"
    private const val PRE_EMOJI_TRIP_SUMMARY_EN =
        "Trip complete\nCurrent trip: {trip_distance_km} km / {trip_duration}\n\n" +
            "Current statistics.\nUsed: {trip_discharged_kwh} kWh\nRecovered: {trip_regenerated_kwh} kWh\n" +
            "Battery net: {trip_net_kwh} kWh ({trip_net_kwh_per_100km} kWh/100 km), SOC: {soc_start}% -> {soc_end}%\n" +
            "Total: {total_distance_km} km / {total_duration}\n\n" +
            "Total statistics.\nUsed: {total_discharged_kwh} kWh\nRecovered: {total_regenerated_kwh} kWh\n" +
            "Battery net: {total_net_kwh} kWh ({total_net_kwh_per_100km} kWh/100 km), SOC: {total_soc_start}% -> {total_soc_end}%"
    private const val HISTORIC_TRIP_SUMMARY_AVERAGE_UK =
        "Поїздку завершено\nПоточна поїздка: {trip_distance_km} км / {trip_duration}\nПоточна витрата: {trip_energy_kwh} кВт·год ({trip_avg_kwh_per_100km} кВт·год/100 км), SOC: {soc_start}% -> {soc_end}%\nЗагалом: {total_distance_km} км / {total_duration}\nЗагальна витрата: {total_energy_kwh} кВт·год ({total_avg_kwh_per_100km} кВт·год/100 км), SOC: {total_soc_start}% -> {total_soc_end}%"
    private const val HISTORIC_TRIP_SUMMARY_AVERAGE_EN =
        "Trip complete\nCurrent trip: {trip_distance_km} km / {trip_duration}\nCurrent energy used: {trip_energy_kwh} kWh ({trip_avg_kwh_per_100km} kWh/100 km), SOC: {soc_start}% -> {soc_end}%\nTotal: {total_distance_km} km / {total_duration}\nTotal energy used: {total_energy_kwh} kWh ({total_avg_kwh_per_100km} kWh/100 km), SOC: {total_soc_start}% -> {total_soc_end}%"
    private const val HISTORIC_TRIP_SUMMARY_SAME_SOC_UK =
        "Поїздку завершено\nПоточна поїздка: {trip_distance_km} км / {trip_duration}\nВитрата: {trip_energy_kwh} кВт·год, SOC: {soc_start}% -> {soc_end}%\nЗагалом: {total_distance_km} км / {total_duration}\nВитрата: {total_energy_kwh} кВт·год, SOC: {soc_start}% -> {soc_end}%"
    private const val HISTORIC_TRIP_SUMMARY_SAME_SOC_EN =
        "Trip complete\nCurrent trip: {trip_distance_km} km / {trip_duration}\nEnergy used: {trip_energy_kwh} kWh, SOC: {soc_start}% -> {soc_end}%\nTotal: {total_distance_km} km / {total_duration}\nEnergy used: {total_energy_kwh} kWh, SOC: {soc_start}% -> {soc_end}%"
    private const val HISTORIC_CHARGING_STARTED_UK =
        "Заряджання розпочато\nSOC: {soc}%\nПотужність: {battery_power_kw} кВт"
    private const val HISTORIC_CHARGING_STARTED_EN =
        "Charging started\nSOC: {soc}%\nPower: {battery_power_kw} kW"
    private const val HISTORIC_CHARGING_PROGRESS_UK =
        "Заряд: {soc}%\nЗа крок: +{charge_step_added_percent}% / +{charge_step_added_kwh} кВт·год\nЧас кроку: {charge_step_duration}\nЗа сесію: +{charge_added_percent}% / +{charge_added_kwh} кВт·год\nЧас сесії: {charge_duration}"
    private const val HISTORIC_CHARGING_PROGRESS_EN =
        "Charge: {soc}%\nThis step: +{charge_step_added_percent}% / +{charge_step_added_kwh} kWh\nStep time: {charge_step_duration}\nSession total: +{charge_added_percent}% / +{charge_added_kwh} kWh\nSession time: {charge_duration}"
    private const val HISTORIC_CHARGING_STOPPED_UK =
        "Заряджання зупинено\nSOC: {soc}%\nТривалість: {charge_duration}"
    private const val HISTORIC_CHARGING_STOPPED_EN =
        "Charging stopped\nSOC: {soc}%\nDuration: {charge_duration}"
    private const val HISTORIC_LOW_12V_VOLTAGE_UK =
        "Низька напруга 12V\nНапруга: {battery_12v} В\nЧас: {time}"
    private const val HISTORIC_LOW_12V_VOLTAGE_EN =
        "Low 12V voltage\nVoltage: {battery_12v} V\nTime: {time}"
    private const val HISTORIC_TRIP_SUMMARY_UK =
        "Поїздку завершено\nПоточна поїздка: {trip_distance_km} км / {trip_duration}\nВитрата: {trip_energy_kwh} кВт·год, SOC: {soc_start}% -> {soc_end}%\nЗагалом: {total_distance_km} км / {total_duration}\nВитрата: {total_energy_kwh} кВт·год, SOC: {total_soc_start}% -> {total_soc_end}%"
    private const val HISTORIC_TRIP_SUMMARY_EN =
        "Trip complete\nCurrent trip: {trip_distance_km} km / {trip_duration}\nEnergy used: {trip_energy_kwh} kWh, SOC: {soc_start}% -> {soc_end}%\nTotal: {total_distance_km} km / {total_duration}\nEnergy used: {total_energy_kwh} kWh, SOC: {total_soc_start}% -> {total_soc_end}%"

    private val current = mapOf(
        TelegramEventType.CHARGING_STARTED to mapOf(TelegramTemplateLanguage.UK to CHARGING_STARTED_UK, TelegramTemplateLanguage.EN to CHARGING_STARTED_EN),
        TelegramEventType.CHARGING_PROGRESS to mapOf(TelegramTemplateLanguage.UK to CHARGING_PROGRESS_UK, TelegramTemplateLanguage.EN to CHARGING_PROGRESS_EN),
        TelegramEventType.CHARGED_TO_100 to mapOf(TelegramTemplateLanguage.UK to CHARGED_TO_100_UK, TelegramTemplateLanguage.EN to CHARGED_TO_100_EN),
        TelegramEventType.CHARGING_STOPPED to mapOf(TelegramTemplateLanguage.UK to CHARGING_STOPPED_UK, TelegramTemplateLanguage.EN to CHARGING_STOPPED_EN),
        TelegramEventType.CHARGE_GUN_CONNECTED to mapOf(TelegramTemplateLanguage.UK to CHARGE_GUN_CONNECTED_UK, TelegramTemplateLanguage.EN to CHARGE_GUN_CONNECTED_EN),
        TelegramEventType.CHARGE_GUN_DISCONNECTED to mapOf(TelegramTemplateLanguage.UK to CHARGE_GUN_DISCONNECTED_UK, TelegramTemplateLanguage.EN to CHARGE_GUN_DISCONNECTED_EN),
        TelegramEventType.LOW_12V_VOLTAGE to mapOf(TelegramTemplateLanguage.UK to LOW_12V_VOLTAGE_UK, TelegramTemplateLanguage.EN to LOW_12V_VOLTAGE_EN),
        TelegramEventType.TELEMETRY_UNAVAILABLE to mapOf(TelegramTemplateLanguage.UK to TELEMETRY_UNAVAILABLE_UK, TelegramTemplateLanguage.EN to TELEMETRY_UNAVAILABLE_EN),
        TelegramEventType.TRIP_SUMMARY to mapOf(TelegramTemplateLanguage.UK to TRIP_SUMMARY_UK, TelegramTemplateLanguage.EN to TRIP_SUMMARY_EN)
    )

    private val preEmoji = mapOf(
        TelegramEventType.CHARGING_STARTED to mapOf(TelegramTemplateLanguage.UK to PRE_EMOJI_CHARGING_STARTED_UK, TelegramTemplateLanguage.EN to PRE_EMOJI_CHARGING_STARTED_EN),
        TelegramEventType.CHARGING_PROGRESS to mapOf(TelegramTemplateLanguage.UK to PRE_EMOJI_CHARGING_PROGRESS_UK, TelegramTemplateLanguage.EN to PRE_EMOJI_CHARGING_PROGRESS_EN),
        TelegramEventType.CHARGED_TO_100 to mapOf(TelegramTemplateLanguage.UK to PRE_EMOJI_CHARGED_TO_100_UK, TelegramTemplateLanguage.EN to PRE_EMOJI_CHARGED_TO_100_EN),
        TelegramEventType.CHARGING_STOPPED to mapOf(TelegramTemplateLanguage.UK to PRE_EMOJI_CHARGING_STOPPED_UK, TelegramTemplateLanguage.EN to PRE_EMOJI_CHARGING_STOPPED_EN),
        TelegramEventType.CHARGE_GUN_CONNECTED to mapOf(TelegramTemplateLanguage.UK to PRE_EMOJI_CHARGE_GUN_CONNECTED_UK, TelegramTemplateLanguage.EN to PRE_EMOJI_CHARGE_GUN_CONNECTED_EN),
        TelegramEventType.CHARGE_GUN_DISCONNECTED to mapOf(TelegramTemplateLanguage.UK to PRE_EMOJI_CHARGE_GUN_DISCONNECTED_UK, TelegramTemplateLanguage.EN to PRE_EMOJI_CHARGE_GUN_DISCONNECTED_EN),
        TelegramEventType.LOW_12V_VOLTAGE to mapOf(TelegramTemplateLanguage.UK to PRE_EMOJI_LOW_12V_VOLTAGE_UK, TelegramTemplateLanguage.EN to PRE_EMOJI_LOW_12V_VOLTAGE_EN),
        TelegramEventType.TELEMETRY_UNAVAILABLE to mapOf(TelegramTemplateLanguage.UK to PRE_EMOJI_TELEMETRY_UNAVAILABLE_UK, TelegramTemplateLanguage.EN to PRE_EMOJI_TELEMETRY_UNAVAILABLE_EN),
        TelegramEventType.TRIP_SUMMARY to mapOf(TelegramTemplateLanguage.UK to PRE_EMOJI_TRIP_SUMMARY_UK, TelegramTemplateLanguage.EN to PRE_EMOJI_TRIP_SUMMARY_EN)
    )

    private val historic = mapOf(
        TelegramEventType.CHARGING_STARTED to mapOf(
            TelegramTemplateLanguage.UK to setOf(HISTORIC_CHARGING_STARTED_UK),
            TelegramTemplateLanguage.EN to setOf(
                HISTORIC_CHARGING_STARTED_EN,
                "Charging started at {soc}% ({battery_power_kw} kW) at {time}."
            )
        ),
        TelegramEventType.CHARGING_PROGRESS to mapOf(
            TelegramTemplateLanguage.UK to setOf(
                HISTORIC_CHARGING_PROGRESS_UK,
                PRE_ETA_CHARGING_PROGRESS_UK,
                "Заряд: {soc}%\nДодано: {charge_added_percent}% / {charge_added_kwh} кВт·год",
                "Заряд: {soc}%\nЗа крок: +{charge_step_added_percent}% / +{charge_step_added_kwh} кВт·год\nЗа сесію: +{charge_added_percent}% / +{charge_added_kwh} кВт·год"
            ),
            TelegramTemplateLanguage.EN to setOf(
                HISTORIC_CHARGING_PROGRESS_EN,
                PRE_ETA_CHARGING_PROGRESS_EN,
                "Charge: {soc}%\nAdded: {charge_added_percent}% / {charge_added_kwh} kWh",
                "Charging progress: {soc}% (+{charge_added_percent}%, {charge_added_kwh} kWh), {battery_power_kw} kW.",
                "Charge: {soc}%\nThis step: +{charge_step_added_percent}% / +{charge_step_added_kwh} kWh\nSession total: +{charge_added_percent}% / +{charge_added_kwh} kWh"
            )
        ),
        TelegramEventType.TRIP_SUMMARY to mapOf(
            TelegramTemplateLanguage.UK to setOf(
                PRE_SPLIT_TRIP_UK,
                PREVIOUS_TRIP_SUMMARY_UK,
                HISTORIC_TRIP_SUMMARY_AVERAGE_UK,
                HISTORIC_TRIP_SUMMARY_UK,
                "Поїздку завершено\nВідстань: {trip_distance_km} км за {trip_duration}\nSOC: {soc_start}% -> {soc_end}%\nЕнергія: {trip_energy_kwh} кВт·год",
                "Поїздку завершено\nПоточна поїздка: {trip_distance_km} км / {trip_duration}\nВитрата: {trip_energy_kwh} кВт·год, SOC: {soc_start}% -> {soc_end}%\nЗагалом: {total_distance_km} км / {total_duration}\nВитрата: {total_energy_kwh} кВт·год",
                HISTORIC_TRIP_SUMMARY_SAME_SOC_UK
            ),
            TelegramTemplateLanguage.EN to setOf(
                PRE_SPLIT_TRIP_EN,
                PREVIOUS_TRIP_SUMMARY_EN,
                HISTORIC_TRIP_SUMMARY_AVERAGE_EN,
                HISTORIC_TRIP_SUMMARY_EN,
                "Trip complete\nDistance: {trip_distance_km} km in {trip_duration}\nSOC: {soc_start}% -> {soc_end}%\nEnergy: {trip_energy_kwh} kWh",
                "Trip complete: {trip_distance_km} km, {trip_energy_kwh} kWh at {time}.",
                "Trip complete\nCurrent trip: {trip_distance_km} km / {trip_duration}\nEnergy used: {trip_energy_kwh} kWh, SOC: {soc_start}% -> {soc_end}%\nTotal: {total_distance_km} km / {total_duration}\nEnergy used: {total_energy_kwh} kWh",
                HISTORIC_TRIP_SUMMARY_SAME_SOC_EN
            )
        ),
        TelegramEventType.CHARGED_TO_100 to mapOf(
            TelegramTemplateLanguage.UK to setOf(HISTORIC_CHARGED_TO_100_UK),
            TelegramTemplateLanguage.EN to setOf(
                HISTORIC_CHARGED_TO_100_EN,
                "Charging complete: {soc}%, {remaining_energy_kwh} kWh remaining, range {range_km} km at {time}."
            )
        ),
        TelegramEventType.CHARGING_STOPPED to mapOf(
            TelegramTemplateLanguage.EN to setOf(
                PRE_SUMMARY_CHARGING_STOPPED_EN,
                HISTORIC_CHARGING_STOPPED_EN,
                "Charging stopped at {soc}% after {charge_duration}; added {charge_added_percent}% / {charge_added_kwh} kWh at {time}."
            ),
            TelegramTemplateLanguage.UK to setOf(PRE_SUMMARY_CHARGING_STOPPED_UK, HISTORIC_CHARGING_STOPPED_UK)
        ),
        TelegramEventType.CHARGE_GUN_CONNECTED to mapOf(
            TelegramTemplateLanguage.EN to setOf("Charge gun connected at {soc}% at {time}.")
        ),
        TelegramEventType.CHARGE_GUN_DISCONNECTED to mapOf(
            TelegramTemplateLanguage.EN to setOf("Charge gun disconnected at {soc}% at {time}.")
        ),
        TelegramEventType.LOW_12V_VOLTAGE to mapOf(
            TelegramTemplateLanguage.UK to setOf(HISTORIC_LOW_12V_VOLTAGE_UK),
            TelegramTemplateLanguage.EN to setOf(
                HISTORIC_LOW_12V_VOLTAGE_EN,
                "Low 12 V battery voltage: {battery_12v} V at {time}."
            )
        ),
        TelegramEventType.TELEMETRY_UNAVAILABLE to mapOf(
            TelegramTemplateLanguage.EN to setOf("Telemetry unavailable since {last_data_time}: {error} ({time}).")
        )
    )

    fun defaultTemplate(type: TelegramEventType, language: TelegramTemplateLanguage): String =
        current.getValue(type).getValue(language)

    fun tripSummaryTemplate(
        language: TelegramTemplateLanguage,
        includeCurrent: Boolean,
        variables: Map<String, String> = emptyMap()
    ): String {
        val full = defaultTemplate(TelegramEventType.TRIP_SUMMARY, language)
        val uk = language == TelegramTemplateLanguage.UK
        val currentHeading = "\n\n" + if (uk) STOP_HEADING_UK else STOP_HEADING_EN
        val totalHeading = "\n\n" + if (uk) TRIP_HEADING_UK else TRIP_HEADING_EN
        var result = if (includeCurrent) full else full.substringBefore(currentHeading) + totalHeading + full.substringAfter(totalHeading)
        val warning = if (uk) "⚠️ Неповні дані" else "⚠️ Partial data"
        val unit = if (uk) "кВт·год/100 км" else "kWh/100 km"
        for ((prefix, heading) in listOf("trip" to currentHeading, "total" to totalHeading)) {
            val driving = "${prefix}_driving_kwh"
            val compressor = "${prefix}_compressor_kwh"
            if (!variables.hasReportValue(driving) || !variables.hasReportValue(compressor)) {
                result = result.lineSequence().filterNot { "{$driving}" in it || "{$compressor}" in it }.joinToString("\n")
            }
            if (variables["${prefix}_partial"] == "true") {
                val estimate = variables["${prefix}_partial_average"].orEmpty()
                // Older cached reports have no coverage decision. Keep their original warning.
                if (variables["${prefix}_partial_warning"] != "false") {
                    result = result.replace(heading, "$heading\n$warning")
                }
                result = result.replace(" ({${prefix}_net_kwh_per_100km} $unit)",
                    if (estimate.isEmpty()) "" else " (≈ $estimate $unit)")
            }
        }
        return result
    }

    internal fun chargingProgressTemplate(
        language: TelegramTemplateLanguage, values: Map<String, String>? = null, first: Boolean = false
    ): String {
        val uk = language == TelegramTemplateLanguage.UK
        return buildList {
            add(if (uk) "🔌 Тип заряджання: {charge_type}\n🔋 Заряд: {soc}%\n⚡ Потужність: {battery_power_kw} кВт"
                else "🔌 Charging type: {charge_type}\n🔋 Charge: {soc}%\n⚡ Power: {battery_power_kw} kW")
            addAll(chargingProgressBlocks(language, values, first))
            add(if (uk) "⏳ Заряд до 100%: {charge_time_to_full}\n🏁 Повний заряд об: {charge_full_time}\n🕒 Час: {time}"
                else "⏳ Time to 100%: {charge_time_to_full}\n🏁 Full charge at: {charge_full_time}\n🕒 Time: {time}")
        }.joinToString("\n\n")
    }

    internal fun chargingProgressBlocks(
        language: TelegramTemplateLanguage, values: Map<String, String>?, first: Boolean
    ): List<String> {
        val uk = language == TelegramTemplateLanguage.UK
        fun gains(prefix: String) = buildList {
            val percent = "${prefix}_added_percent"
            val energy = "${prefix}_added_kwh"
            if (values.hasReportValue(percent)) add("+{$percent}%")
            if (values.hasReportValue(energy)) add("+{$energy} ${if (uk) "кВт·год" else "kWh"}")
        }
        fun block(added: List<String>, label: String, timeLabel: String, duration: String) = buildList {
            if (added.isNotEmpty()) add("$label: ${added.joinToString(" / ")}")
            if (values.hasReportValue(duration)) add("$timeLabel: {$duration}")
        }.joinToString("\n")
        val step = gains("charge_step")
        val session = gains("charge")
        return buildList {
            if (!first || (session.isEmpty() && step.isNotEmpty())) {
                add(block(step, if (uk) "📈 За крок" else "📈 This step",
                    if (uk) "⏱️ Час кроку" else "⏱️ Step time", "charge_step_duration"))
            }
            add(block(session, if (uk) "📊 За сесію" else "📊 Session total",
                if (uk) "⏱️ Час сесії" else "⏱️ Session time", "charge_duration"))
        }.filter(String::isNotEmpty)
    }

    fun classify(type: TelegramEventType, template: String): TelegramBuiltInTemplateMatch? {
        // Whitespace and line endings can be deliberate user edits.
        current[type]?.entries?.firstOrNull { it.value == template }?.let {
            return TelegramBuiltInTemplateMatch(it.key, historic = false)
        }
        preEmoji[type]?.entries?.firstOrNull { it.value == template }?.let {
            return TelegramBuiltInTemplateMatch(it.key, historic = true)
        }
        return historic[type]?.entries?.firstOrNull { template in it.value }?.let {
            TelegramBuiltInTemplateMatch(it.key, historic = true)
        }
    }

    fun isKnownBuiltIn(eventKey: String, template: String): Boolean =
        TelegramEventType.fromKey(eventKey)?.let { classify(it, template) != null } == true

    fun isKnownBuiltIn(event: TelegramEventType, template: String): Boolean =
        classify(event, template) != null

    fun isCurrentBuiltIn(eventKey: String, template: String): Boolean =
        TelegramEventType.fromKey(eventKey)?.let { classify(it, template)?.historic == false } == true

    fun isCurrentBuiltIn(event: TelegramEventType, template: String): Boolean =
        classify(event, template)?.historic == false

    fun isHistoricBuiltIn(eventKey: String, template: String): Boolean =
        TelegramEventType.fromKey(eventKey)?.let { classify(it, template)?.historic == true } == true

    fun isHistoricBuiltIn(event: TelegramEventType, template: String): Boolean =
        classify(event, template)?.historic == true

    fun classifyKnownSaved(eventKey: String, template: String): TelegramBuiltInTemplateMatch? =
        TelegramEventType.fromKey(eventKey)?.let { classify(it, template) }

    fun classifySaved(event: TelegramEventType, template: String): TelegramBuiltInTemplateMatch? =
        classify(event, template)

    fun migrateKnownSaved(eventKey: String, template: String): String {
        val type = TelegramEventType.fromKey(eventKey) ?: return template
        val match = classify(type, template) ?: return template
        return if (match.historic) defaultTemplate(type, match.language) else template
    }

}

object TelegramTemplateCatalog {
    private val chargeSummaryVariables = setOf(
        "soc", "charge_added_percent", "charge_added_kwh",
        "charge_start_time", "charge_end_time", "charge_duration_hhmm",
        "remaining_energy_kwh", "range_km", "time"
    )

    private val specs = mapOf(
        TelegramEventType.CHARGING_STARTED to TelegramTemplateSpec(
            TelegramBuiltInTemplates.CHARGING_STARTED_EN,
            setOf("soc", "battery_power_kw", "time")
        ),
        TelegramEventType.CHARGING_PROGRESS to TelegramTemplateSpec(
            TelegramBuiltInTemplates.CHARGING_PROGRESS_EN,
            setOf(
                "soc",
                "charge_step_added_percent",
                "charge_step_added_kwh",
                "charge_step_duration",
                "charge_added_percent",
                "charge_added_kwh",
                "charge_duration",
                "battery_power_kw",
                "charge_type",
                "charge_time_to_full",
                "charge_full_time",
                "time"
            )
        ),
        TelegramEventType.CHARGED_TO_100 to TelegramTemplateSpec(
            TelegramBuiltInTemplates.CHARGED_TO_100_EN,
            chargeSummaryVariables
        ),
        TelegramEventType.CHARGING_STOPPED to TelegramTemplateSpec(
            TelegramBuiltInTemplates.CHARGING_STOPPED_EN,
            chargeSummaryVariables + "charge_duration"
        ),
        TelegramEventType.CHARGE_GUN_CONNECTED to TelegramTemplateSpec(
            TelegramBuiltInTemplates.CHARGE_GUN_CONNECTED_EN,
            setOf("soc", "time")
        ),
        TelegramEventType.CHARGE_GUN_DISCONNECTED to TelegramTemplateSpec(
            TelegramBuiltInTemplates.CHARGE_GUN_DISCONNECTED_EN,
            setOf("soc", "time")
        ),
        TelegramEventType.LOW_12V_VOLTAGE to TelegramTemplateSpec(
            TelegramBuiltInTemplates.LOW_12V_VOLTAGE_EN,
            setOf("battery_12v", "time")
        ),
        TelegramEventType.TELEMETRY_UNAVAILABLE to TelegramTemplateSpec(
            TelegramBuiltInTemplates.TELEMETRY_UNAVAILABLE_EN,
            setOf("last_data_time", "error", "time")
        ),
        TelegramEventType.TRIP_SUMMARY to TelegramTemplateSpec(
            TelegramBuiltInTemplates.TRIP_SUMMARY_EN,
            setOf(
                "trip_distance_km",
                "trip_energy_kwh",
                "trip_avg_kwh_per_100km",
                "trip_discharged_kwh",
                "trip_driving_kwh",
                "trip_compressor_kwh",
                "trip_regenerated_kwh",
                "trip_net_kwh",
                "trip_net_kwh_per_100km",
                "trip_duration",
                "trip_start_time",
                "trip_end_time",
                "soc_start",
                "soc_end",
                "total_soc_start",
                "total_soc_end",
                "total_distance_km",
                "total_energy_kwh",
                "total_avg_kwh_per_100km",
                "total_discharged_kwh",
                "total_driving_kwh",
                "total_compressor_kwh",
                "total_regenerated_kwh",
                "total_net_kwh",
                "total_net_kwh_per_100km",
                "total_duration",
                "total_start_time",
                "total_end_time",
                "time"
            )
        )
    )

    val events: Set<TelegramEventType> = specs.keys

    fun spec(event: TelegramEventType): TelegramTemplateSpec = specs.getValue(event)

    fun defaultTemplate(event: TelegramEventType, language: TelegramTemplateLanguage): String =
        TelegramBuiltInTemplates.defaultTemplate(event, language)

    fun templateForRendering(
        event: TelegramEventType,
        template: String,
        language: TelegramTemplateLanguage,
        omitCurrent: Boolean,
        variables: Map<String, String> = emptyMap()
    ): String {
        if (event == TelegramEventType.CHARGING_PROGRESS) {
            val match = TelegramBuiltInTemplates.classify(event, template) ?: return template
            return TelegramBuiltInTemplates.chargingProgressTemplate(match.language, variables, omitCurrent)
        }
        if (event != TelegramEventType.TRIP_SUMMARY) return template
        val match = TelegramBuiltInTemplates.classify(event, template) ?: return template
        return TelegramBuiltInTemplates.tripSummaryTemplate(match.language, !omitCurrent, variables)
    }

    fun defaultTemplate(event: TelegramEventType): String = spec(event).defaultTemplate

    fun isKnownBuiltIn(eventKey: String, template: String): Boolean =
        TelegramBuiltInTemplates.isKnownBuiltIn(eventKey, template)

    fun isKnownBuiltIn(event: TelegramEventType, template: String): Boolean =
        TelegramBuiltInTemplates.isKnownBuiltIn(event, template)
}

// A null map is the template editor. A measured zero is present.
internal fun Map<String, String>?.hasReportValue(key: String): Boolean =
    this == null || this[key]?.let { it.isNotBlank() && it != "n/a" && it != "—" } == true

sealed interface TelegramTemplateToken {
    data class Text(val value: String) : TelegramTemplateToken
    data class Variable(val name: String, val position: Int) : TelegramTemplateToken
}

enum class TelegramTemplateErrorKind {
    EMPTY,
    TOO_LONG,
    MALFORMED_PLACEHOLDER,
    VARIABLE_NOT_ALLOWED,
    VALUE_MISSING
}

data class TelegramTemplateError(
    val kind: TelegramTemplateErrorKind,
    val position: Int? = null,
    val variable: String? = null,
    val actualLength: Int? = null
)

data class TelegramTemplateParseResult(
    val tokens: List<TelegramTemplateToken>,
    val errors: List<TelegramTemplateError>
) {
    val isValid: Boolean get() = errors.isEmpty()
}

object TelegramTemplateParser {
    private val variableName = Regex("[a-z][a-z0-9_]*")

    fun parse(template: String): TelegramTemplateParseResult {
        val tokens = mutableListOf<TelegramTemplateToken>()
        val errors = mutableListOf<TelegramTemplateError>()
        var textStart = 0
        var index = 0

        while (index < template.length) {
            when (template[index]) {
                '{' -> {
                    if (textStart < index) tokens += TelegramTemplateToken.Text(template.substring(textStart, index))
                    val close = template.indexOf('}', startIndex = index + 1)
                    if (close < 0) {
                        errors += TelegramTemplateError(TelegramTemplateErrorKind.MALFORMED_PLACEHOLDER, index)
                        textStart = template.length
                        break
                    }
                    val name = template.substring(index + 1, close)
                    if (!variableName.matches(name)) {
                        errors += TelegramTemplateError(
                            TelegramTemplateErrorKind.MALFORMED_PLACEHOLDER,
                            position = index,
                            variable = name.ifEmpty { null }
                        )
                    } else {
                        tokens += TelegramTemplateToken.Variable(name, index)
                    }
                    index = close + 1
                    textStart = index
                }
                '}' -> {
                    errors += TelegramTemplateError(TelegramTemplateErrorKind.MALFORMED_PLACEHOLDER, index)
                    index++
                }
                else -> index++
            }
        }
        if (textStart < template.length) tokens += TelegramTemplateToken.Text(template.substring(textStart))
        return TelegramTemplateParseResult(tokens, errors)
    }
}

data class TelegramTemplateRenderResult(
    val text: String?,
    val errors: List<TelegramTemplateError>,
    val limitState: TelegramPayloadLimitState = TelegramPayloadLimitState.NONE,
    val usedFallback: Boolean = false
) {
    val isSuccess: Boolean get() = errors.isEmpty()
}

enum class TelegramPayloadLimitState {
    NONE,
    TEMPLATE,
    WITH_LOCATION
}

object TelegramTemplateRenderer {
    fun validate(event: TelegramEventType, template: String): List<TelegramTemplateError> =
        validate(template, TelegramTemplateCatalog.spec(event).allowedVariables)

    fun validate(template: String, allowed: Set<String>): List<TelegramTemplateError> {
        val parsed = TelegramTemplateParser.parse(template)
        val errors = parsed.errors.toMutableList()
        val length = template.codePointCount(0, template.length)
        if (template.isBlank()) errors += TelegramTemplateError(TelegramTemplateErrorKind.EMPTY)
        if (length > TELEGRAM_MESSAGE_MAX_CHARS) {
            errors += TelegramTemplateError(TelegramTemplateErrorKind.TOO_LONG, actualLength = length)
        }
        parsed.tokens.filterIsInstance<TelegramTemplateToken.Variable>().forEach { token ->
            if (token.name !in allowed) {
                errors += TelegramTemplateError(
                    TelegramTemplateErrorKind.VARIABLE_NOT_ALLOWED,
                    position = token.position,
                    variable = token.name
                )
            }
        }
        return errors
    }

    fun render(
        event: TelegramEventType,
        template: String,
        values: Map<String, String>
    ): TelegramTemplateRenderResult = render(template, values, TelegramTemplateCatalog.spec(event).allowedVariables)

    fun render(template: String, values: Map<String, String>, allowed: Set<String>): TelegramTemplateRenderResult {
        val parsed = TelegramTemplateParser.parse(template)
        val errors = validate(template, allowed).toMutableList()
        parsed.tokens.filterIsInstance<TelegramTemplateToken.Variable>().forEach { token ->
            if (token.name !in values) {
                errors += TelegramTemplateError(
                    TelegramTemplateErrorKind.VALUE_MISSING,
                    position = token.position,
                    variable = token.name
                )
            }
        }
        if (errors.isNotEmpty()) {
            return TelegramTemplateRenderResult(
                null,
                errors,
                if (errors.any { it.kind == TelegramTemplateErrorKind.TOO_LONG }) {
                    TelegramPayloadLimitState.TEMPLATE
                } else {
                    TelegramPayloadLimitState.NONE
                }
            )
        }

        val rendered = buildString {
            parsed.tokens.forEach { token ->
                when (token) {
                    is TelegramTemplateToken.Text -> append(token.value)
                    is TelegramTemplateToken.Variable -> append(values.getValue(token.name))
                }
            }
        }
        val renderedLength = rendered.codePointCount(0, rendered.length)
        if (rendered.isBlank()) errors += TelegramTemplateError(TelegramTemplateErrorKind.EMPTY)
        if (renderedLength > TELEGRAM_MESSAGE_MAX_CHARS) {
            errors += TelegramTemplateError(TelegramTemplateErrorKind.TOO_LONG, actualLength = renderedLength)
        }
        return TelegramTemplateRenderResult(
            rendered.takeIf { errors.isEmpty() },
            errors,
            if (errors.any { it.kind == TelegramTemplateErrorKind.TOO_LONG }) {
                TelegramPayloadLimitState.TEMPLATE
            } else {
                TelegramPayloadLimitState.NONE
            }
        )
    }
}
