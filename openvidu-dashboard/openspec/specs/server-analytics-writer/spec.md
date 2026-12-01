# server-analytics-writer Specification

## Purpose
How the OpenVidu server turns LiveKit analytics events and stats into the analytics model of the
`data-model` capability: codec, projections, stats modes, batching and idempotency, database
initialization, shutdown and observability of the write path.

## Requirements

### Requirement: Event codec
Edition: CE and PRO. Stored payloads SHALL use the protobuf field names (snake_case), enum values as their
names, 64-bit integers as typed numbers, `google.protobuf.Timestamp` values as dates, oneof fields as the
single member that is set and no entry for unset fields.

#### Scenario: Egress info encoded
- **GIVEN** an `EGRESS_ENDED` event whose `egress` has `status: EGRESS_COMPLETE`, `started_at` in nanoseconds and one `file_results` entry with `size` above 2^31
- **WHEN** its raw event is stored
- **THEN** `payload.egress.status` is the string `"EGRESS_COMPLETE"`, `payload.egress.started_at` and `payload.egress.file_results[0].size` are 64-bit integers, and `payload.egress.request` holds only the oneof member that was set

#### Scenario: Unset fields omitted
- **GIVEN** a `TRACK_SUBSCRIBE_REQUESTED` event whose `track` has only `sid`
- **WHEN** its raw event is stored
- **THEN** `payload.track` contains `sid` and no other key

### Requirement: Pure projection into write models
Edition: CE and PRO. Each event SHALL be projected into write models (collection, filter, update) by a pure function
of the event, the configuration and the references the batch resolves beforehand from its cache or with one query per
kind (identities, published tracks, entities the reconciler closed), with no database read of its own, and the write
models SHALL be idempotent and commutative so that replayed or reordered events converge on the same contract fields.

#### Scenario: Every emitted type is projected
- **GIVEN** the recorded fixture set containing every event type the server emits
- **WHEN** each fixture is projected
- **THEN** each produces write models only for the collections of its family, no projector returns an error, and a type outside the catalogue produces no write model and increments a counter

#### Scenario: Replayed batch converges
- **GIVEN** a batch of room, participant, track, egress and ingress events
- **WHEN** the batch is applied twice
- **THEN** every entity document is identical after the second application

#### Scenario: Reordered batch converges
- **GIVEN** the same batch applied in reverse order on an empty database
- **WHEN** both runs are compared
- **THEN** every contract field of every entity document is identical

#### Scenario: Status never regresses
- **GIVEN** a participant document with `status: "active"`
- **WHEN** a late `PARTICIPANT_JOINED` of the same session is processed
- **THEN** `status` stays `"active"` and `joinedAt` is set from the event

### Requirement: Lifted keys and room resolution
Edition: CE and PRO. Every document SHALL carry lifted references resolved from the event: `ROOM_CREATED`
from `room.sid`, egress events from `egress.room_id` and `egress.room_name`, ingress events from
`ingress.state.room_id`, which the server fills from the active room of `ingress.room_name` when the ingress reports
none, and `ingress.room_name`, track events from the minimal `room {sid, name}`; a missing room leaves the reference
absent.

#### Scenario: ROOM_CREATED without room_id
- **GIVEN** a `ROOM_CREATED` event with empty `room_id`, `room.sid = "RM_x"` and `room.creation_time_ms`
- **WHEN** it is projected
- **THEN** the `rooms` document has `_id: "RM_x"` and `createdAt` from `creation_time_ms`, and the raw event has `roomSid: "RM_x"`

#### Scenario: Egress before any room event
- **GIVEN** an `EGRESS_STARTED` with `egress.room_id` and `egress.room_name` and no prior room event
- **WHEN** it is projected
- **THEN** the `egresses` document and the raw event carry `roomSid` and `roomName`, and the `rooms` document is upserted with `features.egress: true` and its egress counter

#### Scenario: Web egress without room
- **GIVEN** a web egress with empty `room_id`
- **WHEN** it is projected
- **THEN** `roomSid` is absent from the egress document and the raw event, and no `rooms` write model is produced

#### Scenario: Ingress session key
- **GIVEN** an `INGRESS_STARTED` with `ingress.state.resource_id`
- **WHEN** it is projected
- **THEN** the `ingress_sessions` document has `_id` equal to `resource_id`, `ingressId` and `roomSid` from `state.room_id`, and the raw event has `ingressSessionId`

#### Scenario: Ingress publishing before its state names the room
- **GIVEN** an ingress of room `qa-ingress`, active as `RM_x`, whose service sends the publishing state without
  `room_id`
- **WHEN** the server handles the state update and the writer projects its `INGRESS_STARTED`
- **THEN** the event carries `state.room_id: "RM_x"`, the `ingress_sessions` document has `roomSid: "RM_x"` while it
  publishes, and the room counts the session as active

#### Scenario: Ingress of a room that is not active
- **GIVEN** an ingress whose state has no `room_id` and whose room name has no active room
- **WHEN** the server handles the state update
- **THEN** the state keeps no `room_id` and the session document has no `roomSid` until an event names the room

#### Scenario: Subscriber identity resolved
- **GIVEN** a participant session `PA_1` already projected with identity `alice`
- **WHEN** a `TRACK_SUBSCRIBED` with `participant {sid: "PA_1"}` and `publisher {sid, identity}` is processed
- **THEN** the subscription has `subscriberIdentity: "alice"`, `publisherSid` and `publisherIdentity` from `publisher`

### Requirement: Unit normalization
Edition: CE and PRO. The writer SHALL store timestamps as UTC dates with millisecond precision, durations
as integer milliseconds and sizes as integer bytes, converting the protocol's seconds, milliseconds,
nanoseconds and microseconds; `rttMs` stays in milliseconds, `jitterMs` is derived from microseconds and
`score` is kept as the MOS value.

#### Scenario: Mixed units in one batch
- **GIVEN** a `PARTICIPANT_JOINED` with `joined_at` (s) and `joined_at_ms`, an `EGRESS_ENDED` with nanosecond timestamps and a stats sample with `jitter` 2500 µs
- **WHEN** they are projected
- **THEN** `joinedAt` has millisecond precision from `joined_at_ms`, `startedAt`, `endedAt` and `durationMs` of the egress are exact to the millisecond, and the stats document has `jitterMs: 2.5`

### Requirement: Secrets allow-list
Edition: CE and PRO. Projectors SHALL copy only fields named in an explicit allow-list into any document,
including raw payloads; every other field, present or future, SHALL be dropped. Egress stream, web, websocket and
custom base URLs SHALL be stored without userinfo, query string and fragment and with their last path segment replaced
by `***`; the ingress URL SHALL be stored without userinfo, query string and fragment.

#### Scenario: Fully populated messages
- **GIVEN** an `AnalyticsEvent` of every type with every string field set to a unique sentinel, including `room.turn_password`, egress storage credentials, webhook signing keys, egress tokens, `ingress.stream_key`, `ingress.url`, SIP credentials and `api_call` request bodies
- **WHEN** each is projected with `store_metadata` and IP storage enabled
- **THEN** the sentinels found in all write models are exactly those of the allow-list paths

