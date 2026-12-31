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
import org.springframework.transaction.support.TransactionTemplate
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
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

class PrisonerMergeListenerIntTest : IntegrationTestBaseWithPostgres() {

  @Autowired
  private lateinit var hmppsQueueService: HmppsQueueService

  @Autowired
  private lateinit var jdbcTemplate: JdbcTemplate

  @Autowired
  private lateinit var transactionTemplate: TransactionTemplate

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
  fun `closes a user's older report in progress so that they have one for the retained prison number`() {
    val olderDraft = insertReport(offenderNo = RETAINED, status = "IN_PROGRESS")
    val newerDraft = insertReport(offenderNo = REMOVED, status = "IN_PROGRESS")
    val otherUsersDraft = insertReport(offenderNo = REMOVED, status = "IN_PROGRESS", userId = "USER_2")

    publishMergeEvent(retained = RETAINED, removed = REMOVED)

    await().atMost(Duration.ofSeconds(10)).untilAsserted {
      assertThat(offenderNoOf(newerDraft)).isEqualTo(RETAINED)
      assertQueuesEmpty()
    }
    assertThat(isDeleted(olderDraft)).isTrue()
    assertThat(isDeleted(newerDraft)).isFalse()
    assertThat(isDeleted(otherUsersDraft)).isFalse()
    assertThat(offenderNoOf(otherUsersDraft)).isEqualTo(RETAINED)

    val closedLogs = jdbcTemplate.queryForList(
      "SELECT report_id, username, details->>'reason' AS reason FROM report_log WHERE action = 'REPORT_DELETED'",
    )
    assertThat(closedLogs).hasSize(1)
    assertThat((closedLogs[0]["report_id"] as Number).toLong()).isEqualTo(olderDraft)
    assertThat(closedLogs[0]["username"]).isEqualTo("UOF_DATA_API")
    assertThat(closedLogs[0]["reason"]).isEqualTo("OLDER_DRAFT_CLOSED")
  }

  @Test
  fun `closes a report in progress that a later report for either prison number hides`() {
    val draft = insertReport(offenderNo = REMOVED, status = "IN_PROGRESS")
    val laterReport = insertReport(offenderNo = RETAINED)

    publishMergeEvent(retained = RETAINED, removed = REMOVED)

    await().atMost(Duration.ofSeconds(10)).untilAsserted {
      assertThat(offenderNoOf(draft)).isEqualTo(RETAINED)
      assertQueuesEmpty()
    }
    assertThat(isDeleted(draft)).isTrue()
    assertThat(isDeleted(laterReport)).isFalse()

    // Closed before it is moved, so that the move cannot leave two reports in progress for the user and prisoner
    val actions = jdbcTemplate.queryForList("SELECT action FROM report_log WHERE report_id = ? ORDER BY id", String::class.java, draft)
    assertThat(actions).containsExactly("REPORT_DELETED", "REPORT_MODIFIED")
  }

  @Test
  fun `closes a report in progress that a later deleted report hides`() {
    val draft = insertReport(offenderNo = REMOVED, status = "IN_PROGRESS")
    val laterDeletedDraft = insertReport(offenderNo = RETAINED, status = "IN_PROGRESS", deleted = true)

    publishMergeEvent(retained = RETAINED, removed = REMOVED)

    await().atMost(Duration.ofSeconds(10)).untilAsserted {
      assertThat(offenderNoOf(draft)).isEqualTo(RETAINED)
      assertQueuesEmpty()
    }
    assertThat(isDeleted(draft)).isTrue()
    assertThat(deletedLogCount(draft)).isEqualTo(1)
    assertThat(deletedLogCount(laterDeletedDraft)).isZero()
  }

  @Test
  fun `leaves a report that is already deleted as it is`() {
    val deletedDraft = insertReport(offenderNo = REMOVED, status = "IN_PROGRESS", deleted = true)
    val deletedAt = deletedAt(deletedDraft)
    insertReport(offenderNo = RETAINED)

    publishMergeEvent(retained = RETAINED, removed = REMOVED)

    await().atMost(Duration.ofSeconds(10)).untilAsserted {
      assertThat(offenderNoOf(deletedDraft)).isEqualTo(RETAINED)
      assertQueuesEmpty()
    }
    assertThat(deletedAt(deletedDraft)).isEqualTo(deletedAt)
    assertThat(deletedLogCount(deletedDraft)).isZero()
  }

  @Test
  fun `does not close drafts for the retained prison number that the merge does not bring together`() {
    val draft = insertReport(offenderNo = RETAINED, status = "IN_PROGRESS")
    insertReport(offenderNo = RETAINED)

    publishMergeEvent(retained = RETAINED, removed = REMOVED)

    await().atMost(Duration.ofSeconds(10)).untilAsserted {
      verify(prisonerMergeService).merge(REMOVED, RETAINED)
      assertQueuesEmpty()
    }
    assertThat(isDeleted(draft)).isFalse()
    assertThat(reportLogCount()).isZero()
  }

