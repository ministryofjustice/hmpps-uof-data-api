package uk.gov.justice.digital.hmpps.hmppsuofdataapi.listener

import com.fasterxml.jackson.annotation.JsonIgnoreProperties
import com.fasterxml.jackson.annotation.JsonProperty
import com.fasterxml.jackson.databind.DeserializationFeature
import com.fasterxml.jackson.databind.ObjectMapper
import com.fasterxml.jackson.module.kotlin.jacksonObjectMapper
import com.fasterxml.jackson.module.kotlin.readValue
import io.awspring.cloud.sqs.annotation.SqsListener
import org.slf4j.LoggerFactory
import org.springframework.stereotype.Service
import uk.gov.justice.digital.hmpps.hmppsuofdataapi.service.PrisonerMergeService

const val PRISONER_MERGED_EVENT_TYPE = "prison-offender-events.prisoner.merged"

@Service
class PrisonerEventListener(
  private val prisonerMergeService: PrisonerMergeService,
) {
  private val objectMapper: ObjectMapper = jacksonObjectMapper()
    .configure(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES, false)

  @SqsListener("prisonerevent", factory = "hmppsQueueContainerFactoryProxy")
  fun onPrisonerEvent(requestJson: String) {
    val sqsMessage: SqsMessage = objectMapper.readValue(requestJson)
    val eventType = sqsMessage.messageAttributes.eventType.value

    if (eventType != PRISONER_MERGED_EVENT_TYPE) {
      log.info("Ignoring message with type {}", eventType)
      return
    }

    val event: DomainEvent = objectMapper.readValue(sqsMessage.message)
    val retained = event.additionalInformation?.nomsNumber
    val removed = event.additionalInformation?.removedNomsNumber
    require(!retained.isNullOrBlank() && !removed.isNullOrBlank()) {
      "Merge event is missing nomsNumber or removedNomsNumber"
    }

    prisonerMergeService.merge(removedPrisonerNumber = removed, retainedPrisonerNumber = retained)
  }

  private companion object {
    private val log = LoggerFactory.getLogger(PrisonerEventListener::class.java)
  }
}

@JsonIgnoreProperties(ignoreUnknown = true)
data class SqsMessage(
  @param:JsonProperty("Message") val message: String,
  @param:JsonProperty("MessageAttributes") val messageAttributes: MessageAttributes,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class MessageAttributes(
  val eventType: MessageAttribute,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class MessageAttribute(
  @param:JsonProperty("Value") val value: String,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class DomainEvent(
  val eventType: String? = null,
  val additionalInformation: AdditionalInformation? = null,
)

@JsonIgnoreProperties(ignoreUnknown = true)
data class AdditionalInformation(
  val nomsNumber: String? = null,
  val removedNomsNumber: String? = null,
)