#### Scenario: Stream URL redacted
- **GIVEN** an egress with stream URL `rtmps://user:pw@live.example.com/app/live_123?token=abc`
- **WHEN** it is projected
- **THEN** the stored output URL is `rtmps://live.example.com/app/***`

#### Scenario: Custom base URL redacted
- **GIVEN** a room composite egress, and a unified egress with a template source, both with custom base URL `https://layouts.example.com/app/index.html?token=abc`
- **WHEN** their `EGRESS_STARTED` events are stored
- **THEN** each raw payload holds `custom_base_url: "https://layouts.example.com/app/***"`

### Requirement: Personal data flags
Edition: CE and PRO. `anonymize_ip` SHALL remove the client IP addresses (`client_info.address` and
`client_meta.client_addr`) from every document, and `store_metadata` SHALL gate room metadata, participant metadata
and attributes and ingress participant metadata, the attributes of "Agent naming attributes" aside; IP addresses and
metadata are dropped by default, also from the documents of the legacy migration.

#### Scenario: Anonymized IP
- **GIVEN** the default configuration
- **WHEN** a `PARTICIPANT_JOINED` with `client_info.address` is projected
- **THEN** neither the participant document nor the raw payload contains the address

#### Scenario: IP addresses kept
- **GIVEN** `anonymize_ip: false`
- **WHEN** a `PARTICIPANT_JOINED` with `client_info.address` is projected
- **THEN** the participant document has `client.address` and the raw payload contains it

#### Scenario: Migrated legacy session
- **GIVEN** the default configuration and a legacy `PARTICIPANT_JOINED` with a client address
- **WHEN** the legacy migration replays it
- **THEN** the migrated participant document has no `client.address`

#### Scenario: Metadata enabled
- **GIVEN** `store_metadata: true`
- **WHEN** a room with metadata and a STANDARD participant with metadata and attributes are projected
- **THEN** `config.metadata`, `metadata` and `attributes` are stored, and they are absent with the default configuration

### Requirement: Stored raw event types
Edition: CE and PRO. A raw `events` document SHALL be inserted only for types in the configured stored
set, while every type is projected; the default set excludes `API_CALL`, `TRACK_PUBLISHED_UPDATE`,
`TRACK_MAX_SUBSCRIBED_VIDEO_QUALITY` and `TRACK_SUBSCRIBE_REQUESTED`; `API_CALL` is never stored raw;
`INGRESS_UPDATED` is stored only when `ingress.state.status` changed.

#### Scenario: API_CALL counted only
- **GIVEN** an `API_CALL` for `RoomService.CreateRoom` with a Twirp error
- **WHEN** it is processed
- **THEN** no raw event or entity document is written and the hourly rollups of both scopes increment `apiCalls.byMethod.RoomService_CreateRoom` and `apiErrors`

#### Scenario: Ingress updates without state change
- **GIVEN** three consecutive `INGRESS_UPDATED` events, the first two with `ENDPOINT_PUBLISHING` and the third with `ENDPOINT_BUFFERING`
- **WHEN** they are processed
- **THEN** the first and the third are stored as raw events and all three update the `ingress_sessions` document

#### Scenario: Configured stored set
- **GIVEN** `events.store_types` set to `[ROOM_CREATED, ROOM_ENDED, API_CALL]`
- **WHEN** a `ROOM_CREATED`, a `PARTICIPANT_JOINED` and an `API_CALL` are processed
- **THEN** only the `ROOM_CREATED` raw event exists and the participant document is written

### Requirement: API call events
Edition: CE and PRO. The server SHALL emit an `API_CALL` analytics event with its node id for every Twirp API
response of the room, egress, ingress, SIP and agent dispatch services, so that the rollups count API calls and
errors per method.

#### Scenario: API call counted
- **GIVEN** analytics enabled on a server with the media node label `n1`
- **WHEN** a client calls `RoomService.ListRooms` at 10:20 UTC
- **THEN** the hourly and daily documents of `global` and `node:n1` increment `apiCalls.total` and `apiCalls.byMethod.RoomService_ListRooms` by 1 and no raw event is stored

### Requirement: Stats detail modes
Edition: CE and PRO. In `participant` mode the writer SHALL merge, per flush, the media tracks of one
participant and direction into one `track_stats` document; in `track` mode it SHALL write one document
per track and direction. Both modes produce the same document shape.

#### Scenario: Participant mode merge rules
- **GIVEN** `stats_detail: participant` and one flush with camera and microphone upstream stats of the same participant
- **WHEN** it is stored
- **THEN** one upstream document exists with `bytes`, `packets`, `packetsLost`, `nacks`, `plis` and `firs` summed, `rttMs` and `jitterMs` at their maximum, `score` as the mean of the non-zero scores, `minScore` as the minimum, `medianScore` as the median of the track medians, `layers` summed per layer index and no `mimeType`

#### Scenario: Track mode
- **GIVEN** `stats_detail: track` and the same flush
- **WHEN** it is stored
- **THEN** two upstream documents exist, each with `meta.trackSid` and its own `mimeType`

### Requirement: Signal and data pseudo-tracks
Edition: CE and PRO. Stats whose track id starts with `TR_SG` or `TR_DT` SHALL NOT produce `track_stats`
documents; their bytes SHALL be added to the participant's `bytes` for their direction and `lastStatsAt`
SHALL be updated on the participant and on its room, without adding bytes or quality samples to the room.

#### Scenario: Signal-only participant
- **GIVEN** a participant whose flush contains only `TR_SG…` upstream and downstream stats
- **WHEN** it is stored
- **THEN** no `track_stats` document is written, the participant's `bytes.up` and `bytes.down` grow by the sample bytes, and the participant's and the room's `lastStatsAt` equal the flush time while the room's `bytes` and `quality` are unchanged

### Requirement: Stats deltas into entities and rollups
Edition: CE and PRO. Each stats batch SHALL add its byte totals and quality samples (score sum, sample count, minimum
score, poor and lost counts) to the participant, the room and, for the flush bucket, the `global` and media node scope
documents of `analytics_5min`, `analytics_hourly` and `analytics_daily`; it SHALL add every participant with stats to
the 5-minute `participants.connected` and set `lastStatsAt` on the participant and the room to the latest flush time.

#### Scenario: Bucket attribution
- **GIVEN** a flush stamped 10:04:59 UTC with 1 000 upstream bytes on a server with the label `mn-a`
- **WHEN** it is stored
- **THEN** `analytics_5min` `global:…T10:00:00Z`, `analytics_hourly` `global:…T10:00:00Z` and `analytics_daily` `global:…T00:00:00Z` grow `bytes.up` by 1 000, and so do the `node:mn-a` documents

#### Scenario: Quality bands
- **GIVEN** samples with scores 4.3, 1.5 and 1.0
- **WHEN** they are stored
- **THEN** the room and the rollups grow `quality.scoreSum` by 6.8, `scoreCount` by 3, `poor` by 2 and `lost` by 1, and `quality.minScore` is 1.0

