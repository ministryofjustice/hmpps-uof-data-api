package uk.gov.justice.digital.hmpps.hmppsuofdataapi.service

import org.slf4j.LoggerFactory
import org.springframework.jdbc.core.namedparam.NamedParameterJdbcTemplate
import org.springframework.stereotype.Service
import org.springframework.transaction.annotation.Transactional
import uk.gov.justice.digital.hmpps.hmppsuofdataapi.SYSTEM_USERNAME

/**
 * Moves reports from a prison number that NOMIS has removed in a merge to the one it kept.
 *
 * The Use of Force schema is owned by the use-of-force UI (knex migrations), so this writes with plain SQL
 * rather than JPA entities. Each report changed gets a report_log entry, as the UI does for its own changes.
 */
@Service
class PrisonerMergeService(
  private val jdbcTemplate: NamedParameterJdbcTemplate,
) {

  @Transactional
  fun merge(removedPrisonerNumber: String, retainedPrisonerNumber: String): Int {
    if (removedPrisonerNumber == retainedPrisonerNumber) {
      log.warn("Ignoring merge where the removed and retained prison numbers are the same: {}", retainedPrisonerNumber)
      return 0
    }

    val reportsMoved = jdbcTemplate.update(
      """
      WITH moved AS (
        UPDATE report
           SET offender_no = :retained
             , updated_date = now()
         WHERE offender_no = :removed
        RETURNING id
      )
      INSERT INTO report_log (username, report_id, action, details, timestamp)
      SELECT :username
           , id
           , 'REPORT_MODIFIED'
           , jsonb_build_object(
               'reason', 'PRISONER_MERGED',
               'offenderNoBefore', CAST(:removed AS text),
               'offenderNoAfter', CAST(:retained AS text)
             )
           , now()
        FROM moved
      """.trimIndent(),
      mapOf(
        "removed" to removedPrisonerNumber,
        "retained" to retainedPrisonerNumber,
        "username" to SYSTEM_USERNAME,
      ),
    )

    log.info(
      "Prisoner merge {} -> {}: {} report(s) moved",
      removedPrisonerNumber,
      retainedPrisonerNumber,
      reportsMoved,
    )
    return reportsMoved
  }

  private companion object {
    private val log = LoggerFactory.getLogger(PrisonerMergeService::class.java)
  }
}
