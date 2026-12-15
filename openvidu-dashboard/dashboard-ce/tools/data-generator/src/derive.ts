import { type Long } from 'mongodb';
import {
	int64,
	roomSizeRange,
	type EgressDoc,
	type IngressDoc,
	type IngressSessionDoc,
	type ParticipantDoc,
	type RoomBundle,
	type RoomDoc,
	type TrackDoc
} from './model.js';
import type { Server } from './generator.js';
import { hashId } from './random.js';
import {
	layerStats,
	LOST_SCORE,
	POOR_SCORE,
	RoomMedia,
	statsDocuments,
	type Engine,
	type LayerStats
} from './samples.js';

export type StatsMode = 'participant' | 'track';

export interface DeriveWindows {
	now: number;
	/** Raw events dated before this instant are not stored (events retention). */
	eventsFrom: number;
	/** Stats dated before this instant are not stored (stats retention). */
	statsFrom: number;
	/** 5-minute rollups dated before this instant are not stored (5-minute rollup retention). */
	fiveMinuteFrom: number;
	statsMode: StatsMode;
}

export interface EventDoc {
	_id: string;
	type: string;
	ts: Date;
	roomSid?: string;
	roomName?: string;
	participantSid?: string;
	identity?: string;
	trackSid?: string;
	egressId?: string;
	ingressId?: string;
	ingressSessionId?: string;
	nodeId: string;
	synthetic: boolean;
	payload: Record<string, unknown>;
}

export interface StatsDoc {
	ts: Date;
	meta: { roomSid: string; participantSid: string; trackSid?: string; kind: 'up' | 'down'; nodeId: string };
	score: number;
	minScore: number;
	medianScore: number;
	bytes: Long;
	packets: number;
	packetsLost: number;
	rttMs: number;
	jitterMs: number;
	nacks: number;
	plis: number;
	firs: number;
	layers: { layer: number; bytes: Long; packets: number }[];
	mimeType?: string;
}

const MINUTE = 60_000;
const HOUR = 3_600_000;
const DAY = 86_400_000;

/**
 * The events of a room's entities up to `windows.now`, inside the events retention window. Each `_id` is a hash of the
 * event's type, the identifiers it carries, its instant and its layer (or position among the resumes or mutes of its
 * entity), so the same event keeps its `_id` whatever the instant the room is cut at; a synthetic event is keyed by
 * the entity it closes, as the writer keys it.
 */