#### Scenario: Active participants per five minutes
- **GIVEN** stats of three distinct participants flushed twice within the same 5-minute bucket
- **WHEN** they are stored
- **THEN** the `analytics_5min` document reports 3 active participants

### Requirement: Rollup counters from events
Edition: CE and PRO. Each projected event SHALL increment the hourly and daily counters of its UTC bucket
in both scopes, and its 5-minute lifecycle counters, once: an event stored raw counts only when its raw insert
succeeds, so an event already stored by a previous process never counts again; an event not stored raw counts when
it is projected; an in-process retry never reapplies a rollup step that succeeded. Map keys SHALL be enum names or a
fixed vocabulary, never user input.

#### Scenario: Batch retried after a transient error
- **GIVEN** a batch whose raw inserts succeeded and whose rollup step failed with a network error
- **WHEN** the batch is retried
- **THEN** raw inserts are skipped as duplicates, the rollup step is applied once and the counters equal the event counts

#### Scenario: Replayed events from another process
- **GIVEN** events already stored by a previous process
- **WHEN** they are processed again
- **THEN** the rollup counters are unchanged

#### Scenario: Vocabulary keys
- **GIVEN** a `PARTICIPANT_JOINED` with `client_info.sdk: JS`, `os: "Windows 11"` and `browser: "Chrome 130"`
- **WHEN** it is projected
- **THEN** the hourly rollup increments `participants.bySdk.JS`, `participants.byOs.windows` and `participants.byBrowser.chrome`, and a value outside the vocabulary increments `other`

#### Scenario: Session without a browser
- **GIVEN** a `PARTICIPANT_JOINED` with `client_info.sdk: GO` and an empty `browser`
- **WHEN** it is projected
- **THEN** the hourly rollup increments `participants.byBrowser.none`, not `participants.byBrowser.other`

### Requirement: Rollup and stats delta writes per collection
Edition: CE and PRO. The rollup increments of events and stats, and the participant and room deltas of stats, SHALL be
written one collection at a time, and each queued event or stats flush SHALL record the collections already written,
so that an in-process retry after a transient error writes only the collections whose write failed or was not
attempted; the step is done once every collection is written.

#### Scenario: Rollup step interrupted between collections
- **GIVEN** a batch of counted events whose `analytics_5min` write succeeded and whose `analytics_hourly` write fails with a network error
- **WHEN** the batch is retried
- **THEN** `analytics_5min` is not written again, `analytics_hourly` and `analytics_daily` are written once, and every counter equals the event counts

#### Scenario: Stats deltas interrupted between collections
- **GIVEN** a stats flush whose `track_stats` insert and participant deltas succeeded and whose room deltas fail with a network error
- **WHEN** the batch is retried
- **THEN** the participant's bytes and quality grow once, the room's grow once, and the stats rollups are written once

### Requirement: Per-node batch cycle
Edition: CE and PRO. Every `interval` each node SHALL drain its event and stats queues into one batch,
merge the write models of the same document in event order, apply them with one unordered bulk write per
collection and insert raw events and stats with unordered inserts, without any cluster-wide lock.

#### Scenario: Two nodes write concurrently
- **GIVEN** two nodes with batches due at the same time
- **WHEN** both flush
- **THEN** both batches are written without waiting for each other and neither of them takes a lock in Redis

#### Scenario: Same document twice in a batch
- **GIVEN** a `PARTICIPANT_JOINED`, `PARTICIPANT_ACTIVE` and `PARTICIPANT_LEFT` of one session in one batch
- **WHEN** the batch is applied
- **THEN** the collection receives one update for the session and the document ends with `status: "left"`, `joinedAt`, `activeAt` and `leftAt` set

### Requirement: Bounded queues
Edition: CE and PRO. The event and stats queues SHALL be bounded by configuration; when a queue is full the
oldest entry SHALL be dropped and counted, and the queue SHALL log at warn, at most once per batch interval, how
many entries it dropped since its previous warning; enqueueing SHALL never block the server's telemetry workers;
at most one batch SHALL be in flight per node.

#### Scenario: Overflow during an outage
- **GIVEN** `queue.max_events: 100` and an unreachable database
- **WHEN** 150 events are ingested
- **THEN** the queue holds the latest 100, the dropped counter reports 50 and the telemetry workers were never blocked

#### Scenario: Overflow warning
- **GIVEN** `queue.max_events: 1000`, the default interval and an unreachable database
- **WHEN** 1 500 events are ingested within one batch interval and none in the next one
- **THEN** one warn line names the `events` queue, its limit 1000 and 500 dropped entries, and no other overflow line is logged for that queue in the next interval

#### Scenario: Recovery after an outage
- **GIVEN** a database unavailable for two batch intervals with queues under their limits
- **WHEN** it becomes available
- **THEN** the next batch writes every queued event and stat and no entry was dropped

### Requirement: Retry policy
Edition: CE and PRO. A batch SHALL be retried, keeping its entries ahead of newer ones, only after
transient errors (network, timeout, not primary, write concern); on non-transient errors (validation in
`error` mode, oversized or unencodable document) the offending entries SHALL be dropped and counted while
the rest of the batch is applied.

#### Scenario: Primary election
- **GIVEN** a batch that fails with a not-primary error
- **WHEN** the next interval elapses
- **THEN** the same batch is written first, followed by the entries queued meanwhile

#### Scenario: One invalid document
- **GIVEN** `validation_action: error` and a batch with one document rejected by a validator
- **WHEN** the batch is applied
- **THEN** every other document is written, the rejected one is counted as a write error and the batch is not retried

### Requirement: Graceful shutdown
Edition: CE and PRO. On a first stop signal the server drains: it takes no new participants and waits for the present
ones to leave, writing their leave events; a second signal closes the rooms with `SERVER_SHUTDOWN`. Once the rooms are
closed the server SHALL flush the telemetry stats workers and operation queue into the writer, write every queued event
and stat and then set `stoppedAt` on its node document, within 5 s in all; entries not written by then SHALL be counted
as dropped.

#### Scenario: Planned restart
- **GIVEN** a node with active rooms and participants
- **WHEN** it receives `SIGTERM` and then a second `SIGTERM`
- **THEN** the database holds the `ROOM_ENDED (ROOM_END_SERVER_SHUTDOWN)` and `PARTICIPANT_LEFT` events and the entities are `closed`/`left` with the final stats flushed

#### Scenario: Stop recorded
- **GIVEN** a node with no rooms
- **WHEN** it receives `SIGTERM` and exits
- **THEN** its node document has `stoppedAt` no earlier than its last `lastSeenAt` and within 5 s of the signal

#### Scenario: Killed while draining
- **GIVEN** a node with active participants that receives one `SIGTERM`
- **WHEN** it is killed before they leave, as `docker-compose down` does after its grace period
- **THEN** no end event of those sessions is written, its node document has no `stoppedAt`, and the reconciler closes
  them as for a crashed node, with `closedBy: "reconciler"`

#### Scenario: Database unavailable at shutdown
- **GIVEN** an unreachable database
- **WHEN** the node receives `SIGTERM`
- **THEN** the process exits within 5 s of the signal and logs the number of dropped entries

