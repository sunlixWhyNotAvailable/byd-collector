package com.bydcollector.collector.data.normalized

enum class AuxVoltageSource(val fieldKey: String) {
    BATTERY("aux_voltage_v"),
    SUPPLY("aux_supply_voltage_v")
}

//semantic catalog that maps curated raw keys to stable fields exposed to dashboard, mqtt, and influx
object NormalizedFieldCatalog {
    const val CATALOG_VERSION = "normalized-direct-v18-20261215-aux-supply"

    val soc = number(
        fieldKey = "soc",
        category = NormalizedCategory.BATTERY,
        unit = "%",
        displayName = "Battery SOC display",
        deviceClass = "battery",
        stateClass = "measurement",
        sourceKeys = listOf("statistic_1014_1145045040_5"),
        normalizerId = "decoded_percent_0_100"
    )
    val socEstimate = number(
        fieldKey = "soc_estimate",
        category = NormalizedCategory.BATTERY,
        unit = "%",
        displayName = "Battery SOC estimate",
        deviceClass = "battery",
        stateClass = "measurement",
        sourceKeys = listOf("statistic_1014_1134559272_5"),
        normalizerId = "decoded_percent_0_100"
    )
    val socInternal = number("soc_internal", NormalizedCategory.BATTERY, "%", "Battery SOC internal", "battery", "measurement", listOf("statistic_remaining_battery_power"), "decoded_percent_0_100")
    val batteryRemainingEnergy = number("battery_remaining_energy_kwh", NormalizedCategory.BATTERY, "kWh", "Battery remaining energy", "energy_storage", "measurement", listOf("power_battery_remain_electricity"), "decoded_number_non_negative")
    val tripEnergy = number("trip_energy_kwh", NormalizedCategory.BATTERY, "kWh", "Trip energy", "energy", null, listOf("statistic_statistic_this_trip_total_elec_consumption"), "decoded_number_raw")
    val tripDischarged = number("trip_discharged_kwh", NormalizedCategory.BATTERY, "kWh", "Trip battery discharged", "energy", null, listOf("charging_charge_battery_volt", "charging_charge_current"), "power_session_energy")
    val tripRegenerated = number("trip_regenerated_kwh", NormalizedCategory.BATTERY, "kWh", "Trip battery recovered", "energy", null, listOf("charging_charge_battery_volt", "charging_charge_current"), "power_session_energy")
    val tripNet = number("trip_net_kwh", NormalizedCategory.BATTERY, "kWh", "Trip battery net", "energy", null, listOf("charging_charge_battery_volt", "charging_charge_current"), "power_session_energy")
    val energyFields: List<NormalizedFieldDefinition> get() = listOf(tripDischarged, tripRegenerated, tripNet)
    val cumulativeEnergy = number("cumulative_energy_kwh", NormalizedCategory.BATTERY, "kWh", "Cumulative energy", "energy", "total", listOf("statistic_total_elec_consumption"), "decoded_number_raw")

