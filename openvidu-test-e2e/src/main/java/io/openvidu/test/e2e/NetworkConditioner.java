package io.openvidu.test.e2e;

import java.io.BufferedReader;
import java.io.Writer;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.openvidu.test.browsers.utils.CommandLineExecutor;
import io.openvidu.test.browsers.utils.PinnedImages;

public class NetworkConditioner {

	private static final Logger log = LoggerFactory.getLogger(NetworkConditioner.class);
	private static final CommandLineExecutor commandLine = new CommandLineExecutor();

	private static final String PUMBA_IMAGE = PinnedImages.get(NetworkConditioner.class, "images.Dockerfile",
			"pumba");
	private static final String NETTOOLS_IMAGE = PinnedImages.get(NetworkConditioner.class, "images.Dockerfile",
			"pumba-nettools");

	/**
	 * Port range of the SFU's host candidates (livekit.yaml
	 * {@code rtc.port_range_start} / {@code rtc.port_range_end}): their UDP ports
	 * with both engines, and the TCP ports of their ICE-TCP candidates too with
	 * mediasoup, where each transport listens for ICE-TCP on a port of its own.
	 */
	public static final String SFU_RTC_PORT_RANGE = "7900-7999";

	/**
	 * TCP port of the SFU's ICE-TCP candidates with pion (livekit.yaml
	 * {@code rtc.tcp_port}). Every OUTBOUND impairment meant to cut a publisher's
	 * media must cover it too, and TCP over {@link #SFU_RTC_PORT_RANGE} for
	 * mediasoup (clients can reconnect over ICE-TCP with an ICE restart when the
	 * UDP media path is dead).
	 */
	public static final String SFU_ICE_TCP_PORT = "7881";

	/**
	 * UDP port of the SFU's embedded TURN server (livekit.yaml
	 * {@code turn.udp_port}). Same reasoning as {@link #SFU_ICE_TCP_PORT}: it is
	 * the
	 * last route out of a media blackout, since a client whose host and srflx
	 * candidates are all dead falls back to allocating a TURN relay. Blocking the
	 * listener is enough; the relay range ({@code turn.relay_range_*}) is where the
	 * TURN server sends from towards the peer, never a destination of the client.
	 */
	public static final String SFU_TURN_UDP_PORT = "3478";
	private static final String DOCKER_SOCK = "/var/run/docker.sock";

	// Where Pumba installs the netem qdisc of a port-scoped netem impairment. Pumba
	// 1.x owns the whole tree under the reserved root handle 504d: (prio, 3 bands)
	// with netem on band 3, and verifies exactly this topology before removing it
	// (pkg/tc/netem.go in the Pumba repo), so it is a stable contract of the Pumba
	// version pinned in images.Dockerfile. Re-check it when Dependabot bumps that
	// pin (0.x used 1:3 / 30:).
	private static final String PUMBA_NETEM_QDISC = "parent 504d:3 handle 5050:";

	// Upper bound on expanded ports: Pumba creates one tc filter / iptables rule
	// per port, so a huge range would be slow and fragile. The SFU RTC range (e.g.
	// 7900-7999) is 100 ports. This value covers it.
	private static final int MAX_EXPANDED_PORTS = 1024;

	// The packets sent and dropped by the netem of impairUdp(), handle 30:, in the
	// output of tc -s qdisc show
	private static final Pattern IMPAIRED_UDP_STATS = Pattern
			.compile("qdisc netem 30: .*?Sent \\d+ bytes (\\d+) pkt \\(dropped (\\d+)", Pattern.DOTALL);

	// Names of the running Pumba containers, to stop them all on clear(). A test
	// may run several at once: each Pumba iptables command drops a single L4
	// protocol, see blockInboundPackets().
	private static final List<String> pumbaContainerNames = new ArrayList<>();

	// Container that currently has OUTBOUND DROP rules (iptables OUTPUT rules
	// added directly, not via Pumba). Tracked so clear() can flush them. See
	// blockOutboundPackets().
	private static String blackoutContainer;

	// Container Pumba is currently impairing. Tracked so that clear() can scrub its
	// network namespace itself instead of trusting Pumba to have reverted.
	private static String impairedContainer;

	// SIGTERM-to-SIGKILL grace given to Pumba on clear(). Reverting is not just a
	// syscall for Pumba: it starts ANOTHER container (the nettools sidecar) to run
	// the tc/iptables delete, so on a loaded Docker daemon it can take much longer
	// than the usual 1-2 s. Killed halfway, it leaves the impairment installed.
	private static final int PUMBA_STOP_GRACE_SEC = 20;

	/**
	 * How long a sidecar container may take. Its commands are instant, but on a CI
	 * runner with a busy disk a "docker run" alone has taken more than 30 seconds.
	 */
	private static final int SIDECAR_TIMEOUT_SEC = 120;

	public enum Direction {
		OUTBOUND, INBOUND
	}

