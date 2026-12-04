package io.tryvital.vitalsamsunghealth.workers

import io.tryvital.client.services.data.IngestibleTimeseriesResource
import io.tryvital.vitalsamsunghealth.model.processedresource.ProcessedResourceData
import io.tryvital.vitalsamsunghealth.model.processedresource.SummaryData
import io.tryvital.vitalsamsunghealth.model.processedresource.TimeSeriesData
import io.tryvital.vitalhealthcore.model.RemappedVitalResource
import io.tryvital.vitalhealthcore.model.VitalResource

/**
 * An empty payload of the same shape [readResourceByTimeRange] produces for [resource].
 *
 * Used to close a historical stage without data, e.g. after skipping a window, so the backend
 * still receives the final chunk.
 */
internal fun emptyResourceData(resource: RemappedVitalResource): ProcessedResourceData {
    fun quantity(resource: IngestibleTimeseriesResource) =
        ProcessedResourceData.TimeSeries(TimeSeriesData.QuantitySamples(resource, emptyList()))

    return when (resource.wrapped) {
        VitalResource.Activity -> ProcessedResourceData.Summary(SummaryData.Activities(emptyList()))
        VitalResource.Meal -> ProcessedResourceData.Summary(SummaryData.Meals(emptyList()))
        VitalResource.Workout -> ProcessedResourceData.Summary(SummaryData.Workouts(emptyList()))
        VitalResource.Sleep -> ProcessedResourceData.Summary(SummaryData.Sleeps(emptyList()))
        VitalResource.Body -> ProcessedResourceData.Summary(SummaryData.Body(emptyList(), emptyList(), emptyList(), emptyList(), emptyList()))
        VitalResource.Profile -> ProcessedResourceData.Summary(SummaryData.Profile(null, null, null))
        VitalResource.MenstrualCycle -> ProcessedResourceData.Summary(SummaryData.MenstrualCycles(emptyList()))
        VitalResource.BloodPressure -> ProcessedResourceData.TimeSeries(TimeSeriesData.BloodPressure(emptyList()))
        VitalResource.ActiveEnergyBurned -> quantity(IngestibleTimeseriesResource.CaloriesActive)
        VitalResource.BasalEnergyBurned -> quantity(IngestibleTimeseriesResource.CaloriesBasal)
        VitalResource.DistanceWalkingRunning -> quantity(IngestibleTimeseriesResource.Distance)
        VitalResource.FloorsClimbed -> quantity(IngestibleTimeseriesResource.FloorsClimbed)
        VitalResource.Steps -> quantity(IngestibleTimeseriesResource.Steps)
        VitalResource.Vo2Max -> quantity(IngestibleTimeseriesResource.Vo2Max)
        VitalResource.Temperature -> quantity(IngestibleTimeseriesResource.Temperature)
        VitalResource.RespiratoryRate -> quantity(IngestibleTimeseriesResource.RespiratoryRate)
        VitalResource.BloodOxygen -> quantity(IngestibleTimeseriesResource.BloodOxygen)
        VitalResource.HeartRate -> quantity(IngestibleTimeseriesResource.HeartRate)
        VitalResource.HeartRateVariability -> quantity(IngestibleTimeseriesResource.HeartRateVariability)
        VitalResource.Glucose -> quantity(IngestibleTimeseriesResource.BloodGlucose)
        VitalResource.Water -> quantity(IngestibleTimeseriesResource.Water)
    }
}
