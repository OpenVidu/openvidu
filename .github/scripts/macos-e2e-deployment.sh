#!/bin/bash
# Starts the OpenVidu deployment of the E2E tests that run on a GitHub-hosted macOS runner:
# the Safari tests (openvidu-e2e-safari-tests.yml) and the iOS tests
# (openvidu-e2e-ios-tests.yml). It takes several minutes, so the workflows run it in the
# background while the tests and the testapp are built, and wait for $RUNNER_TEMP/deployment.exit.
#
# The deployment is the server alone: one container of openvidu-server-pro with the tag
# $OPENVIDU_SERVER_TAG (main, the nightly image, unless a run started by hand names another), with no
# Redis, proxy or database (a single node needs none of them), with the RTC engine $RTC_ENGINE. It
# runs in evaluation mode, which is enough for these tests: at most 8 participants, and a Room is
# closed 5 minutes after it is created.
#
# The macOS runners have no Docker: Colima starts a Linux virtual machine. The arm64 runners
# (the Safari tests) have no hardware virtualization, so QEMU emulates it in software, which
# takes about 10 minutes; the Intel runner (the iOS tests) runs it with Apple's Virtualization
# framework. The browsers reach the server at the address of that machine, written to
# $RUNNER_TEMP/vm-ip, and the tests on localhost:7880 (see the end).
#
# Never print the logs of the deployment's containers: the repository is public.
set -euo pipefail
: "${RUNNER_TEMP:?}" "${RTC_ENGINE:?}" "${OPENVIDU_SERVER_TAG:?}"
# The images that are only for tests have an account of their own in Docker Hub
if [[ "$OPENVIDU_SERVER_TAG" == test-* ]]; then account=openvidudev; else account=openvidu; fi
IMAGE=docker.io/$account/openvidu-server-pro:$OPENVIDU_SERVER_TAG

if [ "$(uname -m)" = x86_64 ]; then
  # The Intel runner of the iOS tests (macos-15-intel) has hardware virtualization: Apple's
  # own (vz), with no QEMU. Homebrew has no builds for Intel Macs of most of what Colima needs
  # any more, and built them from source for most of an hour: the releases of Lima, Colima and
  # the Docker client instead
  download() { # URL SHA256 FILE
    curl -fsSL -o "$3" "$1"
    echo "$2  $3" | shasum -a 256 -c -
  }
  download https://github.com/lima-vm/lima/releases/download/v2.3.1/lima-2.3.1-Darwin-x86_64.tar.gz \
    56a2c9f6a78267d333ebd48da3e254898dc5dce81eb16757e8908404de909baf "$RUNNER_TEMP/lima.tar.gz"
  sudo tar -xzf "$RUNNER_TEMP/lima.tar.gz" -C /usr/local
  download https://github.com/abiosoft/colima/releases/download/v0.10.3/colima-Darwin-x86_64 \
    3082737fe8a98afda11cba7d9a20b6e56fe80c6153464beda04bec630758770b "$RUNNER_TEMP/colima"
  sudo install -m 755 "$RUNNER_TEMP/colima" /usr/local/bin/colima
  download https://download.docker.com/mac/static/stable/x86_64/docker-29.10.1.tgz \
    3dc940c19679e254a9d03930af5fa03aeff14b35200b0d5945e1b018eba60e7f "$RUNNER_TEMP/docker.tgz"
  tar -xzf "$RUNNER_TEMP/docker.tgz" -C "$RUNNER_TEMP"
  sudo install -m 755 "$RUNNER_TEMP/docker/docker" /usr/local/bin/docker
  # Its address comes from macOS's shared network for virtual machines, 192.168.64.0/24 by
  # default, which is the network of this runner itself: the one of the arm64 runners instead
  sudo defaults write /Library/Preferences/SystemConfiguration/com.apple.vmnet Shared_Net_Address -string 192.168.106.1
  sudo defaults write /Library/Preferences/SystemConfiguration/com.apple.vmnet Shared_Net_Mask -string 255.255.255.0
  # 2 of the 4 processors: the server alone, with no emulation, needs much less
  colima_args=(--vm-type vz --cpu 2 --memory "${VM_MEMORY:-2}" --disk 30 --network-address)