	/**
	 * L4 protocol to scope the drop to. Only honored for {@link Direction#INBOUND}
	 */
	public enum Protocol {
		UDP, TCP
	}

	/**
	 * Pulls the Pumba images, once per JVM. Both are pinned to an immutable tag, so
	 * re-pulling them before every connection-quality test only buys another chance
	 * of hitting a registry or DNS hiccup: seen in CI taking 171 s instead of the
	 * usual 3 s, in the middle of the network outage that then kept the bridged
	 * browser from connecting at all (run 35203642658). {@link DockerImages} pulls
	 * each one once, with retries, and returns at once if it is already local.
	 */
	public static void pullImages() {
		DockerImages.await(PUMBA_IMAGE);
		DockerImages.await(NETTOOLS_IMAGE);
	}

	/**
	 * Queues the pull of the Pumba images in the background (see
	 * {@link DockerImages#prePull(String...)}).
	 */
	public static void prePullImages() {
		DockerImages.prePull(PUMBA_IMAGE, NETTOOLS_IMAGE);
	}

	public static void applyLossToOutboundPackets(String targetContainer, String remotePorts, int lossPercent,
			int durationSec) {
		log.info("Dropping " + lossPercent + "% of packets leaving container " + targetContainer
				+ " with destination port " + remotePorts + " during " + durationSec + " seconds");
		applyLoss(targetContainer, NetworkConditioner.Direction.OUTBOUND, null, remotePorts, lossPercent, durationSec);
	}

	public static void applyLossToInboundPackets(String targetContainer, Protocol protocol, String remotePorts,
			int lossPercent, int durationSec) {
		log.info("Dropping " + lossPercent + "% of packets entering container " + targetContainer
				+ " with origin port " + remotePorts + " during " + durationSec + " seconds");
		applyLoss(targetContainer, NetworkConditioner.Direction.INBOUND, protocol, remotePorts, lossPercent,
				durationSec);
	}

	/**
	 * Drop every packet entering {@code targetContainer} from {@code remotePorts}
	 * over {@code protocol}, and wait until the drop is actually installed: Pumba
	 * runs detached and adds its iptables rules from a sidecar container of its
	 * own, which can take a few seconds. Each call starts one more Pumba container,
	 * so that several protocols can be blocked at once. {@link #clear()} stops them
	 * all.
	 */
	public static void blockInboundPackets(String targetContainer, Protocol protocol, String remotePorts,
			int durationSec) {
		final String ports = expandPorts(remotePorts);
		if (ports == null) {
			throw new IllegalArgumentException("blockInboundPackets needs the source ports to block");
		}
		applyLossToInboundPackets(targetContainer, protocol, remotePorts, 100, durationSec);
		final String proto = "-p " + protocol.name().toLowerCase(Locale.US) + " ";
		final List<String> missingPorts = new ArrayList<>(List.of(ports.split(",")));
		final long deadline = System.currentTimeMillis() + 60000;
		while (true) {
			// Split on the rule prefix: the command output comes with its lines joined
			String[] rules = nettools(targetContainer, "iptables", "-S INPUT").split("-A INPUT");
			missingPorts.removeIf(port -> {
				for (String rule : rules) {
					if (rule.contains(proto) && rule.contains("--sport " + port + " ") && rule.contains("DROP")) {
						return true;
					}
				}
				return false;
			});
			if (missingPorts.isEmpty()) {
				log.info("Pumba is dropping every {} packet entering container {} from port {}", protocol,
						targetContainer, remotePorts);
				return;
			}
			if (System.currentTimeMillis() > deadline) {
				throw new IllegalStateException("Pumba did not install its INPUT DROP rules on container "
						+ targetContainer + " for " + protocol + " source ports " + missingPorts);
			}
			try {
				Thread.sleep(1000);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				throw new IllegalStateException(e);
			}
		}
	}

	/**
	 * Update the OUTBOUND packet-loss percentage in place (no Pumba restart).
	 * {@code tc qdisc change} re-applies the netem parameters of the qdisc Pumba
	 * installed for the port-scoped egress filter (loss at the new percentage, tc
	 * defaults for everything else, which is all Pumba set), leaving the root prio
	 * qdisc and its port filters untouched. Requires a prior
	 * {@link #applyLossToOutboundPackets} with a {@code durationSec} long enough to
	 * span the whole ramp: once Pumba's duration expires it removes the qdisc and
	 * this fails.
	 */
	public static void updateOutboundLossPercent(String targetContainer, int lossPercent) {
		log.info("Updating OUTBOUND packet loss on container {} to {}% in place (tc qdisc change, no Pumba restart)",
				targetContainer, lossPercent);
		// Naming both parent and handle makes tc fail unless the tree is Pumba's. tc
		// prints nothing on success, so any output means the change was rejected (e.g.
		// "Failed to find specified qdisc" when no impairment is installed).
		String out = nettools(targetContainer, "tc",
				"qdisc change dev eth0 " + PUMBA_NETEM_QDISC + " netem loss " + lossPercent + "%");
		if (!out.isBlank()) {
			throw new IllegalStateException("tc qdisc change to " + lossPercent + "% loss failed on container "
					+ targetContainer + ": " + out.trim());
		}
	}