    val batterySoh = number("battery_soh_percent", NormalizedCategory.BATTERY, "%", "Battery SOH", "battery", "measurement", listOf("statistic_1014_1145045032_5"), "decoded_percent_0_100")
    val hvBatteryVoltage = number("hv_battery_voltage_v", NormalizedCategory.BATTERY, "V", "HV battery voltage", "voltage", "measurement", listOf("charging_charge_battery_volt"), "decoded_voltage_v")
    val chargeCurrent = number("charge_current_a", NormalizedCategory.BATTERY, "A", "Charge current", "current", "measurement", listOf("charging_charge_current"), "decoded_current_a")
    //splits hv power into signed/charge/discharge views because charging power alone misses driving/v2l discharge
    val batteryPower = number("battery_power_kw", NormalizedCategory.BATTERY, "kW", "Battery power", "power", "measurement", listOf("charging_charge_battery_volt", "charging_charge_current"), "derived_signed_hv_power_kw")
    val batteryChargePower = number("battery_charge_power_kw", NormalizedCategory.BATTERY, "kW", "Battery charge power", "power", "measurement", listOf("charging_charge_battery_volt", "charging_charge_current"), "derived_hv_charge_power_kw")
    val batteryDischargePower = number("battery_discharge_power_kw", NormalizedCategory.BATTERY, "kW", "Battery discharge power", "power", "measurement", listOf("charging_charge_battery_volt", "charging_charge_current"), "derived_hv_discharge_power_kw")
    val auxVoltage = number(AuxVoltageSource.BATTERY.fieldKey, NormalizedCategory.BATTERY, "V", "12V battery", "voltage", "measurement", listOf("ota_battery_voltage"), "decoded_voltage_v")
    val auxSupplyVoltage = number(AuxVoltageSource.SUPPLY.fieldKey, NormalizedCategory.BATTERY, "V", "12V supply", "voltage", "measurement", listOf("ota_battery_power_voltage"), "decoded_voltage_v")
    val batteryHighestCellVoltage = number("battery_highest_cell_voltage_raw", NormalizedCategory.BATTERY, "V", "Cell max voltage", "voltage", "measurement", listOf("statistic_highest_battery_voltage"), "raw_number_milli_non_negative")
    val batteryLowestCellVoltage = number("battery_lowest_cell_voltage_raw", NormalizedCategory.BATTERY, "V", "Cell min voltage", "voltage", "measurement", listOf("statistic_lowest_battery_voltage"), "raw_number_milli_non_negative")
    val insideTemp = number("inside_temp_c_raw", NormalizedCategory.CLIMATE, "°C", "Cabin temperature", "temperature", "measurement", listOf("ac_ac_temp_inside"), "raw_temperature_c")
    val outsideTemp = number("outside_temp_c_raw", NormalizedCategory.CLIMATE, "°C", "Outside temperature", "temperature", "measurement", listOf("ac_1000_1077936184_5"), "raw_temperature_c")
    val batteryHighestTemp = number("battery_highest_temp_raw", NormalizedCategory.BATTERY, "°C", "Battery max temperature", "temperature", "measurement", listOf("statistic_1014_1148190752_5"), "raw_temp_c_offset_40")
    val batteryLowestTemp = number("battery_lowest_temp_raw", NormalizedCategory.BATTERY, "°C", "Battery min temperature", "temperature", "measurement", listOf("statistic_1014_1148190736_5"), "raw_temp_c_offset_40")
    val frontMotorTemp = number("front_motor_temp_raw", NormalizedCategory.MOTION, "°C", "Front motor temperature", "temperature", "measurement", listOf("gb_1039_1154482192_5"), "decoded_number_raw")
    val rearMotorTemp = number("rear_motor_temp_raw", NormalizedCategory.MOTION, "°C", "Rear motor temperature", "temperature", "measurement", listOf("gb_trear_motor_temp"), "decoded_number_raw")
    val remainingRangeKm = number("remaining_range_km", NormalizedCategory.BATTERY, "km", "EV range", "distance", "measurement", listOf("statistic_elec_driving_range_yun"), "decoded_number_non_negative")
    val odometerKm = number("odometer_km", NormalizedCategory.MOTION, "km", "Odometer", "distance", "total_increasing", listOf("statistic_1014_1246765072_5"), "raw_number_deci_non_negative")
    val speedKmh = number("speed_kmh", NormalizedCategory.MOTION, "km/h", "Speed", "speed", "measurement", listOf("speed_1013_-1807745016_7"), "decoded_speed_kmh")
    val chargeGunConnected = bool("charge_gun_connected_raw", NormalizedCategory.BATTERY, "Charging gun connected", "plug", listOf("charging_1009_876609586_5"), "charging_gun_connected_openapi")
    val chargingGunType = textEnum("charging_gun_type", NormalizedCategory.BATTERY, "Charging gun type", "charging_1009_876609586_5", "charging_gun_type_openapi", mqttDefaultEnabled = true)
    val chargingType = textEnum("charging_type", NormalizedCategory.BATTERY, "Charging type", "charging_1009_876609592_5", "charging_type_openapi", mqttDefaultEnabled = true)
    val chargingBatteryDeviceState = textEnum("charging_battery_device_state", NormalizedCategory.BATTERY, "Charging battery device state", "charging_1009_876609560_5", "charging_battery_device_state_openapi", mqttDefaultEnabled = true)
    val chargingTimeRemaining = NormalizedFieldDefinition(
        fieldKey = "charging_time_remaining",
        category = NormalizedCategory.BATTERY,
        valueType = NormalizedValueType.TEXT,
        unit = null,
        displayName = "Charging time remaining",
        deviceClass = null,
        stateClass = null,
        entityPlatform = "sensor",
        sourceKeys = listOf("charging_1009_1146095640_5", "charging_1009_1146095648_5"),
        normalizerId = "charging_time_remaining_hh_mm_ss",
        mqttDefaultEnabled = true
    )
    val acPower = bool("ac_power", NormalizedCategory.CLIMATE, "Climate", null, listOf("ac_1000_1077936144_5"), "zero_false_nonzero_true")
    //Owner-approved SL07 working watts interpretation; this is compressor power, not confirmed whole-HVAC load.
    val acCompressorPowerKw = number("ac_compressor_power_kw", NormalizedCategory.CLIMATE, "kW", "AC compressor power", "power", "measurement", listOf("power_compressor_consume_power"), "raw_number_milli_non_negative")
    val driverTempSetpoint = number("driver_temp_setpoint_raw", NormalizedCategory.CLIMATE, "°C", "Driver temperature setting", "temperature", "measurement", listOf("ac_1000_1077936168_5"), "raw_temperature_c", mqttDefaultEnabled = false)
    val acWindLevel = number("ac_wind_level_raw", NormalizedCategory.CLIMATE, "level", "Fan speed", null, "measurement", listOf("ac_wind_level"), "ac_wind_level_0_7", mqttDefaultEnabled = false)
    val perfume1RemainingPercent = number("perfume_1_remaining_percent", NormalizedCategory.CLIMATE, "%", "Perfume slot 1 estimated remaining", null, "measurement", listOf("ac_1000_1242562584_5"), "decoded_percent_0_100")
    val perfume2RemainingPercent = number("perfume_2_remaining_percent", NormalizedCategory.CLIMATE, "%", "Perfume slot 2 estimated remaining", null, "measurement", listOf("ac_1000_1242562592_5"), "decoded_percent_0_100")
    val perfume3RemainingPercent = number("perfume_3_remaining_percent", NormalizedCategory.CLIMATE, "%", "Perfume slot 3 estimated remaining", null, "measurement", listOf("ac_1000_1242562600_5"), "decoded_percent_0_100")
    val perfume1Installed = bool("perfume_1_installed", NormalizedCategory.CLIMATE, "Perfume slot 1 installed", null, listOf("ac_1000_1242562612_5"), "strict_binary_flag")
    val perfume2Installed = bool("perfume_2_installed", NormalizedCategory.CLIMATE, "Perfume slot 2 installed", null, listOf("ac_1000_1242562614_5"), "strict_binary_flag")
    val perfume3Installed = bool("perfume_3_installed", NormalizedCategory.CLIMATE, "Perfume slot 3 installed", null, listOf("ac_1000_1242562616_5"), "strict_binary_flag")
    val driverDoorLock = bool("ota_lf_door_lock", NormalizedCategory.BODY, "Driver door lock", null, listOf("ota_lf_door_lock"), "door_lock_state_locked", mqttDefaultEnabled = false)
    val passengerDoorLock = bool("rf_door_lock_raw", NormalizedCategory.BODY, "Passenger door lock", null, listOf("bodywork_rf_door_lock_status"), "door_lock_state_locked", mqttDefaultEnabled = false)
    val driverDoor = bool("driver_door_open", NormalizedCategory.BODY, "Driver door", "door", listOf("bodywork_left_hand_front_door"), "zero_closed_nonzero_open")
    val passengerDoor = bool("passenger_door_open", NormalizedCategory.BODY, "Passenger door", "door", listOf("bodywork_right_hand_front_door"), "zero_closed_nonzero_open")
    val leftRearDoor = bool("left_rear_door_open", NormalizedCategory.BODY, "Rear left door", "door", listOf("bodywork_left_hand_rear_door"), "zero_closed_nonzero_open")
    val rightRearDoor = bool("right_rear_door_open", NormalizedCategory.BODY, "Rear right door", "door", listOf("bodywork_right_hand_rear_door"), "zero_closed_nonzero_open")
    val hood = bool("hood_open", NormalizedCategory.BODY, "Hood", "opening", listOf("bodywork_hood"), "zero_closed_nonzero_open")
    val trunkDoor = bool("trunk_open", NormalizedCategory.BODY, "Trunk", "door", listOf("bodywork_luggage_door"), "zero_closed_nonzero_open")
    val leftFrontWindow = number("lf_window_percent", NormalizedCategory.BODY, "%", "Driver window", null, "measurement", listOf("bodywork_1001_947912728_5"), "decoded_percent_0_100")
    val rightFrontWindow = bool("rf_window_open_raw", NormalizedCategory.BODY, "Passenger window", "window", listOf("bodywork_1001_1267728396_5"), "zero_false_nonzero_true")
    val rightFrontWindowPercent = number("rf_window_percent", NormalizedCategory.BODY, "%", "Passenger window", null, "measurement", listOf("bodywork_1001_1267728400_5"), "decoded_percent_0_100")
    val leftRearWindow = number("lr_window_percent", NormalizedCategory.BODY, "%", "Rear left window", null, "measurement", listOf("bodywork_1001_947912736_5"), "decoded_percent_0_100")
    val rightRearWindow = number("rr_window_percent", NormalizedCategory.BODY, "%", "Rear right window", null, "measurement", listOf("bodywork_1001_947912752_5"), "decoded_percent_0_100")
    val sunroofPosition = number(
        "bodywork_sunroof_windoblind_position",
        NormalizedCategory.BODY,
        null,
        "Sunroof/windblind position raw",
        null,
        null,
        listOf("bodywork_sunroof_windoblind_position"),
        "raw_integer_enum_0_1_2_4"
    )
    val panoramaSunshade = number("bodywork_sunshade_panel_percent", NormalizedCategory.BODY, "%", "Panorama sunshade status", null, "measurement", listOf("bodywork_sunshade_panel_percent"), "decoded_percent_0_100")
    val tirePressureLf = number("tire_pressure_lf_raw", NormalizedCategory.SAFETY, "kPa", "Driver tire pressure", "pressure", "measurement", listOf("tyre_1016_-1728052956_5"), "raw_number_kpa_non_negative")
    val tirePressureRf = number("tire_pressure_rf_raw", NormalizedCategory.SAFETY, "kPa", "Passenger tire pressure", "pressure", "measurement", listOf("tyre_1016_-1728052952_5"), "raw_number_kpa_non_negative")
    val tirePressureLr = number("tire_pressure_lr_raw", NormalizedCategory.SAFETY, "kPa", "Rear left tire pressure", "pressure", "measurement", listOf("tyre_1016_-1728052948_5"), "raw_number_kpa_non_negative")
    val tirePressureRr = number("tire_pressure_rr_raw", NormalizedCategory.SAFETY, "kPa", "Rear right tire pressure", "pressure", "measurement", listOf("tyre_1016_-1728052944_5"), "raw_number_kpa_non_negative")
    val tireTempLf = number("tire_temp_lf_raw", NormalizedCategory.SAFETY, "°C", "Driver tire temperature", "temperature", "measurement", listOf("instrument_1007_1246797848_5"), "decoded_number_raw")
    val tireTempRf = number("tire_temp_rf_raw", NormalizedCategory.SAFETY, "°C", "Passenger tire temperature", "temperature", "measurement", listOf("instrument_1007_1246797860_5"), "decoded_number_raw")
    val tireTempLr = number("tire_temp_lr_raw", NormalizedCategory.SAFETY, "°C", "Rear left tire temperature", "temperature", "measurement", listOf("instrument_1007_1246797872_5"), "decoded_number_raw")
    val tireTempRr = number("tire_temp_rr_raw", NormalizedCategory.SAFETY, "°C", "Rear right tire temperature", "temperature", "measurement", listOf("instrument_1007_1246797884_5"), "decoded_number_raw")
    val tireStateLf = textEnum("tyre_state_lf", NormalizedCategory.SAFETY, "Driver tire status", "tyre_1016_-1728052957_5", "tyre_pressure_state_openapi")
    val tireStateRf = textEnum("tyre_state_rf", NormalizedCategory.SAFETY, "Passenger tire status", "tyre_1016_-1728052953_5", "tyre_pressure_state_openapi")
    val tireStateLr = textEnum("tyre_state_lr", NormalizedCategory.SAFETY, "Rear left tire status", "tyre_1016_-1728052949_5", "tyre_pressure_state_openapi")
    val tireStateRr = textEnum("tyre_state_rr", NormalizedCategory.SAFETY, "Rear right tire status", "tyre_1016_-1728052945_5", "tyre_pressure_state_openapi")
    val frontMotorSpeed = number("front_motor_speed_raw", NormalizedCategory.MOTION, "RPM", "Front motor speed", null, "measurement", listOf("engine_front_motor_speed"), "decoded_number_raw")
    val acCompressorMode = bool("ac_compressor_mode_raw", NormalizedCategory.CLIMATE, "AC compressor mode raw", null, listOf("ac_compressor_mode"), "zero_false_nonzero_true", mqttDefaultEnabled = false)
    val passengerTempSetpoint = number("passenger_temp_setpoint_raw", NormalizedCategory.CLIMATE, "°C", "Passenger temperature setpoint", "temperature", "measurement", listOf("ac_1000_1077936176_5"), "raw_temperature_c", mqttDefaultEnabled = false)
    val trunkPositionPercent = number("trunk_position_percent_raw", NormalizedCategory.BODY, "%", "Trunk position percent raw", null, "measurement", listOf("bodywork_backdoor_position_feedback"), "decoded_percent_0_100")
    val v2lDischargeActive = bool("v2l_discharge_active_raw", NormalizedCategory.BATTERY, "V2L discharge active raw", null, listOf("charging_charging_vtov_discharge_status"), "zero_false_nonzero_true")
    val rearMotorSpeed = number("rear_motor_speed_raw", NormalizedCategory.MOTION, "RPM", "Rear motor speed raw", null, "measurement", listOf("engine_rear_motor_speed"), "decoded_number_raw")
    val frontMotorTorque = number("front_motor_torque", NormalizedCategory.MOTION, "Nm", "Front motor torque", null, "measurement", listOf("engine_1012_1141899288_7"), "decoded_number_raw")
    val rearMotorTorque = number("rear_motor_torque", NormalizedCategory.MOTION, "Nm", "Rear motor torque", null, "measurement", listOf("engine_1012_1169162280_7"), "decoded_number_raw")
    val frontMotorCurrentRaw = number("front_motor_current_raw", NormalizedCategory.MOTION, null, "Front motor current raw", null, null, listOf("charging_1009_1186988040_7"), "decoded_number_raw")
    val rearMotorCurrentRaw = number("rear_motor_current_raw", NormalizedCategory.MOTION, null, "Rear motor current raw", null, null, listOf("charging_1009_1186988056_7"), "decoded_number_raw")
    val frontMotorIpmTemp = number("front_motor_ipm_temp_raw", NormalizedCategory.MOTION, "°C", "Front motor IPM temperature raw", "temperature", "measurement", listOf("gb_front_motor_ipm_temp"), "decoded_number_raw")
    val rearMotorIpmTemp = number("rear_motor_ipm_temp_raw", NormalizedCategory.MOTION, "°C", "Rear motor IPM temperature raw", "temperature", "measurement", listOf("gb_rear_motor_ipm_temp"), "decoded_number_raw")
    val frontMotorBusVoltage = number("front_motor_bus_voltage_raw", NormalizedCategory.MOTION, "V", "Front motor bus voltage raw", "voltage", "measurement", listOf("gb_1039_1169162248_5"), "decoded_voltage_v")
    val rearMotorBusVoltage = number("rear_motor_bus_voltage_raw", NormalizedCategory.MOTION, "V", "Rear motor bus voltage raw", "voltage", "measurement", listOf("gb_rear_motor_bus_voltage"), "decoded_voltage_v")
    val gearAutoMode = textEnum("gear_auto_mode_raw", NormalizedCategory.MOTION, "Gear auto mode", "gearbox_1011_555745336_5", "gearbox_auto_mode_openapi")
    val pm25Inside = number("pm25_inside", NormalizedCategory.CLIMATE, "µg/m³", "PM2.5 inside", null, "measurement", listOf("pm2p5_value_in"), "decoded_number_non_negative")
    val pm25Outside = number("pm25_outside", NormalizedCategory.CLIMATE, "µg/m³", "PM2.5 outside", null, "measurement", listOf("pm2p5_value_out"), "decoded_number_non_negative")
    val radarLeftFront = number("radar_1025_neg_1728053151_5", NormalizedCategory.SAFETY, "cm", "Radar left front", "distance", "measurement", listOf("radar_1025_-1728053151_5"), "decoded_number_non_negative", mqttDefaultEnabled = false)
    val radarFrontLeftMid = number("radar_1025_neg_1728053150_5", NormalizedCategory.SAFETY, "cm", "Radar front left mid", "distance", "measurement", listOf("radar_1025_-1728053150_5"), "decoded_number_non_negative", mqttDefaultEnabled = false)
    val radarFrontRightMid = number("radar_1025_neg_1728053149_5", NormalizedCategory.SAFETY, "cm", "Radar front right mid", "distance", "measurement", listOf("radar_1025_-1728053149_5"), "decoded_number_non_negative", mqttDefaultEnabled = false)
    val radarRightFront = number("radar_1025_neg_1728053148_5", NormalizedCategory.SAFETY, "cm", "Radar right front", "distance", "measurement", listOf("radar_1025_-1728053148_5"), "decoded_number_non_negative", mqttDefaultEnabled = false)
    val radarLeft = number("radar_1025_neg_1728053147_5", NormalizedCategory.SAFETY, "cm", "Radar left", "distance", "measurement", listOf("radar_1025_-1728053147_5"), "decoded_number_non_negative", mqttDefaultEnabled = false)
    val radarLeftRear = number("radar_1025_neg_1728053146_5", NormalizedCategory.SAFETY, "cm", "Radar left rear", "distance", "measurement", listOf("radar_1025_-1728053146_5"), "decoded_number_non_negative", mqttDefaultEnabled = false)
    val radarRightRear = number("radar_1025_neg_1728053145_5", NormalizedCategory.SAFETY, "cm", "Radar right rear", "distance", "measurement", listOf("radar_1025_-1728053145_5"), "decoded_number_non_negative", mqttDefaultEnabled = false)
    val radarRight = number("radar_1025_neg_1728053144_5", NormalizedCategory.SAFETY, "cm", "Radar right", "distance", "measurement", listOf("radar_1025_-1728053144_5"), "decoded_number_non_negative", mqttDefaultEnabled = false)
    val batteryAverageTemp = number("battery_average_temp_raw", NormalizedCategory.BATTERY, "°C", "Battery average temperature", "temperature", "measurement", listOf("statistic_average_battery_temp"), "raw_temp_c_offset_40")
    val chargerConnected = bool("charger_connected_raw", NormalizedCategory.BATTERY, "Charger connected", "plug", listOf("charging_1009_89128973_5"), "charger_connected_openapi")
    val maxDischargePowerAllow = number("max_discharge_power_allow_raw", NormalizedCategory.BATTERY, null, "Max discharge power allow raw", null, null, listOf("statistic_1014_877658120_5"), "number_raw")
    val maxDischargePowerAllowKw = number("max_discharge_power_allow_kw", NormalizedCategory.BATTERY, "kW", "Discharge power limit", "power", "measurement", maxDischargePowerAllow.sourceKeys, "raw_number_deci_non_negative")

