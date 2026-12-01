# Operations

- Owner decisions (2026-12-01): internal services of OpenVidu products appear nowhere in the dashboard; an internal
  participant is a hidden AGENT with a non-empty `openvidu.internal` attribute; the empty room an internal
  participant's join may create is recognized by `openvidu.internal` in its metadata at creation; lite track.
- Writer pull request: https://github.com/OpenVidu/openvidu-livekit/pull/27 from `feat/analytics-internal-participants`
  (commit 15db4ac8) to `openvidu/main`; its `Test` workflow (run 46722538055) and CodeQL are green.
- Dashboard pull request: https://github.com/OpenVidu/openvidu/pull/1000; its CI (runs 46730580214 and 46730580806,
  the `contract` job included) is green. The archive waits for the writer pull request to be merged.
- End-to-end check (2026-12-01) on the local OpenVidu deployment with the server image built from 15db4ac8, writing to
  a separate database, driven by OpenVidu Meet's chat saver integration tests (real meetings, real chat saver) and a
  token join whose room configuration carries the mark: 9 + 21 standard sessions and their rooms written, no
  `meet.chatStore` document in any collection, no room with `features.agent`, the 2 rooms pre-created with the chat
  saver's metadata and the room the marked join created left out, the control room created the same way without the
  mark written. The deployment was restored to its image afterwards and the test database dropped.
