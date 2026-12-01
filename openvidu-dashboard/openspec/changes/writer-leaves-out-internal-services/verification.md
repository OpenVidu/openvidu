# Verification: writer-leaves-out-internal-services

- Date: 2026-12-01
- Mode: full (lite track, the only verification)
- Verified commits: dashboard workspace `a4f6d8de091f913e7dde1624f22861148ba92c86` (branch
  `feat/dashboard-internal-participants`, change folder untracked); writer `15db4ac8` (openvidu-livekit, branch
  `feat/analytics-internal-participants`, over `origin/openvidu/main`)
- Guard: the verifier ran without its guard hook, as briefed by the orchestrator; it wrote only this file.

## Summary

| Dimension    | Status |
| ------------ | ------ |
| Completeness | 13/15 tasks; the 2 open ones are `(orchestrator)` groups 4 and 5, pending after verification. 2 ADDED requirements, both implemented |
| Correctness  | 2/2 requirements covered; 5/5 scenarios with a passing test that asserts their THEN |
| Coherence    | Design followed (decisions 1 to 5); no upstream LiveKit file changed |

## Commands run

| Command | Result |
| ------- | ------ |
| `./dashboard.sh scenarios writer-leaves-out-internal-services <writer checkout>` | exit 0, 5 scenarios, 0 without a test |
| `./dashboard.sh check` | exit 0 (lint, format, typecheck, spec validation, unit tests) |
| `npx openspec validate writer-leaves-out-internal-services --strict` | valid |
| `go test -race -count=1 ./openvidu/analytics/...` (golang:1.27.3) | exit 0, all packages ok |
| `go test -race -count=1 -tags integration -run 'TestWriter\|TestInternal' -v ./openvidu/analytics/` (Docker, Testcontainers MongoDB) | exit 0; the five scenario subtests, `Internal room left out: no hosted room` and the `TestInternal*` unit tests pass |
| `golangci-lint@v2.14.0 run --build-tags integration ./openvidu/...` | exit 0, 0 issues |
| `git diff --name-only origin/openvidu/main HEAD` (writer) | no file under `pkg/` or `cmd/` |

Not run here: `e2e`, `test-integration` and `test-live` of the dashboard (the change touches no dashboard frontend,
backend or data generator); the writer's whole `go test -race ./...` and the upstream `./test` package (no analytics
code; left to the writer pull request's CI, task 4.1). The claim of task 1.5 that three subtests fail against the code
before 1.2 was not re-checked.

## Requirements and scenarios

- **Internal participants left out**: `openvidu/analytics/internal.go:86-89` (`isInternalParticipant`: AGENT, hidden,
  non-empty attribute), remembered sids at `internal.go:51-76` (participant, its published tracks, `publisher` of
  subscriptions, stats by `participant_id`/`track_id`), applied first in `processor.apply` (`batch.go:137`,
  `leaveOutInternal` `batch.go:171-189`), left-out entries done through `eventEntry.internal` (`batch.go:85`).
  - Internal participant left out: `writer_integration_test.go:466` asserts no document of any collection,
    `track_stats` included, names `PA_m`; room `byKind` STANDARD only, no `features.agent`, bytes `{up: 1000}` in the
    room and the global rollups, no rollup with `participants.byKind.AGENT`.
  - Track of an internal participant left out: `writer_integration_test.go:502` asserts nothing names `TR_m`,
    `peakPublishers` 1 and topology `single_participant`.
  - Participants that are not internal services kept: `writer_integration_test.go:527` asserts the four documents and
    raw events, `byKind` `{STANDARD: 1, AGENT: 3}`, `features.agent: true`.
- **Internal rooms left out**: `isInternalRoom` (`internal.go:92-99`) on `ROOM_CREATED` only, room sid matched on
  `room_id`, `room.sid`, `egress.room_id`, `ingress.state.room_id` and stats `room_id`; metadata read, never stored.
  - Internal room left out: `writer_integration_test.go:555` (nothing names `RM_i` or `PA_c`, no rollup document,
    `takeHostedRooms` 0) and `writer_test.go:360` (heartbeat `HostedRooms` 0, no event, no increment; a normal room
    then counts 1).
  - Rooms without the internal mark kept: `writer_integration_test.go:579` (five room documents and raw events, global
    rollups `rooms.created: 5`).

Every processor (`writer.go:73`, `migration.go:171`, and the test constructors) gets `newInternalFilter()`, so the
migration applies the same rule (design decision 2). The reconciler and aggregator are untouched (decision 3); no
contract, API or configuration change (decision 4). README sentence (`README-openvidu.md:93`) and both CHANGELOG lines
(`CHANGELOG-openvidu.md:30`; dashboard `CHANGELOG.md` `3.11.0 (unreleased)` → `Improved`, commit a4f6d8de0) match the
proposal (decision 5).

## Issues

### CRITICAL

None.

### WARNING

None.

### SUGGESTION

1. `openvidu-dashboard/pnpm-lock.yaml:9` (uncommitted, also present before this verification ran): adds
   `@pnpm/exe@12.11.2` to `packageManagerDependencies`, a side effect of the local install that is not part of this
   change. Recommendation: leave it out of the commit of task 5.1 (stage the change folder by explicit path) or restore
   it with `git checkout -- pnpm-lock.yaml`.

## Definition of Done (AGENTS.md)

| Item | Status |
| ---- | ------ |
| All tasks checked; `scenarios` finds a passing test for every delta scenario | Met for the implementer groups; 4.1 and 5.1 are `(orchestrator)` and pending. Scenario tests found and passing |
| `./dashboard.sh check` passes locally and the CI run of the push is green | Local check met; CI pending (task 5.1) |
| Backend / data generator / UI / data contract / image items | Not applicable (no dashboard code, contract, image or dependency change); the writer's CI is task 4.1 |
| Latest verification reports have no CRITICAL; refactor review applied or recorded | Met (this report; task 3.1 done) |
| `CHANGELOG.md`, `README.md` and `AGENTS.md` reflect the change | Met (dashboard CHANGELOG line; the writer README and CHANGELOG; no command, path or convention changed, so no AGENTS.md line) |
| Change archived | Pending (after the writer pull request merges) |

## Final assessment

No critical issues or warnings. 1 suggestion to consider. Ready for the orchestrator's publish steps (groups 4 and 5)
and, once the writer pull request is merged and CI is green, for archive. Not verified here: the dashboard CI and the
writer pull request CI (orchestrator tasks), and the whole-repository writer suite.