### Requirement: Database initialization
Edition: CE and PRO. Before ingesting, the writer SHALL create or update the collections, validators (with
the configured action), indexes and TTL values of the `data-model` contract, create `track_stats` as a
time-series collection with a plain-collection fallback, write `schema_meta` documents `schema`,
`retention`, `capabilities` and `config`, and stop the server when initialization fails; nodes starting at
the same time SHALL all complete it.

#### Scenario: Empty database
- **GIVEN** an empty database
- **WHEN** the server starts
- **THEN** every collection of the contract exists with its validator and indexes, `track_stats` is a time-series collection and `schema_meta` has `schema`, `retention`, `capabilities` and `config` documents

#### Scenario: Time-series unsupported
- **GIVEN** a server that rejects time-series collection creation
- **WHEN** the writer initializes
- **THEN** `track_stats` is a plain collection with the contract's indexes and a TTL index on `ts`, and `schema_meta.capabilities` records `timeseries: false` and the server version

#### Scenario: Retention change
- **GIVEN** an initialized database and `retention.events` changed from 7d to 30d
- **WHEN** the server restarts
- **THEN** the TTL index of `events` has `expireAfterSeconds` 2 592 000 and `schema_meta.retention` shows the new value

#### Scenario: Daily rollup retention set
- **GIVEN** an initialized database without a TTL index on `analytics_daily`
- **WHEN** the server restarts with `retention.rollups_daily: 1825d`
- **THEN** `analytics_daily` has the TTL index `bucket_ttl` on `bucket` with `expireAfterSeconds` 157 680 000 and `schema_meta.retention.rollupsDailyMs` is 157 680 000 000

#### Scenario: Daily rollup retention removed
- **GIVEN** a database initialized with `retention.rollups_daily: 1825d`
- **WHEN** the server restarts without `retention.rollups_daily`
- **THEN** `analytics_daily` has no TTL index, no daily document expires and `schema_meta.retention.rollupsDailyMs` is `null`

#### Scenario: 5-minute rollups retention
- **GIVEN** `retention.stats: 7d` and `retention.rollups_5min: 2d`
- **WHEN** the server initializes the database
- **THEN** the TTL index of `analytics_5min` has `expireAfterSeconds` 172 800 and `track_stats` keeps the stats retention of 604 800 s

#### Scenario: Restart without changes
- **GIVEN** an initialized database
- **WHEN** the server restarts with the same configuration
- **THEN** initialization completes without errors and no index is recreated

#### Scenario: Indexes missing from an initialized database
- **GIVEN** a database initialized from a contract without the `egresses` index `roomNameLower_startedAt` and the `ingresses` index `lastSessionAt_id`
- **WHEN** the server starts
- **THEN** both indexes exist with their keys and partial filters, together with the rest of the contract's index list, and no other index is recreated

#### Scenario: Nodes starting together
- **GIVEN** an empty database or a legacy-shaped `events` collection
- **WHEN** several nodes initialize at the same time
- **THEN** every node completes initialization and the legacy documents end up once in `legacy_events`

### Requirement: Contract upgrade
Edition: CE and PRO. When `schema_meta.schema` records an older contract version, the writer SHALL remove the fields
that version had and the current one has not from the `tracks` documents still holding them, before recording its
own version; `track_stats` and `events` keep them until retention expires. A repeated or concurrent upgrade rewrites
nothing already upgraded, and a version recorded by a newer writer is never lowered.

#### Scenario: Upgrade from schema version 1
- **GIVEN** a database whose `schema_meta.schema` records version 1 and `tracks` documents with `frames` in `publishStats.layers` and in `internal.publishStats`
- **WHEN** the server starts
- **THEN** no `tracks` document has a `frames` field and `schema_meta.schema` records version 2

### Requirement: Retired rooms index
Edition: CE and PRO. At every start, after creating the indexes of the `data-model` contract, the writer SHALL drop the
`rooms` index `status_endedAt_id`, which the contract no longer defines, when it exists, whatever schema version
`schema_meta` records, and report it among the dropped indexes of its initialization log. It SHALL leave every other
index outside the contract in place, and nodes starting at the same time SHALL all complete initialization.

#### Scenario: Retired rooms index dropped
- **GIVEN** an initialized database whose `schema_meta.schema` records version 2 and whose `rooms` collection has the index `status_endedAt_id` `{ status: 1, endedAt: -1, _id: -1 }` and an index `operator_custom` outside the contract
- **WHEN** the server starts, and then starts again
- **THEN** the first start drops `status_endedAt_id` and reports `rooms.status_endedAt_id` as dropped, `operator_custom` and every contract index remain without being recreated, `schema_meta.schema` records version 2, and the second start drops nothing

#### Scenario: Nodes dropping the retired index together
- **GIVEN** an initialized database whose `rooms` collection has the index `status_endedAt_id`
- **WHEN** several nodes initialize at the same time
- **THEN** every node completes initialization without error and `rooms` has no index `status_endedAt_id`

### Requirement: Legacy events collection at first start
Edition: CE and PRO. Before initializing, the writer SHALL rename a legacy `events` collection, written by
OpenVidu 3.9 or earlier (one holding a document without `ts` while `schema_meta` has no `schema` document), to
`legacy_events`, keeping its documents for the legacy migration, and SHALL never overwrite an existing
`legacy_events` collection.

#### Scenario: Legacy events collection
- **GIVEN** an `events` collection whose documents have the legacy shape and no `schema_meta.schema`
- **WHEN** the server starts
- **THEN** that collection is renamed to `legacy_events` with its documents, a new `events` collection with the contract's validator is created, and a later restart renames nothing

#### Scenario: Legacy collections in conflict
- **GIVEN** a legacy-shaped `events` collection and an existing `legacy_events` collection
- **WHEN** the server starts
- **THEN** startup fails with an error naming both collections

### Requirement: Node heartbeat
Edition: CE and PRO. On every batch tick, including empty batches, the writer SHALL upsert the node's `nodes` document
with `lastSeenAt`, `serverVersion`, `batchIntervalMs` (the configured `openvidu.analytics.interval` in milliseconds),
`mediaStats`, `rtcEngine` and, when the server has them, its media node label as `mediaNode`, the machine's `ip` and
`drainingAt`, setting `firstSeenAt` on insert. It SHALL write no `region`.

#### Scenario: Idle node
- **GIVEN** a node with no traffic for ten minutes
- **WHEN** `nodes` is read
- **THEN** its document has `lastSeenAt` within the last batch interval and `firstSeenAt` unchanged

#### Scenario: Configured interval published
- **GIVEN** `openvidu.analytics.interval: 30s`
- **WHEN** a batch tick runs
- **THEN** the node's document has `batchIntervalMs: 30000`

#### Scenario: Interval changed on restart
- **GIVEN** a node document with `batchIntervalMs: 10000`
- **WHEN** the node restarts with `openvidu.analytics.interval: 60s` and runs a batch tick
- **THEN** its document has `batchIntervalMs: 60000` and `firstSeenAt` unchanged

#### Scenario: Node reporting media statistics
- **GIVEN** a server that reports media statistics
- **WHEN** a batch tick runs
- **THEN** the node's document has `mediaStats: true`

