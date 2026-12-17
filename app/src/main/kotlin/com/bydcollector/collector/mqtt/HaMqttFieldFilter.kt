package com.bydcollector.collector.mqtt

import com.bydcollector.collector.data.normalized.NormalizedFieldCatalog
import com.bydcollector.collector.data.normalized.NormalizedFieldDefinition
import com.bydcollector.collector.data.normalized.GbBatteryFields

object HaMqttFieldFilter {
    private val fieldsByKey = NormalizedFieldCatalog.fields.associateBy { it.fieldKey }

    internal fun definition(key: String) = fieldsByKey[key] ?: GbBatteryFields.byKey[key]

    fun isPublishable(field: NormalizedFieldDefinition, config: HaMqttConfig): Boolean {
        if (!config.isCategoryEnabled(field.category.mqttKey)) return false
        return field.mqttDefaultEnabled
    }

    fun publishableRows(
        rows: List<com.bydcollector.collector.data.normalized.StoredNormalizedState>,
        config: HaMqttConfig,
        batteryFields: List<NormalizedFieldDefinition> = emptyList()
    ): List<com.bydcollector.collector.data.normalized.StoredNormalizedState> {
        val indexed = batteryFields.associateBy { it.fieldKey }
        return rows.filter { row ->
            val field = fieldsByKey[row.fieldKey] ?: indexed[row.fieldKey] ?: return@filter false
            isPublishable(field, config)
        }
    }
}