    val locationLatitude = number("location_latitude", NormalizedCategory.LOCATION, "°", "GPS latitude", null, "measurement", listOf("android_gps"), "android_gps")
    val locationLongitude = number("location_longitude", NormalizedCategory.LOCATION, "°", "GPS longitude", null, "measurement", listOf("android_gps"), "android_gps")
    val locationAccuracy = number("location_accuracy_m", NormalizedCategory.LOCATION, "m", "GPS accuracy", "distance", "measurement", listOf("android_gps"), "android_gps")
    val locationSpeed = number("location_speed_kmh", NormalizedCategory.LOCATION, "km/h", "GPS speed", "speed", "measurement", listOf("android_gps"), "android_gps")
    val locationAltitude = number("location_altitude_m", NormalizedCategory.LOCATION, "m", "GPS altitude", "distance", "measurement", listOf("android_gps"), "android_gps")
    val locationBearing = number("location_bearing_deg", NormalizedCategory.LOCATION, "°", "GPS bearing", null, "measurement", listOf("android_gps"), "android_gps")
    val locationFixAge = number("location_fix_age_ms", NormalizedCategory.LOCATION, "ms", "GPS fix age", "duration", "measurement", listOf("android_gps"), "android_gps")
    val locationFixTimestamp = textEnum("location_fix_timestamp", NormalizedCategory.LOCATION, "GPS fix timestamp", "android_gps", "android_gps", mqttDefaultEnabled = true)
    val locationQuality = textEnum("location_quality", NormalizedCategory.LOCATION, "GPS quality", "android_gps", "android_gps", mqttDefaultEnabled = true)