#### Scenario: Labelled node
- **GIVEN** a server with the media node label `mn-a`
- **WHEN** a batch tick runs
- **THEN** the node's document has `mediaNode: "mn-a"`, and the document of a server without a label has no
  `mediaNode` field

#### Scenario: No region
- **GIVEN** a LiveKit configuration with a `region`
- **WHEN** a batch tick runs
- **THEN** the node's document has no `region` field

### Requirement: Write path metrics
Edition: CE and PRO. The writer SHALL expose Prometheus metrics on the server's metrics endpoint with the
`openvidu_analytics_` prefix: queue depth per queue, batches by result, batch duration, dropped entries by
queue and reason, and write errors by collection and kind.

#### Scenario: Metric names
- **GIVEN** a server with analytics enabled and `prometheus_port` configured
- **WHEN** the metrics endpoint is scraped after one batch
- **THEN** it exposes `openvidu_analytics_queue_depth{queue}`, `openvidu_analytics_batches_total{result}`, `openvidu_analytics_batch_duration_seconds`, `openvidu_analytics_dropped_total{queue,reason}` and `openvidu_analytics_write_errors_total{collection,kind}`

### Requirement: Structured logs
Edition: CE and PRO. The writer SHALL log initialization results (capabilities, fallback, retention) at
info, batch summaries at debug, and drops, retries and non-transient errors at warn with counts, at most
one line per cause per interval; log lines SHALL never contain event payloads or credentials.

#### Scenario: Outage logging
- **GIVEN** a database unavailable for one minute with the default interval
- **WHEN** the logs are read
- **THEN** there are at most six warn lines for the outage, each with the error and the queue depths, and none contains a payload or the connection string credentials

### Requirement: Contract conformance
Edition: CE and PRO. The writer SHALL vendor the `data-model` contract (JSON Schemas, index definitions,
fixtures and contract version) and its projections SHALL reproduce the canonical fixture documents from
the recorded events; the version written to `schema_meta.schema` SHALL equal the vendored contract
version.

#### Scenario: Fixture replay
- **GIVEN** the vendored fixtures and the recorded events that produced them
- **WHEN** the events are projected and applied to an empty database
- **THEN** every resulting document equals its fixture in every contract field and validates against its JSON Schema

#### Scenario: Version drift
- **GIVEN** a vendored contract version different from the writer's schema version constant
- **WHEN** the test suite runs
- **THEN** the contract test fails naming both versions

### Requirement: Writer collections and Redis keys
Edition: CE and PRO. The writer SHALL write only the collections of the `data-model` contract, never the legacy
`stats`, `active_entities` or `last_alive` collections, and its only analytics keys in Redis SHALL be the locks of
the reconciler (`analytics-reconciler-lock`), of the aggregator (`analytics-aggregator-lock`) and of the legacy
migration (`analytics-migration-lock`); events and stats SHALL NOT be published to Redis.

#### Scenario: Collections after a run
- **GIVEN** a server started against an empty database
- **WHEN** it has processed traffic for several minutes
- **THEN** no `stats`, `active_entities` or `last_alive` collection exists and `analytics-reconciler-lock` and `analytics-aggregator-lock` are the only analytics keys in Redis

### Requirement: Standard participant counters
Edition: CE and PRO servers. The writer SHALL count only STANDARD sessions in the room participant counters
(`sessions`, `unique`, `active`, `peakActive`, `aborted`), in every rollup participant counter (joined, active, left,
aborted, minutes, connect time, SDK, OS, browser, connection type, disconnect reasons), in `rooms.participantsSum` and
in the daily `uniqueIdentities`; `participants.byKind` SHALL count the sessions of every kind. Room liveness SHALL
NOT depend on these counters.

#### Scenario: Egress participant joins
- **GIVEN** an active room with one active STANDARD participant
- **WHEN** a `PARTICIPANT_JOINED` and `PARTICIPANT_ACTIVE` of kind EGRESS are projected
- **THEN** the room keeps `participants.sessions: 1` and `active: 1`, `participants.byKind.EGRESS` becomes 1, the hourly rollup increments `participants.byKind.EGRESS` and leaves `participants.joined`, `participants.active` and `participants.bySdk` unchanged

#### Scenario: Ingress participant leaves
- **GIVEN** an INGRESS participant active for 30 minutes
- **WHEN** its `PARTICIPANT_LEFT` is projected
- **THEN** neither `participants.left`, `participants.disconnectReasons` nor `participants.minutes` of the rollups change

#### Scenario: Room size at room end
- **GIVEN** a room that held four STANDARD, one INGRESS and one AGENT session
- **WHEN** its `ROOM_ENDED` is projected
- **THEN** the hourly rollup adds 4 to `rooms.participantsSum`

#### Scenario: Daily unique identities
- **GIVEN** a closed UTC day with the STANDARD identities `alice` and `bob` and the INGRESS identity `cam-1`
- **WHEN** the aggregator writes the day's `uniqueIdentities`
- **THEN** the daily rollup has `uniqueIdentities: 2`

#### Scenario: Service keeps the room open
- **GIVEN** an active room whose only open session is of kind INGRESS
- **WHEN** the reconciler evaluates it
- **THEN** the room is not a closure candidate, although its `participants.active` is 0

### Requirement: Ingress sessions by input type in the rollups

Edition: CE and PRO. Each projected `INGRESS_STARTED` SHALL increment, besides `ingress.sessionsStarted`, the hourly
and daily counter `ingress.byInputType.<type>` of its bucket in each of its scopes (`global`, and the node scope of a
labelled server), where `<type>` is the lowercase input type of the ingress (`rtmp`, `whip` or `url`), with the same
exactly-once rule as every rollup counter.

#### Scenario: RTMP session started

- **GIVEN** an `INGRESS_STARTED` of an ingress with `input_type: RTMP_INPUT` at 10:20 UTC on a server with the media
  node label `n1`
- **WHEN** it is projected
- **THEN** the hourly and daily documents of `global` and `node:n1` increment `ingress.sessionsStarted` and
  `ingress.byInputType.rtmp` by 1

#### Scenario: Replayed start

- **GIVEN** an `INGRESS_STARTED` already stored by a previous process
- **WHEN** it is processed again
- **THEN** `ingress.byInputType` is unchanged

### Requirement: Egress room-name search field
Edition: CE and PRO. Every egress upsert that sets `roomName` SHALL also set `roomNameLower` to the lower-cased room
name, with the same precedence rule as `roomName`, so that the stored `roomNameLower` always equals the lower-cased
stored `roomName`; an egress without a room name SHALL get neither field.

#### Scenario: Egress of a room
- **GIVEN** an `EGRESS_STARTED` whose `egress.room_name` is `Demo-Room`
- **WHEN** it is projected
- **THEN** the `egresses` document has `roomName: "Demo-Room"` and `roomNameLower: "demo-room"`

#### Scenario: Later events of the same egress
- **GIVEN** an egress document with `roomName: "Demo-Room"` and `roomNameLower: "demo-room"`
- **WHEN** its `EGRESS_UPDATED` and `EGRESS_ENDED` are projected, in any order
- **THEN** `roomName` and `roomNameLower` keep those values

