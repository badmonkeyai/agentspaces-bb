// Copyright 2026 Bad Monkey, Inc.
// Licensed under the Apache License, Version 2.0.
package agentspaces.bb;

import ai.badmonkey.agentspaces.api.ad.GroupAdvertisement;
import ai.badmonkey.agentspaces.api.ad.PeerAdvertisement;
import ai.badmonkey.agentspaces.api.space.ConflictStrategyType;
import ai.badmonkey.agentspaces.api.space.Lease;
import ai.badmonkey.agentspaces.api.space.Template;
import ai.badmonkey.agentspaces.common.codec.CborCodec;
import ai.badmonkey.agentspaces.common.id.GroupId;
import ai.badmonkey.agentspaces.common.time.TimeSource;
import ai.badmonkey.agentspaces.common.time.TtlFloor;
import ai.badmonkey.agentspaces.console.*;
import ai.badmonkey.agentspaces.discovery.*;
import ai.badmonkey.agentspaces.identity.PeerIdentity;
import ai.badmonkey.agentspaces.peering.blocks.BlockExchange;
import ai.badmonkey.agentspaces.peering.membership.GroupMembership;
import ai.badmonkey.agentspaces.peering.node.GroupRuntime;
import ai.badmonkey.agentspaces.peering.node.PeerNode;
import ai.badmonkey.agentspaces.peering.transport.TcpTransport;
import ai.badmonkey.agentspaces.api.spi.Transport;
import ai.badmonkey.agentspaces.space.replicated.ReplicatedSpace;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.charset.StandardCharsets;
import java.time.*;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.TreeMap;
import java.util.concurrent.CountDownLatch;

/**
 * A foreground AgentSpaces peer that provides one replicated space and a Fleet Console. It is a plain Java node, so
 * it keeps the reference implementation's timing (SPEC v0.1.36 §9.5): the membership defaults (a member TTL of the
 * larger of 45 s and 1.5 quiet probe cycles, its own keepalive inside 30 s, the targeted relay), the node loop of due
 * work watched by the process watchdog, and the start-up TTL floor the Spring starter applies.
 *
 * <p>The host listens as well as dials, so the DIGEST answer that SPEC §5.2 asks of dial-only clients (owner decisions
 * of 2026-11-23; the final round's rule 1, a relayed DIGEST answered only for displaced claims) does not apply: it
 * runs and answers anti-entropy with every member. Each seed it joined through is a member the node probes every probe
 * cycle (well inside 45 s of silence) and leaves after an unanswered probe; and since the final round (decision 5) the
 * core's dead-link rule also holds every link it dialed to a seed: 45 s with nothing arriving brings a PING on the
 * link, and 2 s of silence closes it (bytes of a frame still arriving count as an answer, decision 4, in the core's
 * transports). With an empty view the node re-dials all its seeds in one pass on its back-off (never more than 30 s
 * apart), and at once on a wake; a loop wake more than 30 s late with no wall step (a frozen process) is a wake too
 * (decision 3). The host holds no takes, so the final round's lapse rule for late results (decision 2) has nothing
 * to act on here. The host gives the core every seed it was handed
 * ({@code --seed A,B}), so a lost first seed leaves the second. The host has no dial or re-dial of its own: the
 * owner's harmonized rules of 2026-11-23 (the cycling table 5, 10, 20, 30 s with wrap and +/-10 % spread, reset only
 * when a link that held 5 s ends or on a wake; seeds in list order 250 ms apart, the seed just lost last, losers and
 * late connections closed; a wake while linked pings the seed) reach it when the core adopts them.
 */
public final class SpaceHost implements AutoCloseable {
    /** The shared record type. Peers can also use their own types in this space. */
    public record Document(Map<String, Object> fields) {}