	/**
	 * Update the INBOUND packet-loss percentage in place
	 */
	public static void updateInboundLossPercent(String targetContainer, Protocol protocol, String remotePorts,
			int lossPercent) {
		final String ports = expandPorts(remotePorts);
		if (ports == null) {
			throw new IllegalArgumentException(
					"updateInboundLossPercent needs the same remotePorts passed to applyLossToInboundPackets");
		}
		final String proto = protocol.name().toLowerCase(Locale.US);
		final String probability = String.format(Locale.US, "%.2f", Math.max(0.0, Math.min(1.0, lossPercent / 100.0)));
		log.info("Updating INBOUND packet loss on container {} to {}% in place (iptables -R, no Pumba restart)",
				targetContainer, lossPercent);

		// 1) Read the live INPUT rules (spec form) to find each port's DROP rule index
		String[] rules = nettools(targetContainer, "iptables", "-S INPUT").split("-A INPUT");

		// 2) Build an atomic `iptables -R` per target port (rules[0] is the "-P INPUT
		// ..." policy).
		StringBuilder script = new StringBuilder();
		for (String port : ports.split(",")) {
			int ruleNumber = -1;
			for (int i = 1; i < rules.length; i++) {
				if (rules[i].contains("--sport " + port + " ") && rules[i].contains("statistic")
						&& rules[i].contains("DROP")) {
					ruleNumber = i;
					break;
				}
			}
			if (ruleNumber < 0) {
				log.warn("No INPUT DROP rule found for source port {} on container {}; skipping", port,
						targetContainer);
				continue;
			}
			if (script.length() > 0) {
				script.append("; ");
			}
			script.append("iptables -R INPUT ").append(ruleNumber).append(" -i eth0 -p ").append(proto)
					.append(" --sport ").append(port).append(" -m statistic --mode random --probability ")
					.append(probability).append(" -j DROP");
		}
		if (script.length() == 0) {
			log.warn("updateInboundLossPercent: no matching INPUT rules found on container {}; nothing updated",
					targetContainer);
			return;
		}

		// 3) Apply all replacements in one sidecar
		String out = nettools(targetContainer, "sh", "-c \"" + script + "\"");
		log.info("iptables -R result: {}", out);
	}

	/**
	 * Drop a percentage of packets matching {@code direction} + {@code protocol} +
	 * {@code remotePorts}.
	 *
	 * @param targetContainer docker name/ID of the impaired container. Should never
	 *                        be --network=host
	 * @param direction       {@link Direction#OUTBOUND} (egress, via netem) or
	 *                        {@link Direction#INBOUND} (ingress, via iptables)
	 * @param protocol        {@link Protocol#UDP}/{@link Protocol#TCP}; honored for
	 *                        INBOUND, logged-and-ignored for OUTBOUND (netem cannot
	 *                        filter protocol)
	 * @param remotePorts     the SFU/remote port(s): a single port ("7780"), a
	 *                        comma list ("7880,7881") or a range
	 *                        ("7900-7999"/"7900:7999"); expanded to a comma list
	 *                        (Pumba accepts no range syntax). null/blank = no port
	 *                        filter (whole interface).
	 * @param lossPercent     packet loss percentage (0-100); for INBOUND this maps
	 *                        to a 0.0-1.0 per-packet probability
	 * @param durationSec     how long Pumba keeps the impairment before
	 *                        auto-reverting
	 */
	private static void applyLoss(String targetContainer, Direction direction, Protocol protocol, String remotePorts,
			int lossPercent, int durationSec) {
		final String ports = expandPorts(remotePorts);
		final String cmd;
		if (direction == Direction.OUTBOUND) {
			if (protocol != null) {
				log.warn("Pumba netem (egress) cannot filter by L4 protocol; ignoring protocol={} for OUTBOUND loss "
						+ "(the SFU RTC media ports are UDP-only, so this is equivalent to a UDP filter).", protocol);
			}
			StringBuilder opts = new StringBuilder("--duration ").append(durationSec).append("s --interface eth0")
					.append(" --tc-image ").append(NETTOOLS_IMAGE);
			if (ports != null) {
				// remotePorts = SFU ports = DESTINATION of the client's egress packets =>
				// --ingress-port (dport)
				opts.append(" --ingress-port ").append(ports);
			}
			cmd = pumbaRun() + " netem " + opts + " loss --percent " + lossPercent + " " + targetContainer;
		} else {
			double probability = Math.max(0.0, Math.min(1.0, lossPercent / 100.0));
			StringBuilder opts = new StringBuilder("--duration ").append(durationSec).append("s --interface eth0")
					.append(" --iptables-image ").append(NETTOOLS_IMAGE);
			if (protocol != null) {
				opts.append(" --protocol ").append(protocol.name().toLowerCase(Locale.US));
			}
			if (ports != null) {
				// remotePorts = SFU ports = SOURCE of the client's ingress packets =>
				// --src-port (sport).
				// Note: iptables only allows a port filter together with a tcp/udp protocol.
				if (protocol == null) {
					throw new IllegalArgumentException(
							"INBOUND loss with a port filter requires a protocol (Pumba iptables --src-port needs -p tcp/udp)");
				}
				opts.append(" --src-port ").append(ports);
			}
			cmd = pumbaRun() + " iptables " + opts + " loss --mode random --probability "
					+ String.format(Locale.US, "%.2f", probability) + " " + targetContainer;
		}
		impairedContainer = targetContainer;
		runPumba(cmd);
	}