#### Scenario: Web egress without room
- **GIVEN** a web egress with empty `room_name`
- **WHEN** it is projected
- **THEN** the `egresses` document has neither `roomName` nor `roomNameLower`

### Requirement: Values stored as received
Edition: CE and PRO. Every value the projectors write into a document SHALL be stored as received, after the
allow-list and its redactions, including strings that start with `$` and map keys that start with `$` or hold a dot.

#### Scenario: Values starting with a dollar sign
- **GIVEN** `store_metadata: true`, a room `$room` with metadata `$$ROOT`, a participant `$$ROOT` named `$name` with metadata `$metadata` and attributes `{ "$role": "$host", "team.name": "$blue" }`, and an egress of the room that fails with error `$error`
- **WHEN** their events are projected
- **THEN** the room has `name: "$room"`, `config.metadata: "$$ROOT"` and one unique identity, the participant has `identity: "$$ROOT"`, `name: "$name"`, `metadata: "$metadata"` and those attributes, and the egress has `error: "$error"`

### Requirement: Database without pipeline updates
Edition: CE and PRO. Before initializing the database, the writer SHALL check, without writing, that it runs updates
with an aggregation pipeline. When it does not, the server SHALL log an error naming the reason and that analytics and
the dashboard require MongoDB, write nothing to that database and start without analytics; any other analytics startup
failure SHALL still stop the server.

#### Scenario: Amazon DocumentDB as external database
- **GIVEN** `openvidu.analytics.enabled: true` and `mongo_url` pointing to an Amazon DocumentDB cluster
- **WHEN** the server starts
- **THEN** it logs an error saying that the database does not support updates with aggregation pipelines and that analytics and the dashboard require MongoDB, accepts participants, and no analytics collection is created in the cluster

#### Scenario: Unreachable MongoDB
- **GIVEN** `mongo_url` pointing to a MongoDB that does not answer
- **WHEN** the server starts
- **THEN** it refuses to start, as before

### Requirement: Nodes without media statistics
Edition: CE and PRO. A server whose media engine does not report media statistics SHALL tell the writer so, and the
writer SHALL then publish `mediaStats: false` on its node document and stamp `mediaStats: false` on the rooms and
participant sessions it creates, following their `nodeId`; the rooms and sessions of a node that reports them carry no
`mediaStats` field.

#### Scenario: Room created on such a node
- **GIVEN** a node whose server does not report media statistics
- **WHEN** it writes `ROOM_CREATED` and `PARTICIPANT_JOINED` of a new room
- **THEN** its `nodes` document has `mediaStats: false`, and the room and the participant session both have `nodeId` of that node and `mediaStats: false`

#### Scenario: Room created on a node reporting media statistics
- **GIVEN** a node whose server reports media statistics
- **WHEN** it writes `ROOM_CREATED` and `PARTICIPANT_JOINED`
- **THEN** neither the room nor the participant session has a `mediaStats` field

#### Scenario: Room touched first by another node
- **GIVEN** a room document created by an egress event written by a node reporting media statistics, without `mediaStats`
- **WHEN** a node that does not report them writes its `ROOM_CREATED`
- **THEN** the room has that node's `nodeId` and `mediaStats: false`

### Requirement: Media node label
Edition: CE and PRO. A server edition MAY give the writer, before the analytics start, a media node label: a name of
the machine that stays the same across restarts. With a label the writer SHALL stamp it as `mediaNode` on the rooms and
participant sessions it hosts, following their `nodeId` as `mediaStats` does, and key the node scope of its rollups by
it, egress and ingress counters excepted; without one it SHALL write no `mediaNode` and no node scope. The CE server
sets no label.

#### Scenario: Room created on a labelled node
- **GIVEN** a server with the media node label `mn-a`
- **WHEN** it writes `ROOM_CREATED` and `PARTICIPANT_JOINED` of a new room
- **THEN** the room and the participant session have its `nodeId` and `mediaNode: "mn-a"`, and the hourly rollup of
  the bucket has the `global` and `node:mn-a` documents with `rooms.created` incremented

#### Scenario: Server without a label
- **GIVEN** a CE server
- **WHEN** it writes `ROOM_CREATED`
- **THEN** the room has no `mediaNode` field and the rollups of the bucket get only the `global` document

#### Scenario: Restart keeps the label
- **GIVEN** a server with the label `mn-a` that restarts and gets a new node id
- **WHEN** it writes a new room
- **THEN** the room has the new `nodeId` and `mediaNode: "mn-a"`, and its rollups go to `node:mn-a`

#### Scenario: Room touched first by another node
- **GIVEN** a room document created by an egress event written by a server with the label `mn-b`
- **WHEN** the server with the label `mn-a` that hosts the room writes its `ROOM_CREATED`
- **THEN** the room has that server's `nodeId` and `mediaNode: "mn-a"`

#### Scenario: Egress counted globally
- **GIVEN** a server with the label `mn-a`
- **WHEN** it writes `EGRESS_STARTED` and `EGRESS_ENDED` of a room composite egress within one hour
- **THEN** the `global` documents of the 5-minute, hourly and daily rollups count it (`egress.started`,
  `egress.byType`, `egress.endedByStatus`, `egress.durationMs` and the 5-minute `egress.started` and `egress.ended`),
  the `node:mn-a` documents have no `egress` field, and the egress document has no `mediaNode` field

#### Scenario: Ingress counted globally
- **GIVEN** a server with the label `mn-a`
- **WHEN** it writes `INGRESS_STARTED` and `INGRESS_ENDED` of an RTMP ingress session within one hour
- **THEN** the `global` hourly and daily documents count it (`ingress.sessionsStarted`, `ingress.sessionsEnded`,
  `ingress.byInputType`, `ingress.durationMs`), the `node:mn-a` documents have no `ingress` field, and the ingress
  session has no `mediaNode` field

### Requirement: Media node IP
Edition: CE and PRO. A server edition that gives the writer a media node label MAY also give it the machine's IP. The
writer SHALL publish it as `ip` on the node heartbeat, and SHALL write no `ip` without a label. The CE server gives
neither.

#### Scenario: Labelled node with its IP
- **GIVEN** a server with the media node label `mn-a` and the IP `10.0.1.23`
- **WHEN** a batch tick runs
- **THEN** the node's document has `mediaNode: "mn-a"` and `ip: "10.0.1.23"`

#### Scenario: CE server
- **GIVEN** a CE server
- **WHEN** a batch tick runs
- **THEN** the node's document has neither `mediaNode` nor `ip`

### Requirement: RTC engine of the server
Edition: CE and PRO. A server edition MAY tell the writer, before the analytics start, which RTC engine the server
runs: `pion` or `mediasoup`. The writer SHALL publish it as `rtcEngine` on every heartbeat, and `pion` when it is not
told, as for the CE server.

#### Scenario: CE server
- **GIVEN** a CE server
- **WHEN** a batch tick runs
- **THEN** the node's document has `rtcEngine: "pion"`

