package io.codemyriad.zirmeto.models

import io.codemyriad.zirmeto.core.models.ModelPart
import io.codemyriad.zirmeto.core.models.SpeechModel
import io.codemyriad.zirmeto.data.models.ModelRepository
import io.codemyriad.zirmeto.data.models.ModelStatus
import io.codemyriad.zirmeto.data.settings.SettingsRepository
import io.codemyriad.zirmeto.processing.CohereNanoInstall
import io.codemyriad.zirmeto.processing.CohereNanoStatus
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.shareIn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

data class SpeechChoice(val selected: SpeechModel, val includedAvailable: Boolean)

/** Selection for new jobs. Persisted job pins are resolved independently. */
class SpeechSelection(
    private val settings: SettingsRepository,
    private val models: ModelRepository,
    scope: CoroutineScope,
    private val cohere: CohereNanoInstall,
) {
    private val selectionLock = Mutex()
    val state: Flow<SpeechChoice> = flow {
        settings.initializeStyleNotice()
        val cohereStatus = cohere.status
        emitAll(combine(settings.speechModel, models.status, cohereStatus) { _, _, _ -> resolveChoice() })
    }.distinctUntilChanged().shareIn(scope, SharingStarted.Eagerly, replay = 1)

    private suspend fun resolveChoice(): SpeechChoice = selectionLock.withLock {
        val available = false // Historical Whistle identities are never offered for a new job.
        val status = models.status.value
        val parakeetReady = status[ModelPart.SPEECH] == ModelStatus.Ready
        val nano = cohere.status.value
        val cohereReady = status[ModelPart.COHERE] == ModelStatus.Ready || nano == CohereNanoStatus.Ready
        val saved = if (ModelPart.SPEECH in status || ModelPart.COHERE in status) {
            settings.resolveSpeechModel(parakeetReady, available, cohereReady)
        } else {
            settings.speechModel.first()
        }
        val selected = if (nano == CohereNanoStatus.Unavailable && saved != SpeechModel.PARAKEET && !cohereReady) {
            SpeechModel.PARAKEET
        } else {
            SpeechModel.chosen(saved, available, parakeetReady, cohereReady)
        }
        SpeechChoice(selected, available)
    }

    suspend fun selected(): SpeechModel {
        // A newly queued job must see an already installed model even before a Settings collector exists.
        models.refresh()
        cohere.refresh()
        return resolveChoice().selected
    }

    suspend fun choose(model: SpeechModel) {
        require(model != SpeechModel.INCLUDED) { "Included unavailable on this device" }
        if (model == SpeechModel.COHERE_NANO) {
            require(models.ready(ModelPart.COHERE) || cohere.refresh() == CohereNanoStatus.Ready) {
                "Cohere Transcribe 2 Nano is not installed"
            }
        }
        models.refresh()
        resolveChoice()
        settings.setSpeechModel(model)
    }

    suspend fun consented(models: ModelRepository, identity: String? = null): Boolean {
        // Unknown persisted pins may enter validation, but the factory refuses them before any engine/download.
        val model = if (identity == null) selected() else SpeechModel.identityOrNull(identity)
        val speechPart = model?.speechPart
        return when {
            model == null || speechPart == null -> true
            model == SpeechModel.COHERE_NANO && cohere.refresh() == CohereNanoStatus.Ready -> true
            else -> models.consented(speechPart)
        }
    }
}
