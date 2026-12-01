# Design

## Context

- LiveKit's telemetry service sends every analytics event from one ordered jobs queue
  (`pkg/telemetry/telemetryservice.go` `enqueue`), one event per `Send`, to `OpenViduEventsIngestClient.Send`, which
  pushes it into the writer's event ring (`writer.enqueueEvents`). Statistics come from the per-participant stats
  workers through `OpenViduStatsIngestClient.Send` into the stats ring. A stats worker only gets data after the
  `PARTICIPANT_JOINED` job of its participant has run, so the join of a participant always reaches the writer before
  any of its statistics; `ROOM_CREATED` is sent before any participant event of the room.
- Every batch (`processor.apply` in `batch.go`) projects the drained events first, in order, then the stats flushes. The
  live writer and the legacy migration (`migration.go`) each own one `processor`; the integration test environment
  (`writer_integration_test.go` `newEnv`/`apply`) drives a `processor` directly.
- What each event carries: participant events (`JOINED`, `ACTIVE`, `RESUMED`, `LEFT`, `CONNECTION_ABORTED`) carry the
  full `ParticipantInfo` (kind, permission, attributes) and the full room; track and subscription events carry the
  participant sid, the minimal room `{sid, name}`, the track and, for `TRACK_SUBSCRIBED`, the publisher; egress and
  ingress events carry `egress.room_id` / `ingress.state.room_id`; an `AnalyticsStat` carries `room_id`,
  `participant_id` and `track_id`. `ROOM_CREATED` carries the room with its metadata, which LiveKit fills from the
  token's `roomConfig` when that join creates the room (`pkg/service/roomallocator.go` `CreateRoom`).
- A LiveKit room and its participants live on one node, and each node writes only the events it emits, so a per-node
  memory sees every event of an internal participant or room.
- The reconciler starts from the documents the writer wrote (open rooms, open sessions, open egress and ingress
  sessions) and the aggregator samples and counts from them too; neither reads LiveKit events. Nothing written means
  nothing for either to close or count.

## Goals / Non-Goals

**Goals:** the two requirements of the delta spec, with the smallest code in `openvidu/analytics/`, no change to
upstream LiveKit files, and no write left half done for a left-out entity.

**Non-Goals:** removing internal services stored by earlier versions; a metric or log line per left-out entry; marks
that appear after a participant joined or a room was created.

## Decisions

### 1. One filter at the start of `processor.apply`

A new `internal.go` in `openvidu/analytics/` holds a per-processor filter with three bounded LRU sets
(`github.com/hashicorp/golang-lru/v2`, already used by `cache.go`): internal room sids, internal participant sids and
the track sids those participants publish. As the first step of `processor.apply`, before `prefetch`, each event
entry not yet projected goes through the filter in batch order, then each stats flush not yet projected has its
left-out samples removed:

- `ROOM_CREATED` whose `room.metadata` decodes (`encoding/json`) to an object whose `openvidu.internal` is a non-empty
  string: remember `room.sid` and leave the event out.
- A participant event whose `participant` is `AGENT`, `permission.hidden` and has a non-empty `openvidu.internal`
  attribute: remember its sid and leave it out. Every participant event is checked on its own, so a missed join still
  leaves out the later events of the session.
- `TRACK_PUBLISHED` whose participant is remembered, and `TRACK_SUBSCRIBED` whose `publisher` is remembered: remember
  the track sid. No other event remembers a track: on subscription events the participant is the subscriber, so
  remembering the track there would leave out a standard participant's track whenever the internal participant
  subscribes to it.
- Any event whose room sid (`room_id`, `room.sid`, `egress.room_id`, `ingress.state.room_id`), participant sid
  (`participant_id`, `participant.sid`), publisher sid or track sid (`track_id`, `track.sid`) is remembered is left
  out; so is any `AnalyticsStat` whose `room_id`, `participant_id` or `track_id` is remembered.

A left-out event entry carries one `internal` flag that `done()` honours, so that a transient error neither requeues
nor counts it as dropped; it is never projected, never learned by the reference cache and never queried by `prefetch`
or `reconciled`. A stats flush keeps its other samples. Set sizes: 10,000 rooms, 10,000 participants, 20,000 tracks,
bounding memory at about 1 MB per node.

Alternatives rejected:

- Filtering in `writer.enqueueEvents`/`enqueueStats`: left-out events would never take queue space, but `Send` runs on
  several goroutines (events and every stats worker), the filter would need its own locking, and the integration tests
  and the migration, which drive the processor directly, would bypass it.
- Filtering inside `projection.Event`/`projection.Stats`: they are pure functions of the event and the references
  (spec "Pure projection into write models"); remembering sids there breaks that, and an empty `EventResult` would
  still be counted as unsupported or projected.
- Upstream LiveKit (`pkg/telemetry`): would need `OPENVIDU BLOCK` edits in several functions and would also hide the
  service from webhooks; not needed.

### 2. The migration applies the same filter

The migration replays legacy events through its own `processor`, so it applies the rule too. Legacy data comes from
versions without Meet's internal participant, so nothing changes in practice; the rule stays the same everywhere the
writer writes.

### 3. No reconciler or aggregator change

Both read only what the writer wrote. An internal participant in a normal room is in LiveKit's live listing but never
a candidate, because the reconciler only checks sessions open in the database; AGENT sessions never keep a room open
(`server-reconciler` "Room candidate detection"), so leaving one out changes no room closure.

### 4. No contract, API or configuration change

No field, collection, index, option or metric is added. `store_metadata` keeps deciding what is stored; reading the
room metadata to decide is not storing it.

### 5. Documentation

`README-openvidu.md` "What is written" gets one sentence on internal services; `CHANGELOG-openvidu.md` gets the
`[Unreleased]` → `Changed` line of the proposal; the dashboard `CHANGELOG.md` gets a new `3.11.0 (unreleased)` release
with the `Improved` line of the proposal (its `3.10.0` heading still reads "unreleased" although `v3.10.0` is tagged;
this change does not touch it).

## Test strategy

| Scenario | Test | Level |
| -------- | ---- | ----- |
| Internal participant left out | `openvidu/analytics/writer_integration_test.go`, subtest of that title | integration (MongoDB) |
| Track of an internal participant left out | same file, subtest of that title | integration |
| Participants that are not internal services kept | same file, subtest of that title | integration |
| Internal room left out | same file, subtest of that title; the hosted-room part also in `writer_test.go`, whose fake store records `HostedRooms` from each heartbeat (`applyBatch` reads and resets the count): it stays 0 | integration and unit |
| Rooms without the internal mark kept | same file, subtest of that title | integration |

The unit tests of `internal.go` (`internal_test.go`) cover the decision table (each condition missing, empty value,
non-string value, invalid JSON, track and stats by remembered sid) and that a left-out entry is done after a transient
error, without scenario titles.

## Risks / Trade-offs

- [A memory evicted or lost] → LRU bounds far above the internal rooms and participants a node hosts at once; a node
  restart ends its rooms, so nothing of them arrives afterwards.
- [The `ROOM_CREATED` of an internal room dropped by a full queue] → its participants are still left out by the
  participant rule when they are internal; other events of that room would be written. Accepted: a full queue already
  loses data.
- [An egress or ingress of an internal room handled by another node] → that node does not know the room and writes it.
  Accepted: an internal room is empty and closes within a second; no such egress or ingress exists today.
- [A participant whose mark appears after its join] → its earlier events are written and its later ones left out.
  Accepted: kind and hidden come from the token, and an internal service sets its attribute in the token.

## Migration Plan

None: no stored data or configuration changes. Rollback is reverting the commit; internal services are written again
from then on.