export function deriveEvents(bundle: RoomBundle, windows: DeriveWindows, emit: (doc: EventDoc) => void): void {
	const { room } = bundle;
	const base = { roomSid: room._id, roomName: room.name, nodeId: room.nodeId };
	/** `closed` names the entity a synthetic event closes; `layer` tells apart the events of one entity at one instant. */
	const push = (
		type: string,
		ts: Date | null,
		extra: Partial<Omit<EventDoc, 'roomSid' | 'roomName'>> & { roomSid?: string | null; roomName?: string | null },
		payload: Record<string, unknown>,
		key: { closed?: string; layer?: number } = {}
	): void => {
		if (ts === null || ts.getTime() < windows.eventsFrom) {
			return;
		}

		const fields = { type, ts, ...base, ...extra };
		const ids = [fields.roomSid, fields.participantSid, fields.trackSid, fields.egressId, fields.ingressId];
		const _id =
			key.closed === undefined
				? hashId(
						'AE_',
						[type, ...ids, fields.ingressSessionId, String(ts.getTime()), String(key.layer ?? 0)].join('|')
					)
				: syntheticEventId(key.closed);
		const doc = { _id, ...fields, synthetic: key.closed !== undefined, payload };

		// An event of no room, or of a state that names none yet, has no room fields.
		emit({ ...doc, roomSid: doc.roomSid ?? undefined, roomName: doc.roomName ?? undefined } as EventDoc);
	};
	const roomMin = { sid: room._id, name: room.name };
	const roomFull = {
		...roomMin,
		empty_timeout: Math.round(room.config.emptyTimeoutMs / 1000),
		departure_timeout: Math.round(room.config.departureTimeoutMs / 1000),
		max_participants: room.config.maxParticipants,
		creation_time: unixSeconds(room.createdAt),
		creation_time_ms: unixMs(room.createdAt)
	};
	const tracksById = new Map(bundle.tracks.map((t) => [t._id, t]));

	push('ROOM_CREATED', room.createdAt, {}, { room: roomFull });

	if (room.closedBy === 'reconciler') {
		push('ROOM_ENDED', room.endedAt, {}, reconciledRoomEnded(roomMin, room.reconcilerReason ?? NODE_DEAD), {
			closed: room._id
		});
	} else {
		push('ROOM_ENDED', room.endedAt, {}, { room: roomFull, ...enumField('room_end_reason', roomEndReason(room)) });
	}

	for (const p of bundle.participants) {
		const ref = { participantSid: p._id, identity: p.identity };
		const info = participantInfo(p);
		push('PARTICIPANT_JOINED', p.joinedAt, ref, {
			room: roomMin,
			participant: info,
			client_info: clientInfo(p),
			client_meta: { ...(p.region === undefined ? {} : { region: p.region }), node: p.nodeId }
		});
		push('PARTICIPANT_ACTIVE', p.activeAt, ref, {
			room: roomMin,
			participant: { ...info, state: 'ACTIVE' },
			client_meta: {
				...(p.connectTimeMs === null ? {} : { client_connect_time: p.connectTimeMs }),
				...(p.connectionType === null ? {} : { connection_type: p.connectionType })
			}
		});

		for (const [index, at] of p.resumedAt.entries()) {
			push(
				'PARTICIPANT_RESUMED',
				at,
				ref,
				{ room: roomMin, participant: { ...info, state: 'ACTIVE' } },
				{ layer: index }
			);
		}

		if (p.closedBy === 'reconciler') {
			push(
				p.status === 'aborted' ? 'PARTICIPANT_CONNECTION_ABORTED' : 'PARTICIPANT_LEFT',
				p.leftAt,
				ref,
				reconciledParticipantClosed(roomMin, p, room.reconcilerReason ?? NODE_DEAD),
				{ closed: p._id }
			);
		} else {
			push(p.status === 'aborted' ? 'PARTICIPANT_CONNECTION_ABORTED' : 'PARTICIPANT_LEFT', p.leftAt, ref, {
				room: roomMin,
				participant: {
					...info,
					state: 'DISCONNECTED',
					...(p.isPublisher ? { is_publisher: true } : {}),
					...enumField('disconnect_reason', p.disconnectReason ?? 'UNKNOWN_REASON')
				}
			});
		}
	}

	for (const t of bundle.tracks) {
		const ref = { participantSid: t.participantSid, identity: t.identity, trackSid: t._id };
		const participant = { sid: t.participantSid, identity: t.identity };
		const { muted: _muted, ...requested } = trackInfo(t);
		push('TRACK_PUBLISH_REQUESTED', new Date(t.publishedAt.getTime() - 100), ref, {
			room: roomMin,
			participant,
			track: requested
		});
		push('TRACK_PUBLISHED', t.publishedAt, ref, { room: roomMin, participant, track: trackInfo(t) });

		for (const [index, change] of t.muteChanges.entries()) {
			push(
				change.muted ? 'TRACK_MUTED' : 'TRACK_UNMUTED',
				change.at,
				ref,
				{
					room: roomMin,
					participant: { sid: t.participantSid },
					track: { ...requested, ...(change.muted ? { muted: true } : {}) }
				},
				{ layer: index }
			);
		}

		// What the reconciler's cascade closed has no event of its own.
		if (t.closedBy === 'event') {
			push('TRACK_UNPUBLISHED', t.unpublishedAt, ref, {
				room: roomMin,
				participant: { sid: t.participantSid },
				track: trackInfo(t)
			});
		}

		// The final stats of each layer as the track closes.
		if (t.publishStats !== null && t.unpublishedAt !== null) {
			for (const layer of layerStats(t.publishStats)) {
				push(
					'TRACK_PUBLISH_STATS',
					t.unpublishedAt,
					ref,
					{
						room: roomMin,
						mime: t.mimeType,
						...(layer.layer === 0 ? {} : { video_layer: layer.layer }),
						rtp_stats: rtpStatsPayload(t.publishedAt, t.unpublishedAt, layer, t.publishStats)
					},
					{ layer: layer.layer }
				);
			}
		}
	}

	for (const s of bundle.subscriptions) {
		const ref = { participantSid: s.subscriberSid, identity: s.subscriberIdentity, trackSid: s.trackSid };
		const track = tracksById.get(s.trackSid);
		const participant = { sid: s.subscriberSid };

		if (s.status === 'failed') {
			push('TRACK_SUBSCRIBE_FAILED', s.subscribedAt, ref, {
				room: roomMin,
				participant,
				track: { sid: s.trackSid },
				error: s.error ?? 'could not find published track'
			});
		} else {
			push('TRACK_SUBSCRIBED', s.subscribedAt, ref, {
				room: roomMin,
				participant,
				track: track === undefined ? { sid: s.trackSid } : trackInfo(track),
				publisher: { sid: s.publisherSid, identity: s.publisherIdentity }
			});

			if (s.closedBy === 'event') {
				push('TRACK_UNSUBSCRIBED', s.unsubscribedAt, ref, {
					room: roomMin,
					participant,
					track: { sid: s.trackSid, ...(track === undefined ? {} : trackType(track)) }
				});
			}

			if (s.subscribeStats !== null && s.unsubscribedAt !== null) {
				const [layer] = layerStats(s.subscribeStats);

				if (layer !== undefined) {
					push('TRACK_SUBSCRIBE_STATS', s.unsubscribedAt, ref, {
						room: roomMin,
						...(track === undefined ? {} : { mime: track.mimeType }),
						rtp_stats: rtpStatsPayload(s.subscribedAt, s.unsubscribedAt, layer, s.subscribeStats)
					});
				}
			}
		}
	}

	for (const e of bundle.egresses) {
		// A web egress has no room: neither its events nor their payload name one.
		const ref = { egressId: e._id, roomSid: e.roomSid, roomName: e.roomName };
		const egress = egressInfo(e);

		push('EGRESS_STARTED', e.startedAt, ref, { egress: { ...egress, updated_at: unixNs(e.startedAt) } });

		for (const h of e.endedAt === null ? e.statusHistory.slice(1) : e.statusHistory.slice(1, -1)) {
			push('EGRESS_UPDATED', h.at, ref, {
				egress: { ...egress, ...egressStatus(h.status), updated_at: unixNs(h.at) }
			});
		}

		if (e.endedAt !== null && e.closedBy === 'reconciler') {
			push('EGRESS_ENDED', e.endedAt, ref, reconciledEgressEnded(e), { closed: e._id });
		} else if (e.endedAt !== null) {
			push('EGRESS_ENDED', e.endedAt, ref, {
				egress: {
					...egress,
					...egressStatus(e.status),
					ended_at: unixNs(e.endedAt),
					updated_at: unixNs(e.endedAt),
					...(e.error === null ? {} : { error: e.error }),
					...(e.errorCode === null ? {} : { error_code: e.errorCode }),
					...(e.retryCount === 0 ? {} : { retry_count: e.retryCount }),
					...(e.backupStorageUsed ? { backup_storage_used: true } : {}),
					...egressResults(e)
				}
			});
		}
	}

	// Ingress events carry no participant, and the state names its room only once the session publishes, so
	// INGRESS_CREATED, the buffering INGRESS_UPDATED and INGRESS_STARTED have no room SID.
	const noRoom = { roomSid: null };

	for (const i of bundle.ingresses) {
		push(
			'INGRESS_CREATED',
			i.createdAt,
			{ ...noRoom, ingressId: i._id },
			{ ingress: { ...ingressInfo(i), state: {} } }
		);
	}

	const ingressesById = new Map(bundle.ingresses.map((i) => [i._id, i]));

	for (const s of bundle.ingressSessions) {
		const ref = { ingressId: s.ingressId, ingressSessionId: s._id };
		const ingress = ingressesById.get(s.ingressId);
		const definition = ingress === undefined ? { ingress_id: s.ingressId } : ingressInfo(ingress);
		const media = {
			...(s.video === null
				? {}
				: {
						video: {
							mime_type: s.video.mimeType,
							average_bitrate: s.video.averageBitrate,
							width: s.video.width,
							height: s.video.height,
							framerate: s.video.framerate
						}
					}),
			...(s.audio === null
				? {}
				: {
						audio: {
							mime_type: s.audio.mimeType,
							average_bitrate: s.audio.averageBitrate,
							channels: s.audio.channels,
							sample_rate: s.audio.sampleRate
						}
					})
		};
		const started = { started_at: unixNs(s.startedAt), resource_id: s._id };
		push(
			'INGRESS_UPDATED',
			s.startedAt,
			{ ...ref, ...noRoom },
			{
				ingress: {
					...definition,
					state: { status: 'ENDPOINT_BUFFERING', ...started, updated_at: unixNs(s.startedAt) }
				}
			}
		);

		if (s.status === 'buffering') {
			continue;
		}

		const { publishedAt } = s;

		if (publishedAt !== null) {
			push(
				'INGRESS_STARTED',
				publishedAt,
				{ ...ref, ...noRoom },
				{
					ingress: {
						...definition,
						state: { status: 'ENDPOINT_PUBLISHING', ...media, ...started, updated_at: unixNs(publishedAt) }
					}
				}
			);
		}

		if (s.endedAt !== null && s.closedBy === 'reconciler') {
			push('INGRESS_ENDED', s.endedAt, ref, reconciledIngressEnded(s), { closed: s._id });
		} else if (s.endedAt !== null) {
			push('INGRESS_ENDED', s.endedAt, ref, {
				ingress: {
					...definition,
					state: {
						...enumField('status', INGRESS_STATES[s.status]),
						...(s.error === null ? {} : { error: s.error }),
						...media,
						...(s.roomSid === null ? {} : { room_id: s.roomSid }),
						...started,
						ended_at: unixNs(s.endedAt),
						updated_at: unixNs(s.endedAt)
					}
				}
			});
		}
	}

	// The server sends the definition with the state of its last session, ended before the deletion, so the writer
	// stores the room and the session of that state on the event; an ingress never used names no room.
	for (const i of bundle.ingresses) {
		const last = bundle.ingressSessions.filter((s) => s.ingressId === i._id).at(-1);
		const ended = last === undefined || last.endedAt === null ? undefined : { ...last, endedAt: last.endedAt };
		push(
			'INGRESS_DELETED',
			i.deletedAt,
			ended === undefined ? { ...noRoom, ingressId: i._id } : { ingressId: i._id, ingressSessionId: ended._id },
			{
				ingress: {
					...ingressInfo(i),
					state:
						ended === undefined
							? {}
							: {
									...(ended.status === 'error' ? enumField('status', INGRESS_STATES.error) : {}),
									...(ended.error === null ? {} : { error: ended.error }),
									...(ended.roomSid === null ? {} : { room_id: ended.roomSid }),
									started_at: unixNs(ended.startedAt),
									ended_at: unixNs(ended.endedAt),
									updated_at: unixNs(ended.endedAt),
									resource_id: ended._id
								}
				}
			}
		);
	}
}

