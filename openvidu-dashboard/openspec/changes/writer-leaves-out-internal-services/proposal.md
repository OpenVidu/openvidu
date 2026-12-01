# Proposal: the writer leaves out the internal services of OpenVidu products

## Why

OpenVidu Meet joins a hidden server-side participant to each meeting to save its chat. The writer records it as an
AGENT session, so the dashboard lists it on the Agents page, counts it in the live agents counter, marks every such
room with the agent badge and counts it in the by-kind numbers of rooms and rollups. The owner decided (2026-12-01)
that the internal services of OpenVidu products must not appear anywhere in the dashboard, so the writer must not write
them.

## What Changes

- **Internal participant**: a session whose kind is `AGENT`, whose permission has `hidden: true` and whose attributes
  hold `openvidu.internal` with a non-empty value. All three are required: kind and hidden can only come from a token
  signed with the API secret, while a participant allowed to update its own attributes could set the attribute. The
  writer records nothing about it: no participant document, no raw event, no track or subscription where it publishes
  or subscribes, no statistics, nothing in its room (by-kind counts, `features.agent`, peaks, publisher peak, topology,
  bytes, quality) and nothing in the rollups or the aggregator samples.
- **Internal room**: a room whose metadata at creation is a JSON object with `openvidu.internal` holding a non-empty
  string. The writer records nothing about it or anything in it: room document, raw events, participants, tracks,
  statistics, rollup counters, and the node's hosted rooms. `store_metadata: false` (the default) still stores no
  metadata; the writer only reads it to decide.
- The rule is generic: it depends neither on Meet nor on the identity of Meet's participant (`meet.chatStore`).
- Data already written by earlier versions stays as it is.

Observable behaviour: on a deployment with this server, Meet's chat participant no longer appears in the Agents page,
the live agents counter, the agent badge of rooms or the by-kind counts, and the empty room its join can create after a
meeting closes no longer appears in the Rooms page or the room counts. Nothing changes in the API, the data contract or
the configuration.

CHANGELOG lines:

- `CHANGELOG-openvidu.md` (openvidu-livekit), `[Unreleased]` → `Changed`: **Internal services of OpenVidu products
  are left out of analytics**: a hidden `AGENT` participant with the attribute `openvidu.internal`, and a room created
  with that key in its metadata, are not written, nor is anything about them.
- `CHANGELOG.md` (dashboard), a new `3.11.0 (unreleased)` release → `Improved`: Internal services of OpenVidu products,
  such as the participant that saves the chat of OpenVidu Meet, no longer appear as agents or rooms.

## Track

Lite: one capability (`server-analytics-writer`), one edition (CE and PRO share the writer), the code of one repository
(openvidu-livekit), no API, data contract, configuration or dependency change, five scenarios. `design.md` records
where the filter goes and why.

## Scope

- Edition: CE and PRO (the writer is the same in both).
- Repositories: openvidu-livekit (branch `feat/analytics-internal-participants`, package `openvidu/analytics/`, its
  README and changelog); the dashboard repository gets the specs and its `CHANGELOG.md` line. openvidu-pro-livekit
  takes the code with its next merge of `openvidu/main`.
- Not in scope: removing the internal services already stored by earlier versions; hiding them in the dashboard
  backend or UI (no dashboard code changes); API calls (`API_CALL` counters), which are made by the application and not
  inside a room; a participant or room that gets the mark only after it joined or was created.

## Capabilities

### New Capabilities

None.

### Modified Capabilities

- `server-analytics-writer`: two new requirements, internal participants and internal rooms left out.

## Impact

- `openvidu/analytics/` of openvidu-livekit: a per-node filter applied at the start of each batch, before projection;
  unit and integration tests. No file of upstream LiveKit (`pkg/`, `cmd/`) changes.
- `README-openvidu.md` and `CHANGELOG-openvidu.md` of openvidu-livekit; `CHANGELOG.md` of the dashboard.