    /** The loop's onTick adapter cadence: the starter's {@code agentspaces.tick-millis} default. */
    static final Duration TICK = Duration.ofMillis(250);
    /** The startup document's lease when {@code --lease} is not given; the register line of this host's one TTL. */
    static final Duration DEFAULT_ENTRY_LEASE = Duration.ofHours(1);
    /** The TTL floor's key for the startup document's lease (an expert override names it). */
    static final String ENTRY_LEASE_KEY = "agentspaces.bb.entry-lease";
    /** The console panel that reports the node loop's health, read by {@code bb as health}. */
    static final String HEALTH_PANEL = "loop-health";

    static final String TTL_STRICT = "agentspaces.ttl.strict";
    static final String TTL_OVERRIDES = "agentspaces.ttl.expert-overrides.";
    static final String ESCALATION = "agentspaces.watchdog.escalation";

    /**
     * The validated arguments {@code bb as serve} passes, in order. {@code seed} is empty, one {@code HOST:PORT}, or
     * several separated by commas in the order they are tried.
     */
    record Options(String name, String founding, String bind, int consolePort, String seed, String entryJson,
                   Duration entryLease) {
        /** The seed addresses, in priority order; none when the host founds the group. */
        List<String> seeds() {
            List<String> out = new ArrayList<>();
            for (String s : seed.split(",")) {
                if (!s.isBlank()) out.add(s.trim());
            }
            return out;
        }

        static Options parse(String[] args) {
            if (args.length < 5 || args.length > 7) {
                throw new IllegalArgumentException("expected SPACE FOUNDING PORT CONSOLE-PORT SEED [ENTRY [LEASE]]");
            }
            return new Options(args[0], args[1], "127.0.0.1:" + args[2], Integer.parseInt(args[3]), args[4],
                    args.length >= 6 ? args[5] : null,
                    args.length == 7 ? Duration.parse(args[6]) : DEFAULT_ENTRY_LEASE);
        }
    }

    /** The membership configuration: the core's defaults, as the starter builds them (EL-E-05, owner answer 10). */
    static GroupMembership.Config membershipConfig() {
        return GroupMembership.Config.defaults();
    }

    /**
     * The TTL floor from the starter's property names: {@code agentspaces.ttl.strict} and one
     * {@code agentspaces.ttl.expert-overrides.<key>=<reason>} per override.
     */
    static TtlFloor ttlFloor(Properties props) {
        Map<String, String> overrides = new TreeMap<>();
        for (String name : props.stringPropertyNames()) {
            if (name.startsWith(TTL_OVERRIDES) && name.length() > TTL_OVERRIDES.length()) {
                overrides.put(name.substring(TTL_OVERRIDES.length()), props.getProperty(name));
            }
        }
        return TtlFloor.of(Boolean.parseBoolean(props.getProperty(TTL_STRICT, "false")), overrides);
    }

    /**
     * Checks this host's TTLs against the 60 s floor at start (EL-E-03): each default passes silently; a startup
     * lease under 60 s warns, or refuses to start when strict, unless an expert override names it.
     */
    static void checkTtls(TtlFloor floor, Options options) {
        floor.check("agentspaces.membership.member-ttl", membershipConfig().memberTtl(),
                GroupMembership.MEMBER_TTL_FLOOR);
        floor.check("agentspaces.peer-ad-ttl", PeerNode.DEFAULT_PEER_AD_TTL, PeerNode.DEFAULT_PEER_AD_TTL);
        if (options.entryJson() != null) {
            floor.check(ENTRY_LEASE_KEY, options.entryLease(), DEFAULT_ENTRY_LEASE);
        }
    }

    /** The watchdog's escalation, {@code report} (the core's default) or {@code exit}. */
    static PeerNode.Escalation escalation(Properties props) {
        return PeerNode.Escalation.parse(props.getProperty(ESCALATION, "report"));
    }