else
  brew install colima docker qemu lima-additional-guestagents
  # QEMU, because the runner has no hardware virtualization for Colima's default driver
  # With an address of its own, which the browsers reach directly: Colima forwards TCP
  # ports to localhost, not the UDP ones of the media
  # $VM_MEMORY GB, 2 by default, which the server has to spare: the runner has 7 for the
  # virtual machine, the browsers and the tests, and the machine keeps all the memory it once used
  colima_args=(--vm-type qemu --cpu 3 --memory "${VM_MEMORY:-2}" --disk 30 --network-address)
  # QEMU keeps up to 1 GB of translated code for a guest of the Mac's architecture, which Lima
  # leaves as is: $VM_TB_SIZE MB instead, if set. Lima gives QEMU the accelerator in its -machine
  # option, which takes no size: it runs this wrapper instead, which moves it to an -accel option.
  # Lima looks for the firmware of the machine in ../share/qemu from the binary it runs: Homebrew's
  if [ -n "${VM_TB_SIZE:-}" ]; then
    qemu=$(command -v qemu-system-aarch64)
    wrapper=$RUNNER_TEMP/qemu-tcg/bin/qemu-system-aarch64
    mkdir -p "$(dirname "$wrapper")"
    ln -s "$(brew --prefix)/share" "$RUNNER_TEMP/qemu-tcg/share"
    cat > "$wrapper" <<WRAPPER
#!/bin/bash
args=()
accel=()
for arg in "\$@"; do
  if [[ \$arg == *,accel=tcg* ]]; then
    arg=\${arg/,accel=tcg/}
    accel=(-accel "tcg,thread=multi,tb-size=$VM_TB_SIZE")
  fi
  args+=("\$arg")
done
exec "$qemu" "\${args[@]}" "\${accel[@]}"
WRAPPER
    chmod +x "$wrapper"
    export QEMU_SYSTEM_AARCH64=$wrapper
  fi
fi
# Now and then Lima gives the emulated machine 2 minutes to get its address and stops it
# (Get "http://lima/services/dhcp/leases": context deadline exceeded): once more, anew
if ! colima start "${colima_args[@]}"; then
  echo "Colima did not start, after this from Lima's host agent: once more"
  tail -20 ~/.colima/_lima/colima/ha.stderr.log || true
  colima delete -f || true
  colima start "${colima_args[@]}"
fi
echo "QEMU's accelerator, if QEMU: $(pgrep -lf qemu-system | grep -o -- '-accel [^ ]*\|accel=[^ ,]*' | tr '\n' ' ')"
clocksource=/sys/devices/system/clocksource/clocksource0
if [ "$(uname -m)" = x86_64 ] && ! colima ssh -- grep -q tsc "$clocksource/available_clocksource" < /dev/null; then
  # On the Intel runner, itself a virtual machine, Linux finds the TSC unstable and keeps time
  # with the HPET, whose every read traps out of the machine through both hypervisors: the
  # server, which reads the clock all the time, then took both processors of the machine for
  # two participants, and its UDP sockets overflowed (CI run 48671751437). The TSC instead, as
  # reliable, which takes a restart of the machine. Its frequency comes from the Mac: Linux
  # cannot measure it there either ("could not calculate TSC khz"), and without a frequency
  # tsc=reliable alone left the HPET in place (CI run 48677220530)
  echo "The virtual machine's clock: $(colima ssh -- cat "$clocksource/current_clocksource" < /dev/null)." \
    "What Linux said of the TSC:"
  colima ssh -- sudo dmesg < /dev/null | grep -i -E 'tsc|clocksource' || true
  tsc_khz=$(( $(sysctl -n machdep.tsc.frequency 2> /dev/null || echo 0) / 1000 ))
  echo "The TSC of the Mac: $tsc_khz kHz"
  if [ "$tsc_khz" -gt 0 ] && colima ssh -- sudo bash -s "$tsc_khz" > /dev/null 2>&1 <<'TSC'; then
mkdir -p /etc/default/grub.d
echo "GRUB_CMDLINE_LINUX_DEFAULT=\"\$GRUB_CMDLINE_LINUX_DEFAULT tsc_early_khz=$1 tsc=reliable clocksource=tsc\"" \
  > /etc/default/grub.d/99-openvidu-tsc.cfg
update-grub
TSC
    # The restart can fail while the runner is busy: Lima's host agent did not start within
    # its 5 seconds, and Colima then took the machine for running, with no address and no ssh
    # (CI run 48699779179). So it is stopped and started until it answers, and at worst made
    # anew, which keeps the HPET
    restarted=false
    for attempt in 1 2 3; do
      if [ "$attempt" = 1 ]; then colima stop || true; else colima stop --force || true; fi
      if colima start "${colima_args[@]}" && colima ssh -- true < /dev/null; then
        restarted=true
        break
      fi
      echo "The virtual machine did not come back (attempt $attempt of 3), after this from Lima's host agent:"
      tail -20 ~/.colima/_lima/colima/ha.stderr.log || true
      sleep 10
    done
    if $restarted; then
      echo "The virtual machine booted with: $(colima ssh -- cat /proc/cmdline < /dev/null)"
      colima ssh -- sudo dmesg < /dev/null | grep -i -E 'tsc|clocksource' || true
    else
      echo "The virtual machine did not come back: a new one, which keeps the HPET"
      colima delete -f || true
      colima start "${colima_args[@]}"
    fi
  else
    echo "GRUB could not be told: the virtual machine keeps its clock"
  fi
  echo "The virtual machine's clock: $(colima ssh -- cat "$clocksource/current_clocksource" < /dev/null)"
