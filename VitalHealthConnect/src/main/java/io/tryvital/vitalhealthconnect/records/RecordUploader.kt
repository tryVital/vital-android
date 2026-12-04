@file:OptIn(VitalPrivateApi::class)

package io.tryvital.vitalhealthconnect.records

import io.tryvital.client.VitalClient
import io.tryvital.client.services.VitalPrivateApi
import io.tryvital.client.services.data.LocalActivity
import io.tryvital.client.services.data.LocalBloodPressureSample
import io.tryvital.client.services.data.LocalBody
import io.tryvital.client.services.data.DataStage
import io.tryvital.client.services.data.IngestibleTimeseriesResource
import io.tryvital.client.services.data.LocalMenstrualCycle
import io.tryvital.client.services.data.ManualProviderSlug
import io.tryvital.client.services.data.LocalProfile
import io.tryvital.client.services.data.LocalQuantitySample
import io.tryvital.client.services.data.LocalSleep
import io.tryvital.client.services.data.LocalWorkout
import io.tryvital.client.services.data.ManualMealCreation
import io.tryvital.client.services.data.SummaryPayload
import io.tryvital.client.services.data.TimeseriesPayload
import io.tryvital.client.services.data.UploadChunkInfo
import io.tryvital.vitalhealthcore.records.RecordUploader
import io.tryvital.vitalhealthcore.records.UploadFailure
import retrofit2.Response
import java.time.Instant


class VitalClientRecordUploader(private val vitalClient: VitalClient) : RecordUploader {
    override suspend fun uploadSleeps(
        userId: String,
        startDate: Instant?,
        endDate: Instant?,
        timeZoneId: String?,
        sleepPayloads: List<LocalSleep>,
        stage: DataStage,
        chunk: UploadChunkInfo,
    ) {
        vitalClient.vitalPrivateService.addSleeps(
            userId, SummaryPayload(
                stage = stage,
                provider = ManualProviderSlug.HealthConnect,
                startDate = startDate,
                endDate = endDate,
                timeZoneId = timeZoneId,
                data = sleepPayloads,
                isFinalChunk = chunk.isFinalChunk,
                historicalPullId = chunk.historicalPullId,
                skippedWindows = chunk.skippedWindows,
            )
        ).throwOnErrorStatus()
    }

    override suspend fun uploadBody(
        userId: String,
        startDate: Instant?,
        endDate: Instant?,
        timeZoneId: String?,
        bodyPayload: LocalBody,
        stage: DataStage,
        chunk: UploadChunkInfo,
    ) {
        vitalClient.vitalPrivateService.addBody(
            userId, SummaryPayload(
                stage = stage,
                provider = ManualProviderSlug.HealthConnect,
                startDate = startDate,
                endDate = endDate,
                timeZoneId = timeZoneId,
                data = bodyPayload,
                isFinalChunk = chunk.isFinalChunk,
                historicalPullId = chunk.historicalPullId,
                skippedWindows = chunk.skippedWindows,
            )
        ).throwOnErrorStatus()
    }

    override suspend fun uploadProfile(
        userId: String,
        startDate: Instant?,
        endDate: Instant?,
        timeZoneId: String?,
        profilePayload: LocalProfile,
        stage: DataStage,
        chunk: UploadChunkInfo,
    ) {
        vitalClient.vitalPrivateService.addProfile(
            userId, SummaryPayload(
                stage = stage,
                provider = ManualProviderSlug.HealthConnect,
                startDate = startDate,
                endDate = endDate,
                timeZoneId = timeZoneId,
                data = profilePayload,
                isFinalChunk = chunk.isFinalChunk,
                historicalPullId = chunk.historicalPullId,
                skippedWindows = chunk.skippedWindows,
            )
        ).throwOnErrorStatus()
    }

    override suspend fun uploadActivities(
        userId: String,
        startDate: Instant?,
        endDate: Instant?,
        timeZoneId: String?,
        activityPayloads: List<LocalActivity>,
        stage: DataStage,
        chunk: UploadChunkInfo,
    ) {
        vitalClient.vitalPrivateService.addActivities(
            userId, SummaryPayload(
                stage = stage,
                provider = ManualProviderSlug.HealthConnect,
                startDate = startDate,
                endDate = endDate,
                timeZoneId = timeZoneId,
                data = activityPayloads,
                isFinalChunk = chunk.isFinalChunk,
                historicalPullId = chunk.historicalPullId,
                skippedWindows = chunk.skippedWindows,
            )
        ).throwOnErrorStatus()
    }