    val fields: List<NormalizedFieldDefinition> = listOf(
        soc,
        socEstimate,
        socInternal,
        batteryRemainingEnergy,
        tripEnergy,
        tripDischarged,
        tripRegenerated,
        tripNet,
        cumulativeEnergy,
        batterySoh,
        hvBatteryVoltage,
        chargeCurrent,
        batteryPower,
        batteryChargePower,
        batteryDischargePower,
        auxVoltage,
        auxSupplyVoltage,
        batteryHighestCellVoltage,
        batteryLowestCellVoltage,
        insideTemp,
        outsideTemp,
        batteryHighestTemp,
        batteryLowestTemp,
        frontMotorTemp,
        rearMotorTemp,
        remainingRangeKm,
        odometerKm,
        speedKmh,
        chargeGunConnected,
        chargingGunType,
        chargingType,
        chargingBatteryDeviceState,
        chargingTimeRemaining,
        acPower,
        acCompressorPowerKw,
        driverTempSetpoint,
        acWindLevel,
        perfume1RemainingPercent,
        perfume2RemainingPercent,
        perfume3RemainingPercent,
        perfume1Installed,
        perfume2Installed,
        perfume3Installed,
        driverDoorLock,
        passengerDoorLock,
        driverDoor,
        passengerDoor,
        leftRearDoor,
        rightRearDoor,
        hood,
        trunkDoor,
        leftFrontWindow,
        rightFrontWindow,
        rightFrontWindowPercent,
        leftRearWindow,
        rightRearWindow,
        sunroofPosition,
        panoramaSunshade,
        tirePressureLf,
        tirePressureRf,
        tirePressureLr,
        tirePressureRr,
        tireTempLf,
        tireTempRf,
        tireTempLr,
        tireTempRr,
        tireStateLf,
        tireStateRf,
        tireStateLr,
        tireStateRr,
        frontMotorSpeed,
        acCompressorMode,
        passengerTempSetpoint,
        trunkPositionPercent,
        v2lDischargeActive,
        rearMotorSpeed,
        frontMotorTorque,
        rearMotorTorque,
        frontMotorCurrentRaw,
        rearMotorCurrentRaw,
        frontMotorIpmTemp,
        rearMotorIpmTemp,
        frontMotorBusVoltage,
        rearMotorBusVoltage,
        gearAutoMode,
        pm25Inside,
        pm25Outside,
        radarLeftFront,
        radarFrontLeftMid,
        radarFrontRightMid,
        radarRightFront,
        radarLeft,
        radarLeftRear,
        radarRightRear,
        radarRight,
        batteryAverageTemp,
        chargerConnected,
        maxDischargePowerAllow,
        maxDischargePowerAllowKw,
        locationLatitude,
        locationLongitude,
        locationAccuracy,
        locationSpeed,
        locationAltitude,
        locationBearing,
        locationFixAge,
        locationFixTimestamp,
        locationQuality
    )