	/**
	 * Total OUTBOUND blackout: 100% packet loss across an ENTIRE SFU media port
	 * range, superseding any in-place single-port impairment. One native range rule
	 * (iptables matches {@code low:high} directly) reliably blocks all media,
	 * unlike a flaky 100-filter netem
	 *
	 * Stops the running Pumba first (avoids conflicting root qdiscs), then drops
	 * UDP and TCP over the whole {@code mediaPortRange} (e.g. "7900-7999"), TCP to
	 * the SFU's ICE-TCP port ({@link #SFU_ICE_TCP_PORT}) and UDP to its TURN
	 * listener ({@link #SFU_TURN_UDP_PORT}), so the browser's reconnect cannot fail
	 * over to TCP or to a relay candidate and escape the blackout.
	 */
	public static void blackoutOutbound(String targetContainer, String mediaPortRange, int durationSec) {
		clear();
		blockOutboundPackets(targetContainer, Protocol.UDP, mediaPortRange);
		blockOutboundPackets(targetContainer, Protocol.TCP, mediaPortRange);
		blockOutboundPackets(targetContainer, Protocol.TCP, SFU_ICE_TCP_PORT);
		blockOutboundPackets(targetContainer, Protocol.UDP, SFU_TURN_UDP_PORT);
		// Checked once all the rules are in: a check after each one would make the first
		// ones last longer
		assertBlackout(targetContainer, mediaPortRange, nettools(targetContainer, "iptables", "-S OUTPUT"));
	}

	/**
	 * The blackout of {@link #blackoutOutbound} until {@code end} completes, or for
	 * exactly {@code maxSec} seconds if it does not (or is null). Returns once the
	 * blackout is over: whether it was {@code end} that ended it.
	 *
	 * A single sidecar sets the rules, waits and removes them, so how long docker
	 * takes to start a container does not make the blackout longer: with one
	 * container per rule and another one to remove them, 18 s were 20.5 to 21.5 s in
	 * CI, and more on a slow machine.
	 */
	public static boolean blackoutOutboundUntil(String targetContainer, String mediaPortRange, Future<?> end,
			int maxSec) throws Exception {
		clear();
		// so that clear() removes the rules if the sidecar did not get to do it
		blackoutContainer = targetContainer;
		String ports = mediaPortRange.replace('-', ':'); // iptables ranges are low:high
		StringBuilder script = new StringBuilder();
		for (String drop : List.of("udp --dport " + ports, "tcp --dport " + ports, "tcp --dport " + SFU_ICE_TCP_PORT,
				"udp --dport " + SFU_TURN_UDP_PORT)) {
			script.append("iptables -A OUTPUT -o eth0 -p ").append(drop).append(" -j DROP; ");
		}
		// It waits for a line of its standard input
		script.append("iptables -S OUTPUT; echo CUT; read -t ").append(maxSec).append(" line; iptables -F OUTPUT");
		log.info("Dropping every media packet leaving container {} for {} s at most", targetContainer, maxSec);
		Process sidecar = new ProcessBuilder("docker", "run", "-i", "--rm", "--network", "container:" + targetContainer,
				"--cap-add", "NET_ADMIN", "--entrypoint", "sh", NETTOOLS_IMAGE, "-c", script.toString())
				.redirectErrorStream(true).start();
		CompletableFuture.delayedExecutor(maxSec + SIDECAR_TIMEOUT_SEC, TimeUnit.SECONDS)
				.execute(sidecar::destroyForcibly);
		boolean ended = false;
		try (BufferedReader output = sidecar.inputReader(); Writer input = sidecar.outputWriter()) {
			StringBuilder rules = new StringBuilder();
			String line = output.readLine();
			while (line != null && !line.equals("CUT")) {
				rules.append(line).append(' ');
				line = output.readLine();
			}
			assertBlackout(targetContainer, mediaPortRange, rules.toString());
			final long start = System.currentTimeMillis();
			if (end != null) {
				try {
					end.get(maxSec, TimeUnit.SECONDS);
					ended = true;
				} catch (TimeoutException e) {
					log.warn("Nothing ended the blackout of container {} in {} s", targetContainer, maxSec);
				}
				// Lifted by itself by now if it got no answer
				input.write("\n");
				input.flush();
			}
			while (output.readLine() != null) {
				// until the sidecar has removed the rules
			}
			log.info("Container {} spent {} ms without media", targetContainer, System.currentTimeMillis() - start);
		}
		return ended;
	}