/** Reason and disconnect reason of the reconciler's synthetic close events. */
export const RECONCILED = 'RECONCILED';
/** Reasons of the reconciler's closures in their synthetic events. */
export const NODE_DEAD = 'node-dead';
/** An egress or ingress session the reconciler closes with its room. */
const ROOM_CLOSED_NODE_DEAD = 'room-closed-node-dead';

/*
 * The reconciler's synthetic close events, shared by the derivation of a room and the restart on kept data, which
 * builds them from stored documents (their absent fields omitted rather than null).
 */

/** The `_id` of the synthetic event that closes an entity, keyed by that entity as the writer keys it. */
export function syntheticEventId(closed: string): string {
	return `AE_SYN_${closed}`;
}

/** The payload of a synthetic `ROOM_ENDED`. */
export function reconciledRoomEnded(room: { sid: unknown; name: unknown }, reason: string): Record<string, unknown> {
	return { room, room_end_reason: RECONCILED, reconciler: { reason } };
}

/** The payload of a synthetic `PARTICIPANT_LEFT` or `PARTICIPANT_CONNECTION_ABORTED`. */
export function reconciledParticipantClosed(
	room: { sid: unknown; name: unknown },
	participant: { _id: unknown; identity?: unknown },
	reason: string
): Record<string, unknown> {
	return {
		room,
		participant: { sid: participant._id, identity: participant.identity, disconnect_reason: RECONCILED },
		reconciler: { reason }
	};
}

/** The payload of the synthetic `EGRESS_ENDED` of an egress the reconciler closed with its room. */
export function reconciledEgressEnded(e: {
	_id: unknown;
	roomSid?: unknown;
	roomName?: unknown;
	error: unknown;
}): Record<string, unknown> {
	return {
		egress: {
			egress_id: e._id,
			...present('room_id', e.roomSid),
			...present('room_name', e.roomName),
			status: 'EGRESS_FAILED',
			error: e.error
		},
		reconciler: { reason: ROOM_CLOSED_NODE_DEAD }
	};
}

/** The payload of the synthetic `INGRESS_ENDED` of an ingress session the reconciler closed with its room. */
export function reconciledIngressEnded(s: {
	_id: unknown;
	ingressId?: unknown;
	roomName?: unknown;
	roomSid?: unknown;
	error: unknown;
}): Record<string, unknown> {
	return {
		ingress: {
			ingress_id: s.ingressId,
			room_name: s.roomName,
			state: { status: 'ENDPOINT_ERROR', error: s.error, ...present('room_id', s.roomSid), resource_id: s._id }
		},
		reconciler: { reason: ROOM_CLOSED_NODE_DEAD }
	};
}

/** A field that a null or absent value leaves out. */
function present(name: string, value: unknown): Record<string, unknown> {
	return value === null || value === undefined ? {} : { [name]: value };
}

/** Protojson names of the ingress session states; the zero value `ENDPOINT_INACTIVE` is never written. */
const INGRESS_STATES: Record<IngressSessionDoc['status'], string> = {
	inactive: 'ENDPOINT_INACTIVE',
	buffering: 'ENDPOINT_BUFFERING',
	publishing: 'ENDPOINT_PUBLISHING',
	error: 'ENDPOINT_ERROR',
	complete: 'ENDPOINT_COMPLETE'
};

/** Protojson zero values, which the writer's codec omits. */
const ZERO_ENUMS = new Set([
	'STANDARD',
	'AUDIO',
	'LOW',
	'ROOM_END_UNKNOWN',
	'UNKNOWN_REASON',
	'EGRESS_STARTING',
	'ENDPOINT_INACTIVE'
]);

/** `{ [name]: value }`, or nothing when the value is absent: the driver would store `undefined` as `null`. */
function defined(name: string, value: string | undefined): Record<string, string> {
	return value === undefined ? {} : { [name]: value };
}

function enumField(name: string, value: string): Record<string, string> {
	return ZERO_ENUMS.has(value) ? {} : { [name]: value };
}

function roomEndReason(room: RoomBundle['room']): string {
	return `ROOM_END_${room.endReason ?? 'UNKNOWN'}`;
}

function unixSeconds(date: Date): Long {
	return int64(Math.floor(date.getTime() / 1000));
}

function unixMs(date: Date): Long {
	return int64(date.getTime());
}

function unixNs(date: Date): Long {
	return int64(date.getTime()).multiply(1_000_000);
}

function participantInfo(p: ParticipantDoc): Record<string, unknown> {
	return {
		sid: p._id,
		identity: p.identity,
		...(p.name === '' ? {} : { name: p.name }),
		...enumField('kind', p.kind),
		...(p.kindDetails === undefined || p.kindDetails.length === 0 ? {} : { kind_details: p.kindDetails }),
		joined_at: unixSeconds(p.joinedAt),
		joined_at_ms: unixMs(p.joinedAt),
		permission: {
			...(p.permission.canSubscribe ? { can_subscribe: true } : {}),
			...(p.permission.canPublish ? { can_publish: true } : {}),
			...(p.permission.canPublishData ? { can_publish_data: true } : {}),
			...(p.permission.hidden ? { hidden: true } : {})
		},
		...(p.region === undefined ? {} : { region: p.region })
	};
}

function clientInfo(p: ParticipantDoc): Record<string, unknown> {
	const c = p.client;
	const fields: [string, string | undefined][] = [
		['sdk', c.sdk],
		['version', c.version],
		['os', c.os],
		['os_version', c.osVersion],
		['browser', c.browser],
		['browser_version', c.browserVersion],
		['device_model', c.deviceModel],
		['network', c.network]
	];

	return Object.fromEntries(fields.filter(([, value]) => value !== undefined && value !== ''));
}

function trackType(t: TrackDoc): Record<string, string> {
	return enumField('type', t.type);
}

function trackLayers(layers: TrackDoc['codecs'][number]['layers']): Record<string, unknown>[] {
	return layers.map((l) => ({
		...enumField('quality', l.quality),
		width: l.width,
		height: l.height,
		bitrate: l.bitrate
	}));
}

/**
 * The track info of the publication, the state it was published in: a track's mute toggles come in pairs, so a closed
 * track ends in it, and a track muted for now still reads as published.
 */