    final PeerNode node;
    final GroupRuntime runtime;
    final ReplicatedSpace space;
    final GroupId groupId;
    private final ConsoleView view;
    private final FleetConsoleServer console;
    final int consolePort;
    /**
     * Every publication of the space advertisement, counted on its way to discovery. The core's space participant
     * re-issues it at two thirds of its TTL and at once after a forward wall step (srad/agentspaces-event-loop.md
     * §10.33); the host renewed it itself until then, and now defers to the core (DRIFT-FROM-PHASE6 item 12).
     */
    private final java.util.concurrent.atomic.AtomicLong published;

    private SpaceHost(PeerNode node, GroupRuntime runtime, ReplicatedSpace space, GroupId groupId, ConsoleView view,
                      FleetConsoleServer console, int consolePort, java.util.concurrent.atomic.AtomicLong published) {
        this.node = node;
        this.runtime = runtime;
        this.space = space;
        this.groupId = groupId;
        this.view = view;
        this.console = console;
        this.consolePort = consolePort;
        this.published = published;
    }

    /** Renewals of the space advertisement since the start, all the core's (the start's publication not counted). */
    long adRefreshes() {
        return Math.max(0, published.get() - 1);
    }

    /**
     * The node loop's health and the membership timing it judges by, for the {@value #HEALTH_PANEL} panel: OK,
     * DEGRADED (a participant backed off, offloaded or stretched) or DOWN (the watchdog escalated).
     */
    Map<String, Object> health() {
        return health(node, runtime);
    }

    static Map<String, Object> health(PeerNode node, GroupRuntime runtime) {
        var health = node.loopHealth();
        var stats = node.loopStats();
        var membership = runtime.membership();
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("state", health.state().name());
        out.put("reasons", health.reasons());
        out.put("members", membership.size());
        out.put("memberTtlMillis", membership.memberTtlMillis());
        out.put("keepaliveTtlMillis", membership.config().keepaliveTtl().toMillis());
        out.put("quietProbeCycleMillis", membership.quietProbeCycleMillis());
        out.put("loopRuns", stats.runs());
        out.put("loopGeneration", stats.generation());
        out.put("overruns", stats.overruns());
        out.put("slowRuns", stats.slowRuns());
        out.put("failedRuns", stats.failedRuns());
        out.put("stretch", stats.stretch());
        // The harmonized seed-link counters of 2026-11-23 (owner decision 4), the core's own (PeerNode.seedLinkStats):
        // the host dials its seeds through the core, and since the final round (decision 5) the dead-link rule holds
        // every link it dialed to a seed, so seedPings and linksSilent count on a listening host too. resumes counts
        // wakes: a forward wall step past the 30 s keepalive bound, and a loop wake more than 30 s late with no wall
        // step (a frozen process, final-round decision 3). The host holds no takes, so lateTakes has no source here.
        var seeds = node.seedLinkStats();
        out.put("seedDials", seeds.seedDials());
        out.put("lateSeedChannels", seeds.lateSeedChannels());
        out.put("seedPings", seeds.seedPings());
        out.put("wakePings", seeds.wakePings());
        out.put("linksSilent", seeds.linksSilent());
        out.put("introductionsUnanswered", seeds.introductionsUnanswered());
        out.put("resumes", seeds.resumes());
        return out;
    }

    /**
     * Starts the host: checks its TTLs, builds the node on the given time source (null for the system's), joins the
     * group, opens the space and the console, starts the node loop and writes the startup document.
     */
    static SpaceHost start(Options options, TimeSource time, Properties props) throws Exception {
        return start(options, time, props, new TcpTransport());
    }