	/** No test may go on without the blackout it asked for: rules is what iptables -S OUTPUT printed. */
	private static void assertBlackout(String targetContainer, String mediaPortRange, String iptablesRules) {
		// Split on the rule prefix: the command output comes with its lines joined
		String[] rules = iptablesRules.split("-A OUTPUT");
		List<String> missing = new ArrayList<>();
		for (String drop : List.of("udp " + mediaPortRange, "tcp " + mediaPortRange, "tcp " + SFU_ICE_TCP_PORT,
				"udp " + SFU_TURN_UDP_PORT)) {
			String[] protoPorts = drop.split(" ");
			String proto = "-p " + protoPorts[0] + " ";
			String dport = "--dport " + protoPorts[1].replace('-', ':') + " ";
			boolean found = false;
			for (String rule : rules) {
				found |= rule.contains(proto) && rule.contains(dport) && rule.contains("DROP");
			}
			if (!found) {
				missing.add(drop);
			}
		}
		if (!missing.isEmpty()) {
			throw new IllegalStateException(
					"The blackout of container " + targetContainer + " lacks the DROP rules for " + missing);
		}
	}

	/**
	 * Drop every packet leaving {@code targetContainer} towards {@code remotePorts}
	 * (a single port or a range) over {@code protocol}, with an iptables OUTPUT
	 * rule added directly: Pumba cannot filter the egress by protocol.
	 * {@link #clear()} flushes it.
	 */
	public static void blockOutboundPackets(String targetContainer, Protocol protocol, String remotePorts) {
		final String proto = protocol.name().toLowerCase(Locale.US);
		final String ports = remotePorts.replace('-', ':'); // iptables ranges are low:high
		String out = nettools(targetContainer, "iptables", "-A OUTPUT -o eth0 -p " + proto + " --dport " + ports
				+ " -j DROP");
		log.info("Dropping every {} packet leaving container {} towards port {} (iptables -A OUTPUT): {}", protocol,
				targetContainer, remotePorts, out.isBlank() ? "done" : out.trim());
		blackoutContainer = targetContainer;
	}

	/**
	 * Dump connectivity diagnostics for a bridged (netem) container towards the
	 * SFU, to debug why the isolated browser can't establish (e.g. in CI).
	 * Everything is probed from INSIDE the container's own network namespace (via
	 * the nettools sidecar), so it reflects exactly what the browser sees: its own
	 * IPs/routes/DNS, DNS resolution of the LiveKit host, and TCP/ICMP reachability
	 * of the signaling port. Best-effort: each probe tolerates missing tools /
	 * failures (logged inline).
	 */
	public static void logConnectivityDiagnostics(String netemContainer, String host, int signalingPort) {
		log.info("===== NETEM CONNECTIVITY DIAGNOSTICS (container={}, target={}:{}) =====", netemContainer, host,
				signalingPort);
		String script = String.join("; ", "echo '--- id/hostname ---'", "hostname 2>&1; id 2>&1",
				"echo '--- container IPs (hostname -i) ---'", "hostname -i 2>&1",
				"echo '--- all interfaces (ip -o addr) ---'", "ip -o addr 2>&1", "echo '--- routes (ip route) ---'",
				"ip route 2>&1", "echo '--- /etc/resolv.conf ---'", "cat /etc/resolv.conf 2>&1",
				"echo '--- DNS resolve " + host + " (nslookup) ---'", "nslookup " + host + " 2>&1",
				"echo '--- ping " + host + " ---'", "ping -c3 -W2 " + host + " 2>&1",
				"echo '--- TCP reach " + host + ":" + signalingPort + " (nc) ---'",
				"nc -w4 -v " + host + " " + signalingPort + " </dev/null 2>&1",
				"echo '--- HTTPS GET " + host + ":" + signalingPort + " (wget) ---'",
				"wget -T6 -t1 --no-check-certificate -O /dev/null https://" + host + ":" + signalingPort + " 2>&1");
		String out;
		try {
			out = nettools(netemContainer, "sh", "-c \"" + script + "\"", 60);
		} catch (Exception e) {
			out = "(diagnostics sidecar failed: " + e + ")";
		}
		log.info("[netem-diag]\n{}", out);
		log.info("===== END NETEM CONNECTIVITY DIAGNOSTICS =====");
	}