    /** Dashboard fields share one source definition for display freshness and helper validation. */
    val kpiFields = listOf(soc, batteryRemainingEnergy, cumulativeEnergy, odometerKm, insideTemp, acCompressorPowerKw,
        perfume1RemainingPercent, perfume2RemainingPercent, perfume3RemainingPercent,
        batterySoh, batteryChargePower, batteryDischargePower, remainingRangeKm,
        batteryAverageTemp, batteryHighestCellVoltage, batteryLowestCellVoltage,
        hvBatteryVoltage, chargeCurrent, auxVoltage, auxSupplyVoltage)
    val kpiKeys: Set<String> = kpiFields.map { it.fieldKey }.toSet()
    val kpiSourceKeys: Set<String> = kpiFields.flatMap { it.sourceKeys }.toSet()
    // Adding the range fallback input must not accelerate Main/Secondary recording reads.
    val kpiReconcileSourceKeys: Set<String> = kpiSourceKeys - cumulativeEnergy.sourceKeys.toSet()

    private fun textEnum(
        fieldKey: String,
        category: NormalizedCategory,
        displayName: String,
        sourceKey: String,
        normalizerId: String,
        mqttDefaultEnabled: Boolean = false
    ): NormalizedFieldDefinition {
        return NormalizedFieldDefinition(
            fieldKey = fieldKey,
            category = category,
            valueType = NormalizedValueType.TEXT,
            unit = null,
            displayName = displayName,
            deviceClass = null,
            stateClass = null,
            entityPlatform = "sensor",
            sourceKeys = listOf(sourceKey),
            normalizerId = normalizerId,
            mqttDefaultEnabled = mqttDefaultEnabled
        )
    }