    /** Starts the host on the given transport: TCP in use, an in-memory fabric in the tests. */
    static SpaceHost start(Options options, TimeSource time, Properties props, Transport transport) throws Exception {
        checkTtls(ttlFloor(props), options);
        List<PeerAdvertisement.Endpoint> seeds = new ArrayList<>();
        for (String address : options.seeds()) {
            seeds.add(new PeerAdvertisement.Endpoint(transport.scheme(), address, seeds.size()));
        }
        Document initial = options.entryJson() == null ? null
                : new ObjectMapper().readValue("{\"fields\":" + options.entryJson() + "}", Document.class);
        var identity = PeerIdentity.generate();
        var id = GroupId.fromFounding(options.founding().getBytes(StandardCharsets.UTF_8));
        var group = new GroupAdvertisement("aspace://" + id.value(), identity.peerId(), id,
                Instant.EPOCH, Duration.ofDays(365), options.founding(), GroupAdvertisement.MembershipPolicy.OPEN,
                ConflictStrategyType.LEASE_RACE, GroupAdvertisement.GossipParameters.defaults());
        var builder = PeerNode.builder(identity).watchdogEscalation(escalation(props));
        if (time != null) {
            builder.time(time);
        }
        PeerNode node = builder.build();
        ReplicatedSpace space = null;
        ConsoleView view = null;
        FleetConsoleServer console = null;
        try {
            node.listen(transport, options.bind());
            var runtime = node.joinGroup(group, membershipConfig(), seeds);
            var codec = CborCodec.defaultCodec();
            var discovery = new DiscoveryService(runtime, new AdCache(codec, node.time()), codec, identity.peerId());
            String name = options.name();
            var published = new java.util.concurrent.atomic.AtomicLong();
            space = ReplicatedSpace.builder(runtime, name, identity, "bb").blocks(new BlockExchange(runtime, codec))
                    .advertise(ad -> {
                        published.incrementAndGet();
                        discovery.publish(ad);
                    }).build();
            view = ConsoleView.builder().space(name, space, Document.class)
                    .members(() -> runtime.membership().allMembers()).discovery(discovery).build();
            var entries = space;
            console = FleetConsoleServer.builder(view).panel(new ConsolePanel() {
                public String id() { return "entries"; }
                public String title() { return name; }
                public Object data() {
                    return entries.readAll(Template.of(Document.class), 100).stream().map(Document::fields).toList();
                }
            }).panel(new ConsolePanel() {
                public String id() { return HEALTH_PANEL; }
                public String title() { return "Node loop"; }
                public Object data() { return health(node, runtime); }
            }).build();
            int http = console.start(options.consolePort());
            var host = new SpaceHost(node, runtime, space, id, view, console, http, published);
            node.startTicking(TICK);
            if (initial != null) space.write(initial, Lease.of(options.entryLease()));
            return host;
        } catch (Exception | Error e) {
            closeQuietly(console, view, space, node);
            throw e;
        }
    }

    private static void closeQuietly(AutoCloseable... closeables) {
        for (AutoCloseable c : closeables) {
            if (c == null) continue;
            try { c.close(); } catch (Exception ignored) { /* best effort while failing to start */ }
        }
    }

    @Override
    public void close() throws Exception {
        try (node; space; view; console) {
            // closes the console, view, space and node in that order
        }
    }

    public static void main(String[] args) throws Exception {
        Options options = Options.parse(args);
        var closed = new CountDownLatch(1);
        SpaceHost started;
        try {
            started = start(options, null, System.getProperties());
        } catch (TtlFloor.TtlFloorException e) {
            System.err.println(e.getMessage());
            System.err.println("bb as serve: give --lease-reason TEXT with the --lease, or drop --ttl strict.");
            System.exit(1);
            return;
        }
        try (var host = started) {
            System.out.printf("Space %s | group %s | tcp://%s | http://127.0.0.1:%d%n",
                    options.name(), host.groupId.value(), options.bind(), host.consolePort);
            // Let try-with-resources close the console, space and node on SIGTERM or Ctrl-C.
            var stop = new CountDownLatch(1);
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                stop.countDown();
                try { closed.await(5, java.util.concurrent.TimeUnit.SECONDS); }
                catch (InterruptedException e) { Thread.currentThread().interrupt(); }
            }));
            stop.await();
        } finally {
            closed.countDown();
        }
    }
}