fi
colima ls
VM_IP=$(colima ls -j | jq -r '.address // empty' | head -1)
[ -n "$VM_IP" ] || { echo "The Colima virtual machine has no address"; exit 1; }
echo "$VM_IP" > "$RUNNER_TEMP/vm-ip"
# The media worker reads each UDP socket with the kernel's default receive buffer, 208 KB,
# and the media of the clients reaches the virtual machine in bursts whenever its processors
# run again: the buffers overflowed and dropped most of what the clients sent (39,881
# RcvbufErrors against 10,873 datagrams delivered in CI run 48654109323)
colima ssh -- sudo sysctl -q -w net.core.rmem_default=4194304 net.core.rmem_max=16777216 < /dev/null
# The server alone, on the network of the virtual machine: no published ports, so
# no proxy process and no address translation for each of them
cat > "$RUNNER_TEMP/livekit.yaml" <<CONFIG
port: 7880
rtc:
  tcp_port: 7881
  port_range_start: 7900
  port_range_end: 7999
keys:
  devkey: secret
openvidu:
  analytics:
    enabled: false
  rtc:
    engine: $RTC_ENGINE
CONFIG
docker run -d --quiet --name openvidu --network host \
  -e OPENVIDU_DEPLOYMENT_TYPE=local -e OPENVIDU_ENVIRONMENT=on_premise \
  -e NODE_IP="$VM_IP" -e LIVEKIT_OPENVIDU_NODE_PRIVATE_IP="$VM_IP" \
  -e LIVEKIT_CONFIG="$(cat "$RUNNER_TEMP/livekit.yaml")" \
  "$IMAGE"
# Which server it is, for the summary of the run
docker image inspect "$IMAGE" | jq -r --arg image "$IMAGE" '.[0]
  | "OpenVidu server: `\($image)`, built on \(.Created[:16] | sub("T"; " ")) UTC"
  + (.Config.Labels["org.opencontainers.image.revision"] | if . then " from commit `\(.)`" else "" end)
  + (.Config.Labels["io.openvidu.mediasoup-worker"] | if . then ", mediasoup-worker `\(.)`" else "" end)
  + "  \n`\(.RepoDigests[0])`"' > "$RUNNER_TEMP/server-image.md"
# As root: on the Intel runner (macos-15-intel), macOS keeps every other process that the
# runner starts out of the local network, where the virtual machine is (Local Network privacy:
# "Could not connect to server" at once)
for i in $(seq 1 100); do
  code=$(sudo curl -s -m 3 -o /dev/null -w '%{http_code}' "http://$VM_IP:7880/rtc/validate" || true)
  [ "$code" = 401 ] && break
  sleep 3
done
if [ "$code" != 401 ]; then
  echo "The server does not answer at $VM_IP (last HTTP code: $code). The network to it:"
  route -n get "$VM_IP" || true
  ifconfig | grep -E '^[a-z]|inet ' || true
  ping -c 2 -t 3 "$VM_IP" || true
  echo "From inside the virtual machine:"
  colima ssh -- sh -c 'ip -4 addr; ip route; curl -s -m 3 -o /dev/null -w "HTTP %{http_code}\n" http://localhost:7880/rtc/validate' < /dev/null || true
  exit 1
fi
echo "The server answers"
# Lima's guest agent looks for listening ports every 3 seconds, to forward them to
# localhost, and that takes a third of an emulated processor, as much as the media
# worker of the server: with it running, Safari sent only its lowest simulcast layer
# more often. Nothing needs it from here on
colima ssh -- sudo systemctl stop lima-guestagent < /dev/null
# The tests call the server API themselves, and macOS keeps their JVM out of the
# local network, where the virtual machine is (No route to host): a port of
# localhost for them, if the guest agent left none
if [ "$(curl -s -m 3 -o /dev/null -w '%{http_code}' http://localhost:7880/rtc/validate || true)" != 401 ]; then
  colima ssh-config > "$RUNNER_TEMP/ssh-config"
  ssh -F "$RUNNER_TEMP/ssh-config" -f -N -o ExitOnForwardFailure=yes -L 7880:127.0.0.1:7880 \
    "$(awk '/^Host / { print $2; exit }' "$RUNNER_TEMP/ssh-config")" < /dev/null
fi
code=$(curl -s -m 10 -o /dev/null -w '%{http_code}' http://localhost:7880/rtc/validate || true)
[ "$code" = 401 ] || { echo "The server does not answer on localhost (HTTP code: $code)"; exit 1; }