#### Scenario: Server running mediasoup
- **GIVEN** a server whose edition tells the writer `mediasoup`
- **WHEN** a batch tick runs
- **THEN** the node's document has `rtcEngine: "mediasoup"`

### Requirement: Drain start
Edition: CE and PRO. While LiveKit drains the server (its node state is `SHUTTING_DOWN`, so it gets no new rooms and
waits for its participants to leave), every heartbeat SHALL set `drainingAt` on the node document to the time of the
first heartbeat that saw the drain, and never move it afterwards.

#### Scenario: Draining with participants
- **GIVEN** a node with active participants
- **WHEN** it receives `SIGTERM` and its participants leave over the next ten minutes
- **THEN** its document has `drainingAt` within one batch interval of the signal, `lastSeenAt` keeps advancing until
  the last participant leaves, and `stoppedAt` is set after that

#### Scenario: Killed while draining
- **GIVEN** a draining node
- **WHEN** it is killed before its participants leave
- **THEN** its document keeps `drainingAt` and has no `stoppedAt`

#### Scenario: Node that never drained
- **GIVEN** a node that has not received a stop signal
- **WHEN** `nodes` is read
- **THEN** its document has no `drainingAt`

### Requirement: Rooms per server
Edition: CE and PRO. A node document SHALL count in `rooms.hosted` the rooms whose `ROOM_CREATED` its server wrote as
their host, once per room as the rollup counters count events. It SHALL count in `rooms.reconciled` the rooms whose
`nodeId` is its server and that the reconciler closed, once per closure, whichever server runs the reconciler.

#### Scenario: Hosted rooms
- **GIVEN** a server that hosts three new rooms
- **WHEN** their `ROOM_CREATED` events are processed, one of them twice after a retried batch
- **THEN** its node document has `rooms.hosted: 3`

#### Scenario: Room first touched by another server
- **GIVEN** a room document created by an egress event written by server B
- **WHEN** server A, which hosts the room, writes its `ROOM_CREATED`
- **THEN** server A's document counts the room in `rooms.hosted` and server B's does not

#### Scenario: Rooms of a crashed server
- **GIVEN** server A crashed with two open rooms, and the reconciler running on server B
- **WHEN** the reconciler closes both rooms
- **THEN** server A's node document has `rooms.reconciled: 2` and server B's is unchanged

#### Scenario: Late real end after a reconciler closure
- **GIVEN** a room of server A closed by the reconciler
- **WHEN** its real `ROOM_ENDED` is processed later
- **THEN** `rooms.reconciled` of server A is unchanged

### Requirement: Media statistics marks of rollup buckets
Edition: CE and PRO. Every counter increment of a 5-minute, hourly or daily rollup document SHALL also set, with
`$max`, `mediaStats.reported: true` when the server that writes it reports media statistics and `mediaStats.missing:
true` when it does not, in every scope. A reconciler closure SHALL mark with the `mediaStats` of the closed session, or
of the room of a closed room, egress or ingress session, not with the reconciling server's.

#### Scenario: Bucket of a server without media statistics
- **GIVEN** a server that does not report media statistics and no earlier write in the hour
- **WHEN** it writes a `ROOM_CREATED` at 10:12 UTC
- **THEN** the `global` documents of `analytics_5min` (10:10), `analytics_hourly` (10:00) and `analytics_daily` of
  the bucket have `mediaStats.missing: true` and no `mediaStats.reported`

#### Scenario: Two kinds of server in one bucket
- **GIVEN** the server labelled `mn-a`, which reports media statistics, and `mn-b`, which does not, both creating
  rooms between 10:00 and 11:00 UTC
- **WHEN** the hourly rollups are read
- **THEN** `global:…T10:00:00Z` has `mediaStats.reported: true` and `mediaStats.missing: true`, `node:mn-a` only
  `reported` and `node:mn-b` only `missing`

#### Scenario: Stats of a server reporting them
- **GIVEN** a server that reports media statistics flushing stats at 10:04:59 UTC
- **WHEN** they are stored
- **THEN** the 5-minute, hourly and daily `global` documents of the flush bucket have `mediaStats.reported: true`

#### Scenario: Room closed by the reconciler
- **GIVEN** a room with `mediaStats: false` whose server died, and the reconciler running on a server that reports
  media statistics
- **WHEN** it closes the room
- **THEN** the rollup documents its closure increments carry `mediaStats.missing: true`, and none of them gets
  `mediaStats.reported` from that closure

#### Scenario: Replayed batch
- **GIVEN** a batch already applied
- **WHEN** it is applied again
- **THEN** the marks are unchanged, and no mark is ever set to `false`

### Requirement: Publisher peak
Edition: CE and PRO servers. The writer SHALL keep in `participants.peakPublishers` the most STANDARD sessions of a
room active at once that have sent media. A session has sent media from the first `TRACK_PUBLISHED` of one of its
tracks with `muted: false`, or `TRACK_UNMUTED`, until it leaves. The peak SHALL be evaluated at every event that
changes either set, including several in one batch, and SHALL never decrease.

#### Scenario: Meeting with one speaker
- **GIVEN** an active room whose five STANDARD participants publish their microphone and camera muted, as OpenVidu Meet
  does when they are turned off
- **WHEN** only one of them unmutes its microphone, several times
- **THEN** `participants.peakPublishers` is 1 and `participants.peakActive` is 5

#### Scenario: Participants taking turns
- **GIVEN** an active room with four STANDARD participants that published muted
- **WHEN** `alice` unmutes and mutes again, and then `bob` unmutes and mutes again, both staying in the room
- **THEN** `participants.peakPublishers` is 2

#### Scenario: Senders one after the other
- **GIVEN** an active room
- **WHEN** `alice` joins, publishes unmuted and leaves, and then `bob` joins and publishes unmuted
- **THEN** `participants.peakPublishers` is 1

#### Scenario: Peak inside one batch
- **GIVEN** a batch in which `alice` and `bob` publish unmuted tracks and `alice` then leaves
- **WHEN** the batch is projected
- **THEN** `participants.peakPublishers` is 2

#### Scenario: Track published muted and never unmuted
- **GIVEN** an active STANDARD participant
- **WHEN** a `TRACK_PUBLISHED` of its microphone with `muted: true` is projected, and no `TRACK_UNMUTED` follows
- **THEN** the session does not count in `participants.peakPublishers`

#### Scenario: Agent speaking
- **GIVEN** an active room with one STANDARD participant that never sends media
- **WHEN** an AGENT participant publishes an unmuted microphone track
- **THEN** `participants.peakPublishers` stays 0 and the room's `topology` is `single_participant`

### Requirement: Recorded room
Edition: CE and PRO servers. The writer SHALL set a room's `features.recording` once one of its egresses whose request
has a `file` or `segments` output reports `active`, `ending`, `complete` or `limit_reached`; `false` until then. An
egress with only `stream` or `images` outputs SHALL NOT make a room recorded.

#### Scenario: Recording that completes
- **GIVEN** a room composite egress of room `demo` with a file output
- **WHEN** its `EGRESS_STARTED` (starting), `EGRESS_UPDATED` (active) and `EGRESS_ENDED` (complete) are projected
- **THEN** the room's `features.recording` is `false` after the first event and `true` after the second and the third