function trackInfo(t: TrackDoc): Record<string, unknown> {
	const layers = t.codecs[0]?.layers ?? [];
	const [toggle] = t.muteChanges;
	const muted = toggle === undefined ? t.muted : !toggle.muted;

	return {
		sid: t._id,
		...trackType(t),
		name: t.name,
		...(muted ? { muted: true } : {}),
		...(t.width > 0 ? { width: t.width, height: t.height } : {}),
		...(t.simulcast ? { simulcast: true } : {}),
		source: t.source,
		mime_type: t.mimeType,
		...(layers.length === 0 ? {} : { layers: trackLayers(layers) }),
		codecs: t.codecs.map((c) => ({
			mime_type: c.mimeType,
			...(c.layers.length === 0 ? {} : { layers: trackLayers(c.layers) })
		})),
		...(t.encryption === 'GCM' ? { encryption: 'GCM' } : {})
	};
}

/** The `rtp_stats` of a final stats event, as protojson: the zero values left out, 64-bit bytes. */
function rtpStatsPayload(
	start: Date,
	end: Date,
	layer: LayerStats,
	stats: { jitterMaxMs: number; rttMaxMs: number }
): Record<string, unknown> {
	const seconds = Math.max(0.001, (end.getTime() - start.getTime()) / 1000);
	const nonZero = (name: string, value: number): Record<string, number> => (value === 0 ? {} : { [name]: value });
	const sent = layer.packets + layer.packetsLost;

	return {
		start_time: start,
		end_time: end,
		duration: seconds,
		...nonZero('packets', layer.packets),
		...nonZero('packet_rate', Math.round((layer.packets / seconds) * 100) / 100),
		bytes: int64(layer.bytes),
		...nonZero('bitrate', Math.round(((layer.bytes * 8) / seconds) * 100) / 100),
		...nonZero('packets_lost', layer.packetsLost),
		...nonZero('packet_loss_rate', Math.round((layer.packetsLost / seconds) * 1000) / 1000),
		...nonZero('packet_loss_percentage', sent === 0 ? 0 : Math.round((layer.packetsLost / sent) * 10_000) / 100),
		...nonZero('jitter_max', Math.round(stats.jitterMaxMs * 1000)),
		...nonZero('nacks', layer.nacks),
		...nonZero('plis', layer.plis),
		...nonZero('firs', layer.firs),
		...nonZero('rtt_max', stats.rttMaxMs)
	};
}

function egressStatus(status: EgressDoc['status']): Record<string, string> {
	return enumField('status', `EGRESS_${status.toUpperCase()}`);
}

/**
 * The request of an egress as the writer stores it in `rawRequest` and in its events: the set member of the oneof under
 * its name.
 */
export function egressRawRequest(e: EgressDoc): Record<string, unknown> {
	const r = e.request as Partial<
		Record<'participantIdentity' | 'trackId' | 'videoTrackId' | 'audioTrackId', string>
	> & {
		preset?: string;
		layout?: string;
	};
	const options = { options: { preset: r.preset ?? 'H264_720P_30' } };
	const kinds = (e.request.outputs ?? []) as readonly string[];
	const folder = e.roomName ?? 'web';
	const outputs = {
		...(kinds.includes('file') ? { file_outputs: [{ file_type: 'MP4', filepath: `${folder}-${e._id}.mp4` }] } : {}),
		...(kinds.includes('stream')
			? { stream_outputs: [{ protocol: 'RTMP', urls: ['rtmps://stream.example.com/live/***'] }] }
			: {}),
		...(kinds.includes('segments') ? { segment_outputs: [{ playlist_name: `${e._id}.m3u8` }] } : {}),
		...(kinds.includes('images') ? { image_outputs: [{ filename_prefix: `${folder}/${e._id}/thumbnail` }] } : {})
	};

	switch (e.type) {
		case 'room_composite':
			return { room_composite: { room_name: e.roomName, layout: r.layout ?? 'grid', ...options, ...outputs } };
		case 'web':
			return { web: { url: 'https://app.example.com/***', ...options, ...outputs } };
		case 'participant':
			return {
				participant: {
					room_name: e.roomName,
					...defined('identity', r.participantIdentity),
					...options,
					...outputs
				}
			};
		case 'track_composite':
			return {
				track_composite: {
					room_name: e.roomName,
					...defined('audio_track_id', r.audioTrackId),
					...defined('video_track_id', r.videoTrackId),
					...options,
					...outputs
				}
			};
		case 'track':
			return {
				track: {
					room_name: e.roomName,
					...defined('track_id', r.trackId),
					...(kinds.includes('file') ? { file: { filepath: `${folder}-${e._id}.ogg` } } : {}),
					...(kinds.includes('stream') ? { websocket_url: 'wss://stream.example.com/***' } : {})
				}
			};
	}
}

function egressInfo(e: EgressDoc): Record<string, unknown> {
	return {
		egress_id: e._id,
		...(e.roomSid === null ? {} : { room_id: e.roomSid }),
		...(e.roomName === null ? {} : { room_name: e.roomName }),
		...(e.sourceType === 'sdk' ? { source_type: 'EGRESS_SOURCE_TYPE_SDK' } : {}),
		started_at: unixNs(e.startedAt),
		request: egressRawRequest(e)
	};
}

function egressResults(e: EgressDoc): Record<string, unknown> {
	const files: Record<string, unknown>[] = [];
	const streams: Record<string, unknown>[] = [];
	const segments: Record<string, unknown>[] = [];
	const images: Record<string, unknown>[] = [];

	for (const o of e.outputs) {
		const times = {
			...(o.startedAt === undefined ? {} : { started_at: unixNs(o.startedAt) }),
			...(o.endedAt === undefined ? {} : { ended_at: unixNs(o.endedAt) }),
			...(o.durationMs === undefined ? {} : { duration: int64(o.durationMs).multiply(1_000_000) })
		};
		const size = o.size === undefined ? {} : { size: o.size };

		if (o.kind === 'file') {
			files.push({ ...defined('filename', o.filename), ...times, ...size, ...defined('location', o.location) });
		} else if (o.kind === 'stream') {
			streams.push({
				...defined('url', o.url),
				// ACTIVE is the zero value of the stream status, which protojson omits.
				...(o.status === 'ACTIVE' ? {} : defined('status', o.status)),
				...defined('error', o.error),
				...times
			});
		} else if (o.kind === 'segments') {
			segments.push({
				...defined('playlist_name', o.playlistName),
				...defined('playlist_location', o.location),
				...times,
				...size
			});
		} else {
			images.push({ ...defined('filename_prefix', o.filenamePrefix), ...times });
		}
	}

	return {
		...(files.length === 0 ? {} : { file_results: files }),
		...(streams.length === 0 ? {} : { stream_results: streams }),
		...(segments.length === 0 ? {} : { segment_results: segments }),
		...(images.length === 0 ? {} : { image_results: images })
	};
}

function ingressInfo(i: IngressDoc): Record<string, unknown> {
	return {
		ingress_id: i._id,
		name: i.name,
		url: i.url,
		...(i.inputType === 'rtmp' ? {} : { input_type: `${i.inputType.toUpperCase()}_INPUT` }),
		room_name: i.roomName,
		participant_identity: i.participantIdentity,
		participant_name: i.participantName,
		...(i.reusable ? { reusable: true } : {}),
		...(i.enabled ? { enabled: true } : {}),
		...(i.enableTranscoding ? { enable_transcoding: true } : {})
	};
}