  @Test
  fun `keeps a report in progress when nothing later exists for the user`() {
    val earlierReport = insertReport(offenderNo = RETAINED)
    val draft = insertReport(offenderNo = REMOVED, status = "IN_PROGRESS")

    publishMergeEvent(retained = RETAINED, removed = REMOVED)

    await().atMost(Duration.ofSeconds(10)).untilAsserted {
      assertThat(offenderNoOf(draft)).isEqualTo(RETAINED)
      assertQueuesEmpty()
    }
    assertThat(isDeleted(draft)).isFalse()
    assertThat(isDeleted(earlierReport)).isFalse()
    assertThat(jdbcTemplate.queryForObject("SELECT count(*) FROM report_log WHERE action = 'REPORT_DELETED'", Int::class.java)).isZero()
  }

  @Test
  fun `closes the older draft when a new one is being started as the merge runs`() {
    val olderDraft = insertReport(offenderNo = REMOVED, status = "IN_PROGRESS")

    val (newDraft, merge) = transactionTemplate.execute {
      val newDraft = insertReport(offenderNo = RETAINED, status = "IN_PROGRESS")
      newDraft to startMergeAndWaitUntilBlocked()
    }!!
    merge.get(10, TimeUnit.SECONDS)

    assertThat(isDeleted(olderDraft)).isTrue()
    assertThat(isDeleted(newDraft)).isFalse()
    assertThat(offenderNoOf(olderDraft)).isEqualTo(RETAINED)
  }

  @Test
  fun `waits for a report that has been selected for update to be changed`() {
    val report = insertReport(offenderNo = REMOVED)

    val merge = transactionTemplate.execute {
      jdbcTemplate.queryForObject("SELECT status FROM report WHERE id = ? FOR UPDATE", String::class.java, report)
      startMergeAndWaitUntilBlocked().also {
        jdbcTemplate.update("UPDATE report SET status = 'COMPLETE' WHERE id = ?", report)
      }
    }!!
    merge.get(10, TimeUnit.SECONDS)

    assertThat(offenderNoOf(report)).isEqualTo(RETAINED)
    assertThat(jdbcTemplate.queryForObject("SELECT status FROM report WHERE id = ?", String::class.java, report)).isEqualTo("COMPLETE")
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

  private fun startMergeAndWaitUntilBlocked(): CompletableFuture<Int> {
    val merge = CompletableFuture.supplyAsync { prisonerMergeService.merge(REMOVED, RETAINED) }
    await().atMost(Duration.ofSeconds(5)).untilAsserted {
      val waiting = jdbcTemplate.queryForObject(
        "SELECT count(*) FROM pg_locks WHERE relation = 'report'::regclass AND NOT granted",
        Int::class.java,
      )
      assertThat(waiting).isEqualTo(1)
    }
    return merge
  }

  private fun awaitOneMessageOnDlq() {
    await().atMost(Duration.ofSeconds(20)).untilAsserted {
      assertThat(prisonerEventQueue.sqsDlqClient!!.countAllMessagesOnQueue(prisonerEventQueue.dlqUrl!!).get()).isEqualTo(1)
    }
  }

  private fun reportLogCount(): Int = jdbcTemplate.queryForObject("SELECT count(*) FROM report_log", Int::class.java)!!

  private fun insertReport(
    offenderNo: String,
    deleted: Boolean = false,
    status: String = "SUBMITTED",
    userId: String = "USER_1",
  ): Long = jdbcTemplate.queryForObject(
    """
    INSERT INTO report (form_response, user_id, booking_id, status, offender_no, reporter_name, incident_date, agency_id, deleted)
    VALUES ('{}'::jsonb, ?, 1234, ?, ?, 'Reporter Name', now(), 'MDI', ${if (deleted) "now()" else "NULL"})
    RETURNING id
    """.trimIndent(),
    Long::class.java,
    userId,
    status,
    offenderNo,
  )!!

  private fun deletedAt(reportId: Long): Any? = jdbcTemplate.queryForObject("SELECT deleted FROM report WHERE id = ?", Any::class.java, reportId)

  private fun deletedLogCount(reportId: Long): Int = jdbcTemplate.queryForObject(
    "SELECT count(*) FROM report_log WHERE report_id = ? AND action = 'REPORT_DELETED'",
    Int::class.java,
    reportId,
  )!!

  private fun isDeleted(reportId: Long): Boolean = jdbcTemplate.queryForObject("SELECT deleted IS NOT NULL FROM report WHERE id = ?", Boolean::class.java, reportId)!!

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
