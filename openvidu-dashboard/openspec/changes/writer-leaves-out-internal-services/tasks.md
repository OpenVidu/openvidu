# Tasks

Checkouts: the **writer checkout** is
`/tmp/claude-1000/-home-csantosm-CODEURJC-openvidu-meet/f4c76f19-1fc2-40f0-b402-85e071b1ed76/scratchpad/wt/openvidu-livekit`
(branch `feat/analytics-internal-participants`); the **dashboard workspace** is
`/tmp/claude-1000/-home-csantosm-CODEURJC-openvidu-meet/f4c76f19-1fc2-40f0-b402-85e071b1ed76/scratchpad/wt/openvidu/openvidu-dashboard`
(branch `feat/dashboard-internal-participants`). All code is in the writer checkout. Go is not installed on the host:
run Go with the version of the writer's `Dockerfile` (`.github/scripts/go-version.sh Dockerfile`), for example in the
`golang` image of that version with the checkout mounted and the Docker socket shared for the integration tests. Each
scenario test is a `t.Run` subtest whose title is the scenario name, alone or followed by `: <detail>`, which is how
`./dashboard.sh scenarios` finds it. Lint is the golangci-lint of `buildtest.yaml`:
`go run github.com/golangci/golangci-lint/v2/cmd/golangci-lint@v2.14.0 run --build-tags integration ./openvidu/...`.
No file under `pkg/` or `cmd/` changes. Decisions are those of `design.md`.

## 1. Writer: internal services filter (implementer)

- [x] 1.1 Add `openvidu/analytics/internal.go` with the per-processor filter of design decision 1 (three LRU sets of
      room, participant and track sids, bounded at 10,000 / 10,000 / 20,000) and the two checks: internal participant
      (`AGENT`, `permission.hidden`, non-empty `openvidu.internal` attribute) and internal room (`ROOM_CREATED` metadata
      that decodes to a JSON object whose `openvidu.internal` is a non-empty string). Verify: `go build ./openvidu/...`
      and lint pass.
- [x] 1.2 In `openvidu/analytics/batch.go`, give `processor` the filter and apply it as the first step of `apply`:
      event entries not yet projected, in batch order, then the samples of stats flushes not yet projected. Mark a
      left-out event entry done on every step so that a retry neither requeues it nor counts it as dropped; it is not
      projected, learned by the cache, prefetched nor looked up in `reconciled`. Create the filter in `newWriter`
      (`writer.go`), in the migration's processor (`migration.go`) and in `newEnv` of `writer_integration_test.go`.
      Verify: `go test -race ./openvidu/analytics/...` passes.
- [x] 1.3 Add `openvidu/analytics/internal_test.go` (unit, no scenario titles): each of the three participant
      conditions missing, an empty attribute value, room metadata that is empty, invalid JSON, an array, a non-string or
      empty `openvidu.internal`; track, subscription (by `publisher`), egress, ingress and stats entries left out by a
      remembered sid; a left-out entry done after a transient error of the fake store. Verify:
      `go test -race ./openvidu/analytics/` passes.
- [x] 1.4 In `openvidu/analytics/writer_test.go`, add `Internal room left out: no hosted room` with the fake store: a
      batch with the `ROOM_CREATED` of an internal room leaves `takeHostedRooms` at 0 and writes no event. Covers:
      Internal room left out. Verify: `go test -race ./openvidu/analytics/` passes.
- [x] 1.5 In `openvidu/analytics/writer_integration_test.go`, add the subtests `Internal participant left out`,
      `Track of an internal participant left out`, `Participants that are not internal services kept`,
      `Internal room left out` and `Rooms without the internal mark kept`, each asserting the THEN of its scenario on
      the documents, raw events, `track_stats` and the 5-minute, hourly and daily rollups (with `apply` carrying the
      statistics flushes the scenario names). Covers: the five scenarios of the delta spec. Verify:
      `go test -race -tags integration -run 'TestWriter' ./openvidu/analytics/` passes (Docker), and the first, second
      and fourth subtests fail against the code before 1.2.
- [x] 1.6 Run the whole writer suite as `buildtest.yaml` does. Verify: `go test -race ./...` and
      `go test -race -tags integration ./openvidu/analytics/...` pass (Docker), and lint passes.
      Done (commit 15db4ac8): every `openvidu/...` suite passed (unit with `-race`, integration with Testcontainers,
      lint) and so did the rest of the repository, `pkg/service` with the Docker socket; the upstream end-to-end
      package `./test` needs Redis on 6379 and ports held by the shared local deployment, holds no analytics code and
      is left to the pull request's CI.

## 2. Documentation and changelogs (implementer)

- [x] 2.1 In `README-openvidu.md` of the writer checkout, "What is written", add one sentence: a hidden `AGENT`
      participant with a non-empty `openvidu.internal` attribute, and a room created with a non-empty
      `openvidu.internal` string in its JSON metadata, are internal services of OpenVidu products and nothing about
      them is written (read even with `store_metadata: false`, never stored). Verify: the sentence is there and the
      table and links of the file are unchanged.
- [x] 2.2 In `CHANGELOG-openvidu.md` of the writer checkout, `[Unreleased]` → `### Changed`, add the line of the
      proposal ("Internal services of OpenVidu products are left out of analytics"). Verify: one new line, in that
      section.
- [x] 2.3 In `CHANGELOG.md` of the dashboard workspace, add a `## 3.11.0 (unreleased)` release above `3.10.0` with an
      `### Improved` section holding the line of the proposal. Verify: `./dashboard.sh check` passes (format check
      included).

## 3. Refactor review (implementer)

- [x] 3.1 Review the diff of the writer checkout for a needed refactor; apply a small one here, record a larger one as
      a proposed change. Confirm that no `AGENTS.md` needs a line. Verify: in the dashboard workspace,
      `./dashboard.sh check` passes and `./dashboard.sh scenarios writer-leaves-out-internal-services <writer checkout>`
      finds a test for every scenario.

## 4. Writer pull request (orchestrator)

After the full verification.

- [ ] 4.1 Commit the writer changes on `feat/analytics-internal-participants`, push the branch and open a pull request
      to `openvidu/main` of `OpenVidu/openvidu-livekit` (never push to `openvidu/main`). Verify: the `Test` workflow
      run of the pull request (`buildtest.yaml`, analytics integration tests included) is green.

## 5. Dashboard publish (orchestrator)

- [ ] 5.1 Commit the change folder and the `CHANGELOG.md` line on `feat/dashboard-internal-participants`, push it and
      open its pull request to `OpenVidu/openvidu`, linking the writer pull request. Verify: the
      `openvidu-dashboard-ci.yml` run is green, `contract` job included.

## Workflow follow-up

- Archive once the Definition of Done holds and the writer pull request is merged; the archive syncs
  `server-analytics-writer`.
- openvidu-pro-livekit takes the code with its next merge of `openvidu/main`.