	/**
	 * Add delay + jitter to the target container's. OUTBOUND only: Pumba can only
	 * delay with netem/tc, which is egress-only.
	 */
	public static void applyDelay(String targetContainer, int delayMs, int jitterMs, int durationSec,
			String remotePorts) {
		final String ports = expandPorts(remotePorts);
		StringBuilder opts = new StringBuilder("--duration ").append(durationSec).append("s --interface eth0")
				.append(" --tc-image ").append(NETTOOLS_IMAGE);
		if (ports != null) {
			opts.append(" --ingress-port ").append(ports);
		}
		String cmd = pumbaRun() + " netem " + opts + " delay --time " + delayMs + " --jitter " + jitterMs + " "
				+ targetContainer;
		impairedContainer = targetContainer;
		runPumba(cmd);
	}

	/**
	 * Limit the bandwidth of the packets leaving {@code targetContainer} towards
	 * {@code remotePorts} to {@code rate} (a tc rate such as "250kbit"), during
	 * {@code durationSec}. OUTBOUND only, like every netem impairment: the packets
	 * beyond the rate wait in a queue, as at a congested link, so the sender's
	 * bandwidth estimation sees the delay grow before any loss.
	 */
	public static void applyRateLimitToOutboundPackets(String targetContainer, String remotePorts, String rate,
			int durationSec) {
		log.info("Limiting the packets leaving container {} towards port {} to {} during {} seconds",
				targetContainer, remotePorts, rate, durationSec);
		StringBuilder opts = new StringBuilder("--duration ").append(durationSec).append("s --interface eth0")
				.append(" --tc-image ").append(NETTOOLS_IMAGE);
		final String ports = expandPorts(remotePorts);
		if (ports != null) {
			opts.append(" --ingress-port ").append(ports);
		}
		impairedContainer = targetContainer;
		runPumba(pumbaRun() + " netem " + opts + " rate --rate " + rate + " " + targetContainer);
	}

	/**
	 * Impair the packets leaving {@code targetContainer} towards {@code remotePorts}
	 * with several netem settings at once, as a poor uplink has them: {@code netem}
	 * is a netem specification such as "delay 50ms 30ms loss random 5% rate 300kbit".
	 * Pumba runs one netem command at a time, and two of them cannot share an
	 * interface, so this installs the qdisc itself, the way Pumba does: a prio root
	 * whose third band carries the netem, with one u32 filter per destination port;
	 * everything else goes through the second band, untouched. Nothing reverts it
	 * but {@link #clear()}, which deletes the target's root qdisc.
	 */
	public static void applyOutboundNetem(String targetContainer, String remotePorts, String netem) {
		final String ports = expandPorts(remotePorts);
		if (ports == null) {
			throw new IllegalArgumentException("applyOutboundNetem needs the destination ports to impair");
		}
		StringBuilder script = new StringBuilder("tc qdisc add dev eth0 root handle 1: prio bands 3 priomap")
				.append(" 1".repeat(16)).append(" && tc qdisc add dev eth0 parent 1:3 handle 30: netem ").append(netem);
		for (String port : ports.split(",")) {
			script.append(" && tc filter add dev eth0 parent 1: protocol ip prio 1 u32 match ip dport ").append(port)
					.append(" 0xffff flowid 1:3");
		}
		log.info("Impairing the packets leaving container {} towards port {} with netem {}", targetContainer,
				remotePorts, netem);
		impairedContainer = targetContainer;
		String out = nettools(targetContainer, "sh", "-c \"" + script + "\"");
		// a command that timed out returns no output either
		String qdiscs = nettools(targetContainer, "tc", "qdisc show dev eth0");
		if (!out.isBlank() || !qdiscs.contains("netem")) {
			throw new IllegalStateException(
					"Could not install netem " + netem + " on " + targetContainer + ": " + out + " / " + qdiscs);
		}
	}

	/**
	 * Limit the UDP that reaches {@code targetContainer} from the SFU's media ports,
	 * which for a bridged browser is all the media the SFU sends it, to
	 * {@code rateKbit} kbit/s behind a queue of 50 packets, as at a congested
	 * downlink. 0 removes the limit. netem only shapes what an interface sends, so
	 * the limit goes on the host side of the container's veth, and it goes away
	 * with the container. The first call installs it and the next ones change its
	 * rate, keeping its queue. Returns the statistics of the veth's qdiscs before
	 * the change.
	 */
	public static String limitInboundUdp(String targetContainer, int rateKbit) {
		log.info("Limiting the UDP that reaches container {} to {} kbit/s", targetContainer, rateKbit);
		return impairUdp(targetContainer, true, rateKbit == 0 ? null : "rate " + rateKbit + "kbit limit 50");
	}