    override suspend fun uploadWorkouts(
        userId: String,
        startDate: Instant?,
        endDate: Instant?,
        timeZoneId: String?,
        workoutPayloads: List<LocalWorkout>,
        stage: DataStage,
        chunk: UploadChunkInfo,
    ) {
        vitalClient.vitalPrivateService.addWorkouts(
            userId, SummaryPayload(
                stage = stage,
                provider = ManualProviderSlug.HealthConnect,
                startDate = startDate,
                endDate = endDate,
                timeZoneId = timeZoneId,
                data = workoutPayloads,
                isFinalChunk = chunk.isFinalChunk,
                historicalPullId = chunk.historicalPullId,
                skippedWindows = chunk.skippedWindows,
            )
        ).throwOnErrorStatus()
    }

    override suspend fun uploadMenstrualCycles(
        userId: String,
        startDate: Instant?,
        endDate: Instant?,
        timeZoneId: String?,
        cyclePayloads: List<LocalMenstrualCycle>,
        stage: DataStage,
        chunk: UploadChunkInfo,
    ) {
        vitalClient.vitalPrivateService.addMenstrualCycles(
            userId, SummaryPayload(
                stage = stage,
                provider = ManualProviderSlug.HealthConnect,
                startDate = startDate,
                endDate = endDate,
                timeZoneId = timeZoneId,
                data = cyclePayloads,
                isFinalChunk = chunk.isFinalChunk,
                historicalPullId = chunk.historicalPullId,
                skippedWindows = chunk.skippedWindows,
            )
        ).throwOnErrorStatus()
    }

    override suspend fun uploadMeals(
        userId: String,
        startDate: Instant?,
        endDate: Instant?,
        timeZoneId: String?,
        mealPayloads: List<ManualMealCreation>,
        stage: DataStage,
        chunk: UploadChunkInfo,
    ) {
        vitalClient.vitalPrivateService.addMeals(
            userId, SummaryPayload(
                stage = stage,
                provider = ManualProviderSlug.HealthConnect,
                startDate = startDate,
                endDate = endDate,
                timeZoneId = timeZoneId,
                data = mealPayloads,
                isFinalChunk = chunk.isFinalChunk,
                historicalPullId = chunk.historicalPullId,
                skippedWindows = chunk.skippedWindows,
            )
        ).throwOnErrorStatus()
    }

    override suspend fun uploadQuantitySamples(
        resource: IngestibleTimeseriesResource,
        userId: String,
        startDate: Instant?,
        endDate: Instant?,
        timeZoneId: String?,
        quantitySamples: List<LocalQuantitySample>,
        stage: DataStage,
        chunk: UploadChunkInfo,
    ) {
        vitalClient.vitalPrivateService.timeseriesPost(
            userId, resource.toString(), TimeseriesPayload(
                stage = stage,
                provider = ManualProviderSlug.HealthConnect,
                startDate = startDate,
                endDate = endDate,
                timeZoneId = timeZoneId,
                data = quantitySamples,
                isFinalChunk = chunk.isFinalChunk,
                historicalPullId = chunk.historicalPullId,
                skippedWindows = chunk.skippedWindows,
            )
        ).throwOnErrorStatus()
    }

    override suspend fun uploadBloodPressure(
        userId: String,
        startDate: Instant?,
        endDate: Instant?,
        timeZoneId: String?,
        bloodPressurePayloads: List<LocalBloodPressureSample>,
        stage: DataStage,
        chunk: UploadChunkInfo,
    ) {
        vitalClient.vitalPrivateService.bloodPressureTimeseriesPost(
            userId, TimeseriesPayload(
                stage = stage,
                provider = ManualProviderSlug.HealthConnect,
                startDate = startDate,
                endDate = endDate,
                timeZoneId = timeZoneId,
                data = bloodPressurePayloads,
                isFinalChunk = chunk.isFinalChunk,
                historicalPullId = chunk.historicalPullId,
                skippedWindows = chunk.skippedWindows,
            )
        ).throwOnErrorStatus()
    }
}

internal inline fun <reified T> Response<T>.throwOnErrorStatus() {
    if (!isSuccessful) {
        throw UploadFailure(this.code(), this.errorBody()?.string() ?: "empty body")
    }
}
