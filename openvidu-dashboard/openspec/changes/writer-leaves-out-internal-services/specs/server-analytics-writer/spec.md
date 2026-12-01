## ADDED Requirements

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