/** The `track_stats` documents inside the stats window: the samples `applyStats` summed, as the writer stores them. */
export function deriveStats(
	bundle: RoomBundle,
	windows: DeriveWindows,
	engine: Engine,
	emit: (doc: StatsDoc) => void
): void {
	if (bundle.room.mediaStats === false) {
		return;
	}

	const media = new RoomMedia(bundle, engine, windows.now);
	const nodeId = bundle.room.nodeId;

	for (const p of bundle.participants) {
		for (const ts of media.flushes(p)) {
			if (ts < windows.statsFrom) {
				continue;
			}

			for (const doc of statsDocuments(media.samples(p, ts), windows.statsMode)) {
				emit({
					ts: new Date(ts),
					meta: {
						roomSid: p.roomSid,
						participantSid: p._id,
						...(doc.trackSid === undefined ? {} : { trackSid: doc.trackSid }),
						kind: doc.kind,
						nodeId
					},
					score: doc.score,
					minScore: doc.minScore,
					medianScore: doc.medianScore,
					bytes: int64(doc.bytes),
					packets: doc.packets,
					packetsLost: doc.packetsLost,
					rttMs: doc.rttMs,
					jitterMs: doc.jitterMs,
					nacks: doc.nacks,
					plis: doc.plis,
					firs: doc.firs,
					layers: doc.layers.map((l) => ({ layer: l.layer, bytes: int64(l.bytes), packets: l.packets })),
					...(doc.mimeType === undefined ? {} : { mimeType: doc.mimeType })
				});
			}
		}
	}
}

type Counter = Record<string, number>;

/** Media statistics marks of a rollup bucket, as the writer sets them: only ever `true`. */
interface MediaStatsMarks {
	reported?: true;
	missing?: true;
}

/** Most entities active at once in a bucket, as the server's aggregator samples them. */
interface Peaks {
	peakActive?: number;
}

const GLOBAL = 'global';

interface Bucket {
	mediaStats: MediaStatsMarks;
	rooms: Peaks & {
		created: number;
		ended: number;
		endedByReason: Counter;
		participantsSum?: number;
		durationMsSum?: number;
		byTopology?: Counter;
		recorded?: number;
		bySize?: Counter;
	};
	participants: Peaks & {
		joined: number;
		active: number;
		aborted: number;
		left: number;
		byKind: Counter;
		bySdk: Counter;
		byConnectionType: Counter;
		byOs: Counter;
		byBrowser: Counter;
		disconnectReasons: Counter;
		connectTimeSumMs: number;
		connectTimeCount: number;
		minutes: number;
	};
	tracks: { published: number; subscribed: number; subscribeFailed: number };
	egress: Peaks & { started: number; endedByStatus: Counter; byType: Counter; durationMs: number };
	ingress: Peaks & { sessionsStarted: number; sessionsEnded: number; byInputType: Counter; durationMs: number };
	bytes: { up: number; down: number };
	quality: { scoreSum: number; scoreCount: number; poor: number; lost: number };
	/** Only once an API call was counted, as the writer increments them. */
	apiCalls?: { total: number; byMethod: Counter };
	apiErrors?: { total: number; byMethod: Counter };
	identities?: Set<string>;
}

interface FiveMinuteBucket {
	mediaStats: MediaStatsMarks;
	rooms: Peaks & { created: number; ended: number };
	participants: Peaks & { connected: number; joined: number; active: number; left: number; aborted: number };
	egress: Peaks & { started: number; ended: number };
	bytes: { up: number; down: number };
	quality: { scoreSum: number; scoreCount: number; poor: number; lost: number };
}

/** A rollup document only the aggregator's samples wrote: the peaks, and the unique identities of a day. */
export interface SampledRollupDoc {
	_id: string;
	scope: string;
	bucket: Date;
	rooms: Peaks;
	participants: Peaks;
	/** Global documents only, as every egress and ingress figure. */
	egress?: Peaks;
	/** Global hourly and daily documents only. */
	ingress?: Peaks;
	uniqueIdentities?: number;
}

export type RollupDoc = CountedRollupDoc | SampledRollupDoc;

export interface CountedRollupDoc {
	_id: string;
	scope: string;
	bucket: Date;
	rooms: Bucket['rooms'];
	participants: Bucket['participants'];
	tracks: Bucket['tracks'];
	/** Global documents only: the events do not name the media node that runs an egress or ingress session. */
	egress?: Bucket['egress'];
	ingress?: Bucket['ingress'];
	bytes: { up: Long; down: Long };
	quality: Bucket['quality'];
	apiCalls?: Bucket['apiCalls'];
	apiErrors?: Bucket['apiErrors'];
	mediaStats: MediaStatsMarks;
	uniqueIdentities?: number;
}

export interface FiveMinuteRollupDoc extends Omit<FiveMinuteBucket, 'bytes' | 'egress'> {
	_id: string;
	scope: string;
	bucket: Date;
	/** Global documents only. */
	egress?: FiveMinuteBucket['egress'];
	bytes: { up: Long; down: Long };
}

/** Rollups beyond the global hourly and daily documents. */
export interface RollupOptions {
	/** `analytics_5min` documents inside the 5-minute rollup window. */
	fiveMinute: boolean;
	/** `node:<media node label>` documents beside `global` in every rollup collection (needs labelled nodes). */
	nodes: boolean;
	/**
	 * `rooms.participantsSum` and `rooms.durationMsSum` at room end, and the topology, recording and size range counters
	 * of the room.
	 */
	roomSums: boolean;
}

export const BASE_ROLLUPS: RollupOptions = { fiveMinute: false, nodes: false, roomSums: false };

/** A server of the deployment as the rollups see it: the API calls it answers count in its scopes, with its mark. */
export type RollupServer = Pick<Server, 'nodeId' | 'mediaNode' | 'firstSeenAt' | 'end' | 'mediaStats'>;

const FIVE_MINUTES = 300_000;

type Update = (bucket: Bucket, daily: boolean) => void;
type FiveMinuteUpdate = (bucket: FiveMinuteBucket) => void;

/** Start and end (ms) of the rooms or sessions of a scope; an open one ends at infinity. */
interface Spans {
	starts: number[];
	ends: number[];
}

/** Running count of the spans active at increasing instants: started at or before it and not ended. */
function activeCounter(spans: Spans | undefined): (time: number) => number {
	const starts = [...(spans?.starts ?? [])].sort((a, b) => a - b);
	const ends = [...(spans?.ends ?? [])].sort((a, b) => a - b);
	let started = 0;
	let ended = 0;

	return (time) => {
		while (started < starts.length && (starts[started] ?? 0) <= time) {
			started += 1;
		}

		while (ended < ends.length && (ends[ended] ?? 0) <= time) {
			ended += 1;
		}

		return Math.max(0, started - ended);
	};
}

/** Entities active at once at a sample; egress and ingress are only sampled in the global scope. */
interface Sample {
	rooms: number;
	sessions: number;
	egress?: number;
	ingress?: number;
}

function keepPeak(peaks: Peaks, value: number): void {
	peaks.peakActive = Math.max(peaks.peakActive ?? 0, value);
}

function keepPeaks(
	bucket: { rooms: Peaks; participants: Peaks; egress: Peaks; ingress?: Peaks },
	sample: Sample
): void {
	keepPeak(bucket.rooms, sample.rooms);
	keepPeak(bucket.participants, sample.sessions);

	if (sample.egress !== undefined) {
		keepPeak(bucket.egress, sample.egress);
	}

	if (sample.ingress !== undefined && bucket.ingress !== undefined) {
		keepPeak(bucket.ingress, sample.ingress);
	}
}