	/**
	 * Limit the UDP that {@code targetContainer} sends to the SFU's media ports,
	 * which for a bridged browser is all the media it publishes, to
	 * {@code rateKbit} kbit/s behind a queue of 50 packets, as at a congested
	 * uplink. 0 removes the limit. It goes on the container's own eth0 and away
	 * with the container. Returns the statistics of eth0's qdiscs before the
	 * change.
	 */
	public static String limitOutboundUdp(String targetContainer, int rateKbit) {
		log.info("Limiting the UDP that container {} sends to {} kbit/s", targetContainer, rateKbit);
		return impairUdp(targetContainer, false, rateKbit == 0 ? null : "rate " + rateKbit + "kbit limit 50");
	}

	/**
	 * Drop {@code lossPercent}% of the UDP that reaches {@code targetContainer} from
	 * the SFU's media ports, which for a bridged browser is all the media,
	 * retransmissions and RTCP the SFU sends it, each packet independently. 0
	 * removes the loss. Same mechanism as {@link #limitInboundUdp}: a loss and a
	 * limit replace each other. Returns the statistics of the veth's qdiscs before
	 * the change.
	 */
	public static String loseInboundUdp(String targetContainer, int lossPercent) {
		log.info("Dropping {}% of the UDP that reaches container {}", lossPercent, targetContainer);
		return impairUdp(targetContainer, true, lossPercent == 0 ? null : "loss " + lossPercent + "%");
	}

	/**
	 * The packets that reached the netem of {@link #limitInboundUdp},
	 * {@link #limitOutboundUdp} or {@link #loseInboundUdp} since it was installed,
	 * whether it sent or dropped them, read from the statistics that those methods
	 * return. Only the UDP from or to the SFU's media ports reaches it. -1 when the
	 * statistics show no such netem.
	 */
	public static long impairedUdpPackets(String stats) {
		final Matcher netem = IMPAIRED_UDP_STATS.matcher(stats);
		return netem.find() ? Long.parseLong(netem.group(1)) + Long.parseLong(netem.group(2)) : -1;
	}

	// The netem of the UDP that reaches the container, on the host side of its veth,
	// or of the UDP that it sends, on its eth0; none when netem is null. Only the UDP
	// from or to the SFU's media ports goes through it: Chrome downloads tens of
	// megabytes over QUIC a few seconds after it starts, which would share the netem
	private static String impairUdp(String targetContainer, boolean inbound, String netem) {
		String veth = "eth0";
		if (inbound) {
			final String ifindex = nettools(targetContainer, "cat", "/sys/class/net/eth0/iflink").trim();
			veth = hostNettools("ip -o link | grep \"^" + ifindex + ": \" | cut -d: -f2 | cut -d@ -f1").trim();
			if (!ifindex.matches("\\d+") || !veth.matches("veth\\w+")) {
				throw new IllegalStateException("No veth found for " + targetContainer + ": " + ifindex + " / " + veth);
			}
		}
		final String dev = " dev " + veth;
		final String qdisc = " parent 1:3 handle 30: netem " + netem;
		final String change = netem == null ? "tc qdisc del" + dev + " root"
				: "tc qdisc change" + dev + qdisc + " 2>/dev/null || { tc qdisc add" + dev
						+ " root handle 1: prio bands 3 priomap" + " 1".repeat(16) + " && tc qdisc add" + dev + qdisc
						+ " && tc filter add" + dev + " parent 1: protocol ip prio 1 u32 match ip protocol 17 0xff"
						+ " match ip " + (inbound ? "sport " : "dport ") + sfuPortBlock() + " flowid 1:3; }";
		log.info("netem {} on {} of container {}", netem == null ? "removed" : netem, veth, targetContainer);
		final String script = "tc -s qdisc show" + dev + " && " + change;
		return inbound ? hostNettools(script) : nettools(targetContainer, "sh", "-c '" + script + "'");
	}

	// "<value> <mask>" of the smallest aligned block of ports that holds
	// SFU_RTC_PORT_RANGE, for a u32 filter
	private static String sfuPortBlock() {
		final String[] range = SFU_RTC_PORT_RANGE.split("-");
		final int first = Integer.parseInt(range[0]);
		final int last = Integer.parseInt(range[1]);
		int mask = 0xffff;
		while ((first & mask) != (last & mask)) {
			mask = (mask << 1) & 0xffff;
		}
		return (first & mask) + " 0x" + Integer.toHexString(mask);
	}

	// Runs a script in the host's network namespace through the nettools image
	private static String hostNettools(String script) {
		return commandLine.executeCommand("docker run --rm --network host --cap-add NET_ADMIN --entrypoint sh "
				+ NETTOOLS_IMAGE + " -c '" + script + "' 2>&1", SIDECAR_TIMEOUT_SEC);
	}