#### Scenario: Recording that fails before starting
- **GIVEN** a track composite egress of room `demo` with a segments output
- **WHEN** its `EGRESS_STARTED` (starting) and `EGRESS_ENDED` (failed) are projected, with no `active` report
- **THEN** the room's `features.recording` stays `false`

#### Scenario: Live stream
- **GIVEN** a room composite egress of room `demo` with a stream output only
- **WHEN** it reports `active`
- **THEN** the room's `features.egress` is `true` and `features.recording` stays `false`

### Requirement: Room class counters at room end
Edition: CE and PRO servers. When the writer projects the `ROOM_ENDED` of a room with a `topology`, it SHALL add to the
hourly and daily rollups of the end bucket, in each scope of the room's server: 1 to `rooms.byTopology.<class>`; 1 to
`rooms.recorded` when `features.recording` is `true`; and 1 to `rooms.bySize.<range>`, the size range of its
`participants.peakActive`. It SHALL read them from the room document once the batch that closes it is applied.

#### Scenario: Ended rooms
- **GIVEN** a server with the media node label `mn-a` on which a recorded `many_to_many` room with N = 12 and a
  `one_to_one` room end between 10:00 and 11:00 UTC
- **WHEN** their `ROOM_ENDED` are projected
- **THEN** the hourly and daily documents of `global` and `node:mn-a` add 1 to `rooms.byTopology.many_to_many`, 1 to
  `rooms.byTopology.one_to_one`, 1 to `rooms.recorded`, 1 to `rooms.bySize.11-25` and 1 to `rooms.bySize.0-5`

#### Scenario: Events of the last batch
- **GIVEN** a batch in which a third STANDARD participant of a room sends media and the room then ends
- **WHEN** the batch is projected
- **THEN** the room is counted in `rooms.byTopology.many_to_many`, as its document reads after the batch

#### Scenario: Replayed batch
- **GIVEN** a batch whose `ROOM_ENDED` was already counted by a previous process
- **WHEN** the batch is processed again
- **THEN** `rooms.byTopology`, `rooms.recorded` and `rooms.bySize` are unchanged

### Requirement: Agent naming attributes
Edition: CE and PRO. Whatever `store_metadata` says, the projector SHALL keep in the `attributes` of a participant of
kind `AGENT` the keys `lk.agent_name`, `openvidu.agent` and those that start with `openvidu.agent.`, so that the
dashboard can name an agent and tell OpenVidu agents apart. Its other attributes, the attributes of every other kind
and the attributes in raw event payloads SHALL still need `store_metadata`.

#### Scenario: agents keep the attributes that name them without store_metadata
- **GIVEN** the default configuration, an AGENT participant with the attributes `lk.agent_name`, `openvidu.agent`, `openvidu.agent.version`, `lk.agent.name`, `lk.agent.state`, `openvidu.agents` and `customer`, an AGENT participant with `lk.agent_name` and `lk.agent.state`, an AGENT participant with only `lk.agent.state`, and a STANDARD participant with `lk.agent_name` and `openvidu.agent`
- **WHEN** their `PARTICIPANT_JOINED` events are projected
- **THEN** the first document has exactly `lk.agent_name`, `openvidu.agent` and `openvidu.agent.version` in `attributes` and no `metadata`, the second only `lk.agent_name`, the third and the STANDARD one have no `attributes`, and no raw event payload holds attributes

#### Scenario: agents keep every attribute with store_metadata
- **GIVEN** `store_metadata: true` and an AGENT participant with the attributes `lk.agent_name`, `lk.agent.state` and `customer`
- **WHEN** its `PARTICIPANT_JOINED` is projected
- **THEN** the document's `attributes` hold the three of them

### Requirement: Internal participants left out
Edition: CE and PRO. The writer SHALL write nothing about a participant session of kind `AGENT` whose permission has
`hidden: true` and whose attributes hold `openvidu.internal` with a non-empty value: no document, raw event or
statistics sample of it, no track or subscription it publishes or subscribes, and no count, feature, peak, topology,
traffic or quality of it in its room, the rollups or the aggregator samples. Any other session is written as before.

#### Scenario: Internal participant left out
- **GIVEN** the default configuration, an active room `RM_1` with the STANDARD participant `alice` publishing a microphone track, and a participant `PA_m` of kind AGENT, `hidden: true` and the attribute `openvidu.internal: meet`
- **WHEN** `PA_m` joins and becomes active, subscribes to alice's track, flushes its subscriber statistics and leaves, and `RM_1` ends
- **THEN** no `participants`, `track_subscriptions`, `events` or `track_stats` document names `PA_m`, the room has no `participants.byKind.AGENT` nor `features.agent`, its bytes and the rollups' bytes are alice's alone, and no rollup has `participants.byKind.AGENT`

#### Scenario: Track of an internal participant left out
- **GIVEN** an active room with the STANDARD participant `alice` and an internal participant `PA_m` as in "Internal participant left out"
- **WHEN** `PA_m` publishes a track `TR_m`, alice subscribes to it and both flush statistics of `TR_m`
- **THEN** no `tracks`, `track_subscriptions`, `events` or `track_stats` document names `TR_m`, and the room's publisher peak and topology are those of a room where only alice is active

#### Scenario: Participants that are not internal services kept
- **GIVEN** in one room a STANDARD participant with `openvidu.internal: meet`, an AGENT without `hidden` with `openvidu.internal: meet`, a hidden AGENT with `openvidu.internal` empty and a hidden AGENT without it
- **WHEN** their `PARTICIPANT_JOINED` events are projected
- **THEN** each of them has its participant document and raw event, the room counts one STANDARD and three AGENT sessions in `participants.byKind` and has `features.agent: true`

### Requirement: Internal rooms left out
Edition: CE and PRO. The writer SHALL write nothing about a room whose metadata at creation is a JSON object holding
`openvidu.internal` as a non-empty string, nor about anything in it: no room document, raw event, participant, track,
subscription, egress, ingress session or statistics sample, no rollup counter and no hosted room of the node. It reads
the metadata whatever `store_metadata` says; any other room is written as before.

#### Scenario: Internal room left out
- **GIVEN** the default configuration and a `ROOM_CREATED` of `RM_i` whose metadata is `{"createdBy":"meet.chatStore","openvidu.internal":"meet"}`
- **WHEN** a hidden AGENT participant without attributes joins it, becomes active and leaves, a statistics flush names `RM_i`, and `RM_i` ends
- **THEN** no `rooms`, `participants`, `events` or `track_stats` document names `RM_i`, no rollup counts a room or a session of it, and the node's next heartbeat adds no hosted room

#### Scenario: Rooms without the internal mark kept
- **GIVEN** rooms created with the metadata `{"openvidu.internal":""}`, `{"openvidu.internal":true}`, `["openvidu.internal"]`, the text `openvidu.internal` and none
- **WHEN** their `ROOM_CREATED` events are projected
- **THEN** each of them has its `rooms` document and raw event, and the rollups count five `rooms.created`
