package uk.gov.justice.digital.hmpps.hmppsuofdataapi.integration.listener

import org.assertj.core.api.Assertions.assertThat
import org.awaitility.Awaitility.await
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.never
import org.mockito.kotlin.verify
import org.springframework.beans.factory.annotation.Autowired
import org.springframework.jdbc.core.JdbcTemplate
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean
import software.amazon.awssdk.services.sns.model.MessageAttributeValue
import software.amazon.awssdk.services.sns.model.PublishRequest
import software.amazon.awssdk.services.sqs.model.PurgeQueueRequest
import software.amazon.awssdk.services.sqs.model.SendMessageRequest
import uk.gov.justice.digital.hmpps.hmppsuofdataapi.integration.IntegrationTestBaseWithPostgres
import uk.gov.justice.digital.hmpps.hmppsuofdataapi.service.PrisonerMergeService
import uk.gov.justice.hmpps.sqs.HmppsQueue
import uk.gov.justice.hmpps.sqs.HmppsQueueService
import uk.gov.justice.hmpps.sqs.MissingQueueException
import uk.gov.justice.hmpps.sqs.countAllMessagesOnQueue
import java.time.Duration

class PrisonerMergeListenerIntTest : IntegrationTestBaseWithPostgres() {

  @Autowired
  private lateinit var hmppsQueueService: HmppsQueueService

  @Autowired
  private lateinit var jdbcTemplate: JdbcTemplate

  @MockitoSpyBean
  private lateinit var prisonerMergeService: PrisonerMergeService

  private val domainEventsTopic by lazy {
    hmppsQueueService.findByTopicId("domainevents") ?: throw MissingQueueException("domainevents topic not found")
  }

  private val prisonerEventQueue by lazy {
    hmppsQueueService.findByQueueId("prisonerevent") as HmppsQueue
  }

  @BeforeEach
  fun setUp() {
    with(prisonerEventQueue) {
      sqsClient.purgeQueue(PurgeQueueRequest.builder().queueUrl(queueUrl).build()).get()
      sqsDlqClient!!.purgeQueue(PurgeQueueRequest.builder().queueUrl(dlqUrl).build()).get()
    }
    jdbcTemplate.update("DELETE FROM report_log")
    jdbcTemplate.update("DELETE FROM report")
  }

  @Test
  fun `moves every report for the removed prison number to the retained one and logs each change`() {
    val first = insertReport(offenderNo = REMOVED)
    val deleted = insertReport(offenderNo = REMOVED, deleted = true)
    val untouched = insertReport(offenderNo = OTHER)

    publishMergeEvent(retained = RETAINED, removed = REMOVED)

    await().atMost(Duration.ofSeconds(10)).untilAsserted {
      assertThat(offenderNoOf(first)).isEqualTo(RETAINED)
      assertThat(offenderNoOf(deleted)).isEqualTo(RETAINED)
    }
    assertThat(offenderNoOf(untouched)).isEqualTo(OTHER)

    val logs = jdbcTemplate.queryForList(
      """
      SELECT report_id, username, action, details->>'reason' AS reason,
             details->>'offenderNoBefore' AS before, details->>'offenderNoAfter' AS after
        FROM report_log ORDER BY report_id
      """.trimIndent(),
    )
    assertThat(logs).hasSize(2)
    assertThat(logs.map { (it["report_id"] as Number).toLong() }).containsExactly(first, deleted)
    logs.forEach {
      assertThat(it["username"]).isEqualTo("UOF_DATA_API")
      assertThat(it["action"]).isEqualTo("REPORT_MODIFIED")
      assertThat(it["reason"]).isEqualTo("PRISONER_MERGED")
      assertThat(it["before"]).isEqualTo(REMOVED)
      assertThat(it["after"]).isEqualTo(RETAINED)
    }
    assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM report WHERE updated_date IS NULL AND offender_no = ?", Int::class.java, RETAINED)).isZero()
    await().atMost(Duration.ofSeconds(10)).untilAsserted { assertQueuesEmpty() }
  }

  @Test
  fun `changes nothing when there are no reports for the removed prison number`() {
    val untouched = insertReport(offenderNo = OTHER)

    publishMergeEvent(retained = RETAINED, removed = REMOVED)

    await().atMost(Duration.ofSeconds(10)).untilAsserted {
      verify(prisonerMergeService).merge(REMOVED, RETAINED)
      assertQueuesEmpty()
    }
    assertThat(offenderNoOf(untouched)).isEqualTo(OTHER)
    assertThat(reportLogCount()).isZero()
  }

  @Test
  fun `changes nothing when the removed and retained prison numbers are the same`() {
    val report = insertReport(offenderNo = RETAINED)

    publishMergeEvent(retained = RETAINED, removed = RETAINED)

    await().atMost(Duration.ofSeconds(10)).untilAsserted {
      verify(prisonerMergeService).merge(RETAINED, RETAINED)
      assertQueuesEmpty()
    }
    assertThat(offenderNoOf(report)).isEqualTo(RETAINED)
    assertThat(reportLogCount()).isZero()
  }