/** Accumulates the hourly, daily and (optionally) five-minute rollups of every bundle it receives. */
export class Rollups {
	private readonly hourly = new Map<string, Bucket>();
	private readonly daily = new Map<string, Bucket>();
	private readonly fiveMinute = new Map<string, FiveMinuteBucket>();
	private readonly activeRooms = new Map<string, Spans>();
	private readonly activeSessions = new Map<string, Spans>();
	private readonly activeEgress: Spans = { starts: [], ends: [] };
	private readonly activeIngress: Spans = { starts: [], ends: [] };
	private scopes: string[] = [GLOBAL];
	/** Mark of the bundle being added: its room's server reports media statistics or not. */
	private mark: keyof MediaStatsMarks = 'reported';
	private fiveMinuteFrom = Number.POSITIVE_INFINITY;

	/** `servers`: the servers of the deployment, which answer the API calls of the rooms. */
	constructor(
		private readonly options: RollupOptions,
		private readonly servers: readonly RollupServer[]
	) {}

	add(bundle: RoomBundle, windows: DeriveWindows): void {
		const { room } = bundle;

		this.scopes = this.scopesOf(room.mediaNode);
		this.mark = room.mediaStats === false ? 'missing' : 'reported';
		this.fiveMinuteFrom = windows.fiveMinuteFrom;
		this.span(this.activeRooms, room.mediaNode, room.createdAt, room.endedAt);
		this.at(
			room.createdAt,
			(b) => {
				b.rooms.created += 1;
			},
			(f) => {
				f.rooms.created += 1;
			}
		);
		this.at(
			room.endedAt,
			(b) => {
				b.rooms.ended += 1;
				inc(b.rooms.endedByReason, room.endReason ?? 'UNKNOWN');

				if (this.options.roomSums) {
					b.rooms.participantsSum = (b.rooms.participantsSum ?? 0) + bundle.room.participants.sessions;
					b.rooms.durationMsSum = (b.rooms.durationMsSum ?? 0) + (room.durationMs ?? 0);
					countRoomClass(b, room);
				}
			},
			(f) => {
				f.rooms.ended += 1;
			}
		);

		for (const p of bundle.participants) {
			this.addParticipant(p, bundle);
		}

		for (const t of bundle.tracks) {
			this.at(t.publishedAt, (b) => {
				b.tracks.published += 1;
			});
		}

		for (const s of bundle.subscriptions) {
			this.at(s.subscribedAt, (b) => {
				if (s.status === 'failed') {
					b.tracks.subscribeFailed += 1;
				} else {
					b.tracks.subscribed += 1;
				}
			});
		}

		// Egress and ingress are counted in the global scope only, as the writer does.
		this.scopes = [GLOBAL];

		for (const e of bundle.egresses) {
			addSpan(this.activeEgress, e.startedAt, e.endedAt);
			this.at(
				e.startedAt,
				(b) => {
					b.egress.started += 1;
					inc(b.egress.byType, e.type);
				},
				(f) => {
					f.egress.started += 1;
				}
			);
			this.at(
				e.endedAt,
				(b) => {
					inc(b.egress.endedByStatus, e.status);
					b.egress.durationMs += e.durationMs ?? 0;
				},
				(f) => {
					f.egress.ended += 1;
				}
			);
		}

		for (const s of bundle.ingressSessions) {
			addSpan(this.activeIngress, s.startedAt, s.endedAt);

			// INGRESS_STARTED counts a session once it publishes; one still buffering has not started.
			if (s.status !== 'buffering') {
				this.at(s.startedAt, (b) => {
					b.ingress.sessionsStarted += 1;
					inc(b.ingress.byInputType, s.inputType);
				});
			}

			this.at(s.endedAt, (b) => {
				b.ingress.sessionsEnded += 1;
				b.ingress.durationMs += s.durationMs ?? 0;
			});
		}

		// API calls go to the scopes of the server that answered them, with its mark: the room's while it runs, otherwise
		// the first server of the deployment running at the call (an ingress may be created days before its room's
		// server starts or deleted days after it stops). A call while no server runs is answered by none.
		for (const call of bundle.apiCalls) {
			const server = this.answering(room.nodeId, call.at.getTime());

			if (server === undefined) {
				continue;
			}

			this.scopes = this.scopesOf(server.mediaNode);
			this.mark = server.mediaStats ? 'reported' : 'missing';
			this.at(call.at, (b) => {
				b.apiCalls ??= { total: 0, byMethod: {} };
				b.apiCalls.total += 1;
				inc(b.apiCalls.byMethod, call.method);

				if (call.error) {
					b.apiErrors ??= { total: 0, byMethod: {} };
					b.apiErrors.total += 1;
					inc(b.apiErrors.byMethod, call.method);
				}
			});
		}
	}

	/**
	 * Samples every minute from `from` to `windows.now` the rooms and STANDARD sessions active in each scope, and the
	 * egresses and ingress sessions in the global one, and keeps the largest of each bucket as its peaks, as the
	 * server's aggregator does: in the global documents of every bucket, and in those of a media node label while it
	 * holds an active room or session or one of its `alive` spans covers the minute. Documents without a sample get
	 * peaks of 0.
	 */
	samplePeaks(
		windows: DeriveWindows,
		from: number,
		alive: ReadonlyMap<string, readonly (readonly [number, number])[]>
	): void {
		const scopes = new Set([GLOBAL, ...this.activeRooms.keys(), ...this.activeSessions.keys()]);

		if (this.options.nodes) {
			for (const label of alive.keys()) {
				scopes.add(`node:${label}`);
			}
		}

		for (const scope of scopes) {
			const global = scope === GLOBAL;
			const rooms = activeCounter(this.activeRooms.get(scope));
			const sessions = activeCounter(this.activeSessions.get(scope));
			const egress = activeCounter(global ? this.activeEgress : undefined);
			const ingress = activeCounter(global ? this.activeIngress : undefined);
			const spans = global ? undefined : (alive.get(scope.slice('node:'.length)) ?? []);

			for (let time = Math.ceil(from / MINUTE) * MINUTE; time <= windows.now; time += MINUTE) {
				const sample: Sample = { rooms: rooms(time), sessions: sessions(time) };

				if (global) {
					sample.egress = egress(time);
					sample.ingress = ingress(time);
				}

				const sampled =
					spans === undefined ||
					sample.rooms > 0 ||
					sample.sessions > 0 ||
					spans.some(([start, end]) => start <= time && time <= end);

				if (!sampled) {
					continue;
				}

				keepPeaks(
					getOrCreate(this.hourly, scope, Math.floor(time / HOUR) * HOUR, this.options.roomSums),
					sample
				);
				keepPeaks(getOrCreate(this.daily, scope, Math.floor(time / DAY) * DAY, this.options.roomSums), sample);

				if (this.options.fiveMinute && time >= windows.fiveMinuteFrom) {
					keepPeaks(this.fiveMinuteBucket(scope, Math.floor(time / FIVE_MINUTES) * FIVE_MINUTES), sample);
				}
			}
		}

		for (const map of [this.hourly, this.daily, this.fiveMinute]) {
			for (const [key, bucket] of map) {
				const zero = key.startsWith(`${GLOBAL}|`) ? { egress: 0, ingress: 0 } : {};

				keepPeaks(bucket, { rooms: 0, sessions: 0, ...zero });
			}
		}
	}