    private fun number(
        fieldKey: String,
        category: NormalizedCategory,
        unit: String?,
        displayName: String,
        deviceClass: String?,
        stateClass: String?,
        sourceKeys: List<String>,
        normalizerId: String,
        mqttDefaultEnabled: Boolean = true
    ): NormalizedFieldDefinition {
        return NormalizedFieldDefinition(
            fieldKey = fieldKey,
            category = category,
            valueType = NormalizedValueType.NUMBER,
            unit = unit,
            displayName = displayName,
            deviceClass = deviceClass,
            stateClass = stateClass,
            entityPlatform = "sensor",
            sourceKeys = sourceKeys,
            normalizerId = normalizerId,
            mqttDefaultEnabled = mqttDefaultEnabled
        )
    }

    private fun bool(
        fieldKey: String,
        category: NormalizedCategory,
        displayName: String,
        deviceClass: String?,
        sourceKeys: List<String>,
        normalizerId: String,
        mqttDefaultEnabled: Boolean = true
    ): NormalizedFieldDefinition {
        return NormalizedFieldDefinition(
            fieldKey = fieldKey,
            category = category,
            valueType = NormalizedValueType.BOOLEAN,
            unit = null,
            displayName = displayName,
            deviceClass = deviceClass,
            stateClass = null,
            entityPlatform = "binary_sensor",
            sourceKeys = sourceKeys,
            normalizerId = normalizerId,
            mqttDefaultEnabled = mqttDefaultEnabled
        )
    }
}
