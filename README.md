# HMPPS Use of Force data API
[![repo standards badge](https://img.shields.io/badge/dynamic/json?color=blue&style=flat&logo=github&label=MoJ%20Compliant&query=%24.result&url=https%3A%2F%2Foperations-engineering-reports.cloud-platform.service.justice.gov.uk%2Fapi%2Fv1%2Fcompliant_public_repositories%2Fhmpps-uof-data-api)](https://operations-engineering-reports.cloud-platform.service.justice.gov.uk/public-github-repositories.html#hmpps-uof-data-api "Link to report")
[![Docker Repository on GHCR](https://quay.io/repository/hmpps/hmpps-uof-data-api/status "Docker Repository on GHCR")](https://ghcr.io/ministryofjustice/hmpps-uof-data-api)
[![API docs](https://img.shields.io/badge/API_docs_-view-85EA2D.svg?logo=swagger)](https://hmpps-uof-data-api-dev.hmpps.service.justice.gov.uk/webjars/swagger-ui/index.html?configUrl=/v3/api-docs)

This service exists to expose Use of Force data in a read-only manner.
Any data input/modification is done via the [Use of Force](https://github.com/ministryofjustice/use-of-force) service.

## Support

The Manage Safety team owns this service. Ask questions in the `#manage-safety` Slack channel; developers
use `#manage-safety-dev`. Raise tickets in the `IR` Jira project.

#### How to sync the project with HMPPS-template-kotlin
Find out missing commits https://github.com/ministryofjustice/hmpps-template-kotlin/commits/main/ following `sync commit` above.
Cherry Pick the changes by calling `git cherry-pick <<commit_id>>..<<commit_id>>` if you want to Cherry pick only one commit call `git cherry-pick <<commit_id>>`
## Prisoner merge events

When NOMIS merges two prisoner records, the service receives `prison-offender-events.prisoner.merged` from the
HMPPS domain events topic on its own queue (`prisonerevent`, created in cloud-platform-environments). Every report
for the removed prison number (`additionalInformation.removedNomsNumber`) is moved to the retained one
(`additionalInformation.nomsNumber`), and each change is written to `report_log` as `REPORT_MODIFIED` with
`details.reason` set to `PRISONER_MERGED`. A message that cannot be processed goes to the dead letter queue.

Locally, `docker compose up localstack use-of-force-db` provides the queue and the database for the `local` profile.
The tests start LocalStack themselves unless something is already listening on port 4566.