	/**
	 * The counters of every bucket, as dotted paths, and its media statistics marks: what the writer's increments of
	 * the bundles added so far sum to. Peaks and unique identities are the aggregator's, not counters.
	 */
	counters(): RollupCounters[] {
		const entries = (
			collection: RollupCounters['collection'],
			map: Map<string, Bucket | FiveMinuteBucket>
		): RollupCounters[] =>
			sortedEntries(map).map(([scope, bucket, b]) => {
				const date = new Date(bucket);
				const values: Record<string, number> = {};

				for (const [key, value] of Object.entries(b)) {
					if (key !== 'mediaStats' && key !== 'identities' && (scope === GLOBAL || !GLOBAL_ONLY.has(key))) {
						flatten(values, key, value);
					}
				}

				return {
					collection,
					_id: `${scope}:${date.toISOString().replace('.000Z', 'Z')}`,
					scope,
					bucket: date,
					values,
					marks: { ...b.mediaStats }
				};
			});

		return [
			...entries('analytics_hourly', this.hourly),
			...entries('analytics_daily', this.daily),
			...entries('analytics_5min', this.fiveMinute)
		];
	}

	hourlyDocs(): RollupDoc[] {
		return sortedEntries(this.hourly).map(([scope, bucket, b]) => toDoc(scope, bucket, b, false));
	}

	dailyDocs(): RollupDoc[] {
		return sortedEntries(this.daily).map(([scope, bucket, b]) => toDoc(scope, bucket, b, true));
	}

	fiveMinuteDocs(): (FiveMinuteRollupDoc | SampledRollupDoc)[] {
		return sortedEntries(this.fiveMinute).map(([scope, bucket, b]) => {
			const date = new Date(bucket);
			const _id = `${scope}:${date.toISOString().replace('.000Z', 'Z')}`;

			if (sampledOnly(b)) {
				return { _id, scope, bucket: date, ...peaksOf(scope, b) };
			}

			const { egress, ...counters } = b;

			return {
				_id,
				scope,
				bucket: date,
				...counters,
				...(scope === GLOBAL ? { egress } : {}),
				bytes: { up: int64(b.bytes.up), down: int64(b.bytes.down) },
				quality: { ...b.quality, scoreSum: round2(b.quality.scoreSum) }
			};
		});
	}

	/** The scopes of a media node label: the global one, and the label's with node rollups. */
	private scopesOf(mediaNode: string | undefined): string[] {
		return this.options.nodes && mediaNode !== undefined ? [GLOBAL, `node:${mediaNode}`] : [GLOBAL];
	}

	/** The server that answers an API call at `at`: the room's server while it runs, otherwise the first one running. */
	private answering(nodeId: string, at: number): RollupServer | undefined {
		const running = (server: RollupServer) =>
			server.firstSeenAt <= at && (server.end === undefined || at < server.end.at);
		const own = this.servers.find((server) => server.nodeId === nodeId);

		return own !== undefined && running(own) ? own : this.servers.find(running);
	}

	/** Records an entity active from `start` until `end` (open without one) in the global and `mediaNode` scopes. */
	private span(target: Map<string, Spans>, mediaNode: string | undefined, start: Date, end: Date | null): void {
		for (const scope of this.scopesOf(mediaNode)) {
			let spans = target.get(scope);

			if (spans === undefined) {
				spans = { starts: [], ends: [] };
				target.set(scope, spans);
			}

			addSpan(spans, start, end);
		}
	}

	private addParticipant(p: ParticipantDoc, bundle: RoomBundle): void {
		if (p.kind !== 'STANDARD') {
			this.at(p.joinedAt, (b) => {
				inc(b.participants.byKind, p.kind);
			});
			this.addTraffic(p, bundle);

			return;
		}

		this.at(
			p.joinedAt,
			(b, daily) => {
				b.participants.joined += 1;
				inc(b.participants.byKind, p.kind);
				inc(b.participants.bySdk, p.client.sdk || 'UNKNOWN');
				inc(b.participants.byOs, p.client.os || 'UNKNOWN');
				inc(b.participants.byBrowser, browserKey(p.client.browser ?? ''));

				if (daily) {
					(b.identities ??= new Set()).add(p.identity);
				}
			},
			(f) => {
				f.participants.joined += 1;
			}
		);

		if (p.activeAt !== null) {
			this.span(this.activeSessions, p.mediaNode, p.activeAt, p.leftAt);
		}

		this.at(
			p.activeAt,
			(b) => {
				b.participants.active += 1;
				inc(b.participants.byConnectionType, p.connectionType ?? 'UNKNOWN');
				b.participants.connectTimeSumMs += p.connectTimeMs ?? 0;
				b.participants.connectTimeCount += 1;
			},
			(f) => {
				f.participants.active += 1;
			}
		);
		this.at(
			p.leftAt,
			(b) => {
				if (p.status === 'aborted') {
					b.participants.aborted += 1;
				} else {
					b.participants.left += 1;
					b.participants.minutes += (p.durationMs ?? 0) / 60_000;
				}

				inc(b.participants.disconnectReasons, p.disconnectReason ?? 'UNKNOWN');
			},
			(f) => {
				if (p.status === 'aborted') {
					f.participants.aborted += 1;
				} else {
					f.participants.left += 1;
				}
			}
		);

		this.addTraffic(p, bundle);
	}

	/**
	 * Bytes and quality of every kind, as `track_stats` carries no participant kind: each flush of the participant
	 * counts its documents' bytes and scores in its hour, day and five minutes, and the participant as connected.
	 */
	private addTraffic(p: ParticipantDoc, bundle: RoomBundle): void {
		const addQuality = (quality: Bucket['quality'], scores: readonly number[]) => {
			for (const score of scores) {
				quality.scoreSum += score;
				quality.scoreCount += 1;
				quality.poor += score < POOR_SCORE ? 1 : 0;
				quality.lost += score < LOST_SCORE ? 1 : 0;
			}
		};
		const connected = new Set<number>();

		for (const flush of bundle.traffic?.get(p._id) ?? []) {
			this.at(new Date(flush.ts), (b) => {
				b.bytes.up += flush.up;
				b.bytes.down += flush.down;
				addQuality(b.quality, flush.scores);
			});
			const slot = Math.floor(flush.ts / FIVE_MINUTES) * FIVE_MINUTES;
			const first = !connected.has(slot);
			connected.add(slot);
			this.atFiveMinutes(flush.ts, (f) => {
				f.participants.connected += first ? 1 : 0;
				f.bytes.up += flush.up;
				f.bytes.down += flush.down;
				addQuality(f.quality, flush.scores);
			});
		}
	}

	private at(ts: Date | null, update: Update, fiveMinute?: FiveMinuteUpdate): void {
		if (ts === null) {
			return;
		}

		const ms = ts.getTime();

		for (const scope of this.scopes) {
			const hourly = getOrCreate(this.hourly, scope, Math.floor(ms / HOUR) * HOUR, this.options.roomSums);
			const daily = getOrCreate(this.daily, scope, Math.floor(ms / DAY) * DAY, this.options.roomSums);

			hourly.mediaStats[this.mark] = true;
			daily.mediaStats[this.mark] = true;
			update(hourly, false);
			update(daily, true);
		}

		if (fiveMinute !== undefined) {
			this.atFiveMinutes(ms, fiveMinute);
		}
	}