  @Test
  fun `ignores other event types`() {
    val report = insertReport(offenderNo = REMOVED)

    sendToQueue(eventType = "prisoner-offender-search.prisoner.updated", retained = RETAINED, removed = REMOVED)

    await().atMost(Duration.ofSeconds(10)).untilAsserted { assertQueuesEmpty() }
    verify(prisonerMergeService, never()).merge(any(), any())
    assertThat(offenderNoOf(report)).isEqualTo(REMOVED)
  }

  @Test
  fun `sends a merge event without a removed prison number to the dead letter queue`() {
    val report = insertReport(offenderNo = REMOVED)

    publishMergeEvent(retained = RETAINED, removed = null)

    awaitOneMessageOnDlq()
    verify(prisonerMergeService, never()).merge(any(), any())
    assertThat(offenderNoOf(report)).isEqualTo(REMOVED)
  }

  @Test
  fun `sends a merge event without a retained prison number to the dead letter queue`() {
    val report = insertReport(offenderNo = REMOVED)

    publishMergeEvent(retained = null, removed = REMOVED)

    awaitOneMessageOnDlq()
    verify(prisonerMergeService, never()).merge(any(), any())
    assertThat(offenderNoOf(report)).isEqualTo(REMOVED)
  }

  @Test
  fun `sends a message that is not JSON to the dead letter queue`() {
    prisonerEventQueue.sqsClient.sendMessage(
      SendMessageRequest.builder().queueUrl(prisonerEventQueue.queueUrl).messageBody("not json").build(),
    ).get()

    awaitOneMessageOnDlq()
    verify(prisonerMergeService, never()).merge(any(), any())
  }

  private fun awaitOneMessageOnDlq() {
    await().atMost(Duration.ofSeconds(20)).untilAsserted {
      assertThat(prisonerEventQueue.sqsDlqClient!!.countAllMessagesOnQueue(prisonerEventQueue.dlqUrl!!).get()).isEqualTo(1)
    }
  }

  private fun reportLogCount(): Int = jdbcTemplate.queryForObject("SELECT count(*) FROM report_log", Int::class.java)!!

  private fun insertReport(offenderNo: String, deleted: Boolean = false): Long = jdbcTemplate.queryForObject(
    """
    INSERT INTO report (form_response, user_id, booking_id, status, offender_no, reporter_name, incident_date, agency_id, deleted)
    VALUES ('{}'::jsonb, 'USER_1', 1234, 'SUBMITTED', ?, 'Reporter Name', now(), 'MDI', ${if (deleted) "now()" else "NULL"})
    RETURNING id
    """.trimIndent(),
    Long::class.java,
    offenderNo,
  )!!

  private fun offenderNoOf(reportId: Long): String = jdbcTemplate.queryForObject("SELECT offender_no FROM report WHERE id = ?", String::class.java, reportId)!!

  private fun assertQueuesEmpty() {
    assertThat(prisonerEventQueue.sqsClient.countAllMessagesOnQueue(prisonerEventQueue.queueUrl).get()).isZero()
    assertThat(prisonerEventQueue.sqsDlqClient!!.countAllMessagesOnQueue(prisonerEventQueue.dlqUrl!!).get()).isZero()
  }

  private fun publishMergeEvent(retained: String?, removed: String?) {
    domainEventsTopic.snsClient.publish(
      PublishRequest.builder()
        .topicArn(domainEventsTopic.arn)
        .message(domainEvent(MERGED, retained, removed))
        .messageAttributes(mapOf("eventType" to MessageAttributeValue.builder().dataType("String").stringValue(MERGED).build()))
        .build(),
    ).get()
  }

  private fun sendToQueue(eventType: String, retained: String, removed: String) {
    val envelope = objectMapper.writeValueAsString(
      mapOf(
        "Type" to "Notification",
        "Message" to domainEvent(eventType, retained, removed),
        "MessageAttributes" to mapOf("eventType" to mapOf("Type" to "String", "Value" to eventType)),
      ),
    )
    prisonerEventQueue.sqsClient.sendMessage(
      SendMessageRequest.builder().queueUrl(prisonerEventQueue.queueUrl).messageBody(envelope).build(),
    ).get()
  }

  private fun domainEvent(eventType: String, retained: String?, removed: String?): String = objectMapper.writeValueAsString(
    mapOf(
      "version" to 1,
      "eventType" to eventType,
      "description" to "A prisoner has been merged",
      "occurredAt" to "2026-12-14T10:22:58Z",
      "additionalInformation" to mapOf("nomsNumber" to retained, "removedNomsNumber" to removed, "reason" to "MERGE")
        .filterValues { it != null },
    ),
  )

  private companion object {
    const val MERGED = "prison-offender-events.prisoner.merged"
    const val RETAINED = "A1234AA"
    const val REMOVED = "B5678BB"
    const val OTHER = "C9012CC"
    val objectMapper = com.fasterxml.jackson.module.kotlin.jacksonObjectMapper()
  }
}