	/**
	 * Remove every impairment: stop the running Pumba containers (SIGTERM, so they
	 * revert the netem qdisc / iptables rules themselves) and then scrub the target's
	 * network namespace anyway, so that the impairment is gone whether or not
	 * Pumba got to revert it.
	 */
	public static void clear() {
		final String target = impairedContainer;
		impairedContainer = null;
		if (!pumbaContainerNames.isEmpty()) {
			// A single docker stop stops all of them in parallel
			final String names = String.join(" ", pumbaContainerNames);
			pumbaContainerNames.clear();
			log.info("Clearing network impairment (stopping Pumba containers {})", names);
			String out = commandLine.executeCommand("docker stop -t " + PUMBA_STOP_GRACE_SEC + " " + names + " 2>&1",
					PUMBA_STOP_GRACE_SEC + 30);
			log.info("docker stop {} result: {}", names, out);
		}
		if (blackoutContainer != null) {
			log.info("Clearing OUTBOUND drops (flushing iptables OUTPUT) on container {}", blackoutContainer);
			// Flush the OUTPUT chain: the DROP rules of blockOutboundPackets() are the only
			// ones we ever add there
			nettools(blackoutContainer, "iptables", "-F OUTPUT");
			blackoutContainer = null;
		}
		if (target != null) {
			scrubImpairments(target);
		}
	}

	/**
	 * Delete anything Pumba may have left behind in {@code targetContainer}'s
	 * network namespace: its INPUT DROP rules (ingress loss) and the root qdisc
	 * tree carrying its netem (egress loss/delay).
	 */
	private static void scrubImpairments(String targetContainer) {
		String out = nettools(targetContainer, "sh", "-c \"iptables -F INPUT; tc qdisc del dev eth0 root\"");
		log.info("Scrubbing leftover impairments on container {} (iptables -F INPUT; tc qdisc del dev eth0 root): {}",
				targetContainer, out.isBlank() ? "removed" : out.trim());
	}

	/**
	 * Expand a port spec into the comma-separated single-port list Pumba expects.
	 * Accepts single ports, comma lists and {@code from-to} / {@code from:to}
	 * ranges. Returns {@code null} for a blank spec (no port filter).
	 */
	static String expandPorts(String spec) {
		if (spec == null || spec.isBlank()) {
			return null;
		}
		List<String> out = new ArrayList<>();
		for (String rawToken : spec.split(",")) {
			String token = rawToken.trim();
			if (token.isEmpty()) {
				continue;
			}
			String sep = token.contains("-") ? "-" : (token.contains(":") ? ":" : null);
			if (sep != null) {
				String[] parts = token.split(Pattern.quote(sep));
				if (parts.length != 2) {
					throw new IllegalArgumentException("Invalid port range: " + token);
				}
				int from = parsePort(parts[0].trim());
				int to = parsePort(parts[1].trim());
				if (from > to) {
					int tmp = from;
					from = to;
					to = tmp;
				}
				for (int p = from; p <= to; p++) {
					out.add(String.valueOf(p));
				}
			} else {
				out.add(String.valueOf(parsePort(token)));
			}
			if (out.size() > MAX_EXPANDED_PORTS) {
				throw new IllegalArgumentException("Port spec '" + spec + "' expands to more than " + MAX_EXPANDED_PORTS
						+ " ports; Pumba creates one rule/filter per port. Narrow the range.");
			}
		}
		return out.isEmpty() ? null : String.join(",", out);
	}

	private static int parsePort(String s) {
		int port = Integer.parseInt(s);
		if (port < 0 || port > 65535) {
			throw new IllegalArgumentException("Port out of range (0-65535): " + port);
		}
		return port;
	}

	/**
	 * Run {@code entrypoint args} (tc, iptables, sh...) inside
	 * {@code targetContainer}'s network namespace through the nettools sidecar
	 * image, returning its combined stdout+stderr. --entrypoint is REQUIRED: the
	 * image's default entrypoint is `tail -f /dev/null`, so without overriding it
	 * the args would be handed to tail.
	 */
	private static String nettools(String targetContainer, String entrypoint, String args) {
		return nettools(targetContainer, entrypoint, args, SIDECAR_TIMEOUT_SEC);
	}

	private static String nettools(String targetContainer, String entrypoint, String args, int timeoutSec) {
		String cmd = "docker run --rm --network container:" + targetContainer + " --cap-add NET_ADMIN --entrypoint "
				+ entrypoint + " " + NETTOOLS_IMAGE + " " + args + " 2>&1";
		return commandLine.executeCommand(cmd, timeoutSec);
	}

	private static String pumbaRun() {
		final String name = "pumba-netem-" + System.currentTimeMillis() + "-" + pumbaContainerNames.size();
		pumbaContainerNames.add(name);
		return "docker run -d --name " + name + " --rm -v " + DOCKER_SOCK + ":" + DOCKER_SOCK + " " + PUMBA_IMAGE;
	}

	private static void runPumba(String cmd) {
		log.info("Applying network impairment via Pumba: {}", cmd);
		String out = commandLine.executeCommand(cmd, SIDECAR_TIMEOUT_SEC);
		log.info("Pumba started: {}", out);
	}
}