	private atFiveMinutes(ms: number, update: FiveMinuteUpdate): void {
		if (!this.options.fiveMinute || ms < this.fiveMinuteFrom) {
			return;
		}

		const bucket = Math.floor(ms / FIVE_MINUTES) * FIVE_MINUTES;

		for (const scope of this.scopes) {
			const five = this.fiveMinuteBucket(scope, bucket);

			five.mediaStats[this.mark] = true;
			update(five);
		}
	}

	private fiveMinuteBucket(scope: string, bucket: number): FiveMinuteBucket {
		const key = `${scope}|${String(bucket)}`;
		let five = this.fiveMinute.get(key);

		if (five === undefined) {
			five = {
				mediaStats: {},
				rooms: { created: 0, ended: 0 },
				participants: { connected: 0, joined: 0, active: 0, left: 0, aborted: 0 },
				egress: { started: 0, ended: 0 },
				bytes: { up: 0, down: 0 },
				quality: { scoreSum: 0, scoreCount: 0, poor: 0, lost: 0 }
			};
			this.fiveMinute.set(key, five);
		}

		return five;
	}
}

/** The counters of one rollup document, as dotted paths (`participants.byKind.STANDARD`). */
export interface RollupCounters {
	collection: 'analytics_hourly' | 'analytics_daily' | 'analytics_5min';
	_id: string;
	scope: string;
	bucket: Date;
	values: Record<string, number>;
	marks: MediaStatsMarks;
}

/** Counters the writer keeps in the global documents only. */
const GLOBAL_ONLY = new Set(['egress', 'ingress']);

/** Adds the numbers of `value` under `path`, leaving out the aggregator's peaks. */
function flatten(values: Record<string, number>, path: string, value: unknown): void {
	if (typeof value === 'number') {
		values[path] = value;
	} else if (typeof value === 'object' && value !== null && !(value instanceof Set)) {
		for (const [key, item] of Object.entries(value)) {
			if (key !== 'peakActive') {
				flatten(values, `${path}.${key}`, item);
			}
		}
	}
}

/** Adds an entity active from `start` until `end`, open without one. */
function addSpan(spans: Spans, start: Date, end: Date | null): void {
	spans.starts.push(start.getTime());
	spans.ends.push(end?.getTime() ?? Number.POSITIVE_INFINITY);
}

/** `[scope, bucket, value]` of a map keyed by `<scope>|<bucket>`, by scope then bucket. */
function sortedEntries<T>(map: Map<string, T>): [string, number, T][] {
	return [...map.entries()]
		.map(([key, value]): [string, number, T] => {
			const separator = key.lastIndexOf('|');

			return [key.slice(0, separator), Number(key.slice(separator + 1)), value];
		})
		.sort((a, b) => a[0].localeCompare(b[0]) || a[1] - b[1]);
}

function getOrCreate(map: Map<string, Bucket>, scope: string, bucketStart: number, roomSums: boolean): Bucket {
	const key = `${scope}|${String(bucketStart)}`;
	let bucket = map.get(key);

	if (bucket === undefined) {
		bucket = {
			mediaStats: {},
			rooms: {
				created: 0,
				ended: 0,
				endedByReason: {},
				...(roomSums ? { participantsSum: 0, durationMsSum: 0 } : {})
			},
			participants: {
				joined: 0,
				active: 0,
				aborted: 0,
				left: 0,
				byKind: {},
				bySdk: {},
				byConnectionType: {},
				byOs: {},
				byBrowser: {},
				disconnectReasons: {},
				connectTimeSumMs: 0,
				connectTimeCount: 0,
				minutes: 0
			},
			tracks: { published: 0, subscribed: 0, subscribeFailed: 0 },
			egress: { started: 0, endedByStatus: {}, byType: {}, durationMs: 0 },
			ingress: { sessionsStarted: 0, sessionsEnded: 0, byInputType: {}, durationMs: 0 },
			bytes: { up: 0, down: 0 },
			quality: { scoreSum: 0, scoreCount: 0, poor: 0, lost: 0 }
		};
		map.set(key, bucket);
	}

	return bucket;
}

/** A bucket no counter wrote, only the aggregator's samples: the writer marks every bucket it counts in. */
function sampledOnly(bucket: { mediaStats: MediaStatsMarks }): boolean {
	return Object.keys(bucket.mediaStats).length === 0;
}

/** Peaks of a sample-only document: egress in the global documents, ingress in the global hourly and daily ones. */
function peaksOf(
	scope: string,
	bucket: { rooms: Peaks; participants: Peaks; egress: Peaks; ingress?: Peaks }
): Pick<SampledRollupDoc, 'rooms' | 'participants' | 'egress' | 'ingress'> {
	const global = scope === GLOBAL;

	return {
		rooms: { peakActive: bucket.rooms.peakActive ?? 0 },
		participants: { peakActive: bucket.participants.peakActive ?? 0 },
		...(global ? { egress: { peakActive: bucket.egress.peakActive ?? 0 } } : {}),
		...(global && bucket.ingress !== undefined ? { ingress: { peakActive: bucket.ingress.peakActive ?? 0 } } : {})
	};
}

function toDoc(scope: string, bucket: number, b: Bucket, daily: boolean): RollupDoc {
	const date = new Date(bucket);
	const _id = `${scope}:${date.toISOString().replace('.000Z', 'Z')}`;
	const identities = daily ? { uniqueIdentities: b.identities?.size ?? 0 } : {};

	if (sampledOnly(b)) {
		return { _id, scope, bucket: date, ...peaksOf(scope, b), ...identities };
	}

	return {
		_id,
		scope,
		bucket: date,
		rooms: b.rooms,
		participants: { ...b.participants, minutes: round2(b.participants.minutes) },
		tracks: b.tracks,
		...(scope === GLOBAL ? { egress: b.egress, ingress: b.ingress } : {}),
		bytes: { up: int64(b.bytes.up), down: int64(b.bytes.down) },
		quality: { ...b.quality, scoreSum: round2(b.quality.scoreSum) },
		...(b.apiCalls === undefined ? {} : { apiCalls: b.apiCalls }),
		...(b.apiErrors === undefined ? {} : { apiErrors: b.apiErrors }),
		mediaStats: b.mediaStats,
		...identities
	};
}

const BROWSER_KEYS = new Set(['chrome', 'firefox', 'safari', 'edge']);

/** Rollup key of a client browser: `none` without one, the lower-case name of a known browser, else `other`. */
function browserKey(browser: string): string {
	if (browser === '') {
		return 'none';
	}

	const key = browser.toLowerCase();

	return BROWSER_KEYS.has(key) ? key : 'other';
}

/** Counts a closed room in its topology, its recording and its size range. */
function countRoomClass(b: Bucket, room: RoomDoc): void {
	inc((b.rooms.byTopology ??= {}), room.topology);

	if (room.features.recording) {
		b.rooms.recorded = (b.rooms.recorded ?? 0) + 1;
	}

	inc((b.rooms.bySize ??= {}), roomSizeRange(room.participants.peakActive));
}

function inc(counter: Counter, key: string): void {
	counter[key] = (counter[key] ?? 0) + 1;
}

function round2(value: number): number {
	return Math.round(value * 100) / 100;
}
