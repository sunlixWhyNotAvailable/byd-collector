package com.bydcollector.collector.data.input

import com.bydcollector.collector.data.normalized.NormalizedFieldCatalog
import com.bydcollector.collector.service.TelegramOrderedInput

/** Raw dependencies of Trips, automatic messages and every supported bot report. */
object BusinessSourceCatalog {
    val keys: Set<String> = BusinessInputCheckpointKeys.ALL + TelegramOrderedInput.rawSourceKeys +
        NormalizedFieldCatalog.batteryLowestTemp.sourceKeys + NormalizedFieldCatalog.batteryHighestTemp.sourceKeys +
        NormalizedFieldCatalog.kpiSourceKeys + NormalizedFieldCatalog.fields
            .filter { it.fieldKey.startsWith("perfume_") }.flatMap { it.sourceKeys }
}
