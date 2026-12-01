# Operations

- Owner decisions (2026-12-01): internal services of OpenVidu products appear nowhere in the dashboard; an internal
  participant is a hidden AGENT with a non-empty `openvidu.internal` attribute; the empty room an internal
  participant's join may create is recognized by `openvidu.internal` in its metadata at creation; lite track.
- Writer pull request: https://github.com/OpenVidu/openvidu-livekit/pull/27 from `feat/analytics-internal-participants`
  (commit 15db4ac8) to `openvidu/main`; its `Test` workflow (run 46722538055) and CodeQL are green.
- Dashboard publish (task 5.1) and the archive wait for the writer pull request to be merged.
