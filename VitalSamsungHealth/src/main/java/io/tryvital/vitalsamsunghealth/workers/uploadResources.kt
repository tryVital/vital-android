package io.tryvital.vitalsamsunghealth.workers

import io.tryvital.client.services.data.UploadChunkInfo
import io.tryvital.client.services.data.DataStage
import io.tryvital.vitalsamsunghealth.model.processedresource.ProcessedResourceData
import io.tryvital.vitalsamsunghealth.model.processedresource.SummaryData
import io.tryvital.vitalsamsunghealth.model.processedresource.TimeSeriesData
import io.tryvital.vitalhealthcore.records.RecordUploader
import java.time.Instant
import java.util.Date

internal suspend fun uploadResources(
    data: ProcessedResourceData,
    uploader: RecordUploader,
    stage: DataStage,
    userId: String,
    start: Instant? = null,
    end: Instant? = null,
    timeZoneId: String,
    chunk: UploadChunkInfo = UploadChunkInfo.Final,
) {
    when (data) {
        is ProcessedResourceData.Summary -> when (data.summaryData) {
            is SummaryData.Activities -> uploader.uploadActivities(
                userId, start, end, timeZoneId,
                data.summaryData.activities,
                stage,
                chunk,
            )
            is SummaryData.Body -> uploader.uploadBody(
                userId, start, end, timeZoneId,
                data.summaryData.toBodyPayload(),
                stage,
                chunk,
            )
            is SummaryData.Profile -> uploader.uploadProfile(
                userId, start, end, timeZoneId,
                data.summaryData.toProfilePayload(),
                stage,
                chunk,
            )
            is SummaryData.Sleeps -> uploader.uploadSleeps(
                userId, start, end, timeZoneId,
                data.summaryData.samples,
                stage,
                chunk,
            )
            is SummaryData.Workouts -> uploader.uploadWorkouts(
                userId, start, end, timeZoneId,
                data.summaryData.samples,
                stage,
                chunk,
            )
            is SummaryData.MenstrualCycles -> uploader.uploadMenstrualCycles(
                userId, start, end, timeZoneId,
                data.summaryData.cycles,
                stage,
                chunk,
            )
            is SummaryData.Meals -> uploader.uploadMeals(
                userId, start, end, timeZoneId,
                data.summaryData.meals,
                stage,
                chunk,
            )
        }

        is ProcessedResourceData.TimeSeries -> when (data.timeSeriesData) {
            is TimeSeriesData.BloodPressure -> uploader.uploadBloodPressure(
                userId, start, end, timeZoneId,
                data.timeSeriesData.samples,
                stage,
                chunk,
            )
            is TimeSeriesData.QuantitySamples -> uploader.uploadQuantitySamples(
                data.timeSeriesData.resource,
                userId, start, end, timeZoneId,
                data.timeSeriesData.samples,
                stage,
                chunk,
            )
        }
    }
}