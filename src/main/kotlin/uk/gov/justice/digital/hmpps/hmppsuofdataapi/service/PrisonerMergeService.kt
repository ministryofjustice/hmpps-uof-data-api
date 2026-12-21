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
 *
 * A user carries on with their latest report for a prisoner, so after a merge each user can have only one report in
 * progress for the retained prison number. Before the move, any report in progress that would not be the user's
 * latest is closed: marked as deleted and logged, as the UI does when it closes an older draft.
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

    val params = mapOf(
      "removed" to removedPrisonerNumber,
      "retained" to retainedPrisonerNumber,
      "username" to SYSTEM_USERNAME,
    )

    // Deleted reports count when finding the latest, as they do in the UI. Only a draft that the merge brings together
    // with a later report is closed: one of the two is on the removed prison number.
    val draftsClosed = jdbcTemplate.update(
      """
      WITH closed AS (
        UPDATE report r
           SET deleted = now()
         WHERE r.offender_no IN (:removed, :retained)
           AND r.status = 'IN_PROGRESS'
           AND r.deleted IS NULL
           AND EXISTS (
                 SELECT 1
                   FROM report later
                  WHERE later.user_id = r.user_id
                    AND later.offender_no IN (:removed, :retained)
                    AND later.id > r.id
                    AND :removed IN (r.offender_no, later.offender_no)
               )
        RETURNING r.id
      )
      INSERT INTO report_log (username, report_id, action, details, timestamp)
      SELECT :username, id, 'REPORT_DELETED', jsonb_build_object('reason', 'OLDER_DRAFT_CLOSED'), now()
        FROM closed
      """.trimIndent(),
      params,
    )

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
      params,
    )

    log.info(
      "Prisoner merge {} -> {}: {} report(s) moved, {} older draft(s) closed",
      removedPrisonerNumber,
      retainedPrisonerNumber,
      reportsMoved,
      draftsClosed,
    )
    return reportsMoved
  }

  private companion object {
    private val log = LoggerFactory.getLogger(PrisonerMergeService::class.java)
  }
}
