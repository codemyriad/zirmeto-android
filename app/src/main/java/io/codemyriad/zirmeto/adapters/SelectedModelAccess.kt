package io.codemyriad.zirmeto.adapters

import io.codemyriad.zirmeto.core.models.ModelPart
import io.codemyriad.zirmeto.core.models.ModelPlan
import io.codemyriad.zirmeto.data.settings.SpeakerChoices
import io.codemyriad.zirmeto.engine.job.ModelAccess

/** A job snapshots the processing choices; changing a switch cannot alter a running native inference. */
class SelectedModelAccess(
    private val delegate: ModelAccess,
    private val choices: SpeakerChoices,
    private val consentedCheck: (suspend () -> Boolean)? = null,
) : ModelAccess by delegate {
    override suspend fun consented(): Boolean = consentedCheck?.invoke() ?: delegate.consented()

    override fun ready(part: ModelPart): Boolean = choices.enabled(part) && delegate.ready(part)

    override fun plan(): ModelPlan = ModelPlan(delegate.plan().missing.filter { choices.enabled(it.part) })
}
