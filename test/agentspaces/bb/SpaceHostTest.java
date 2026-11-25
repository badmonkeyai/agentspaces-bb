// Copyright 2026 Bad Monkey, Inc.
// Licensed under the Apache License, Version 2.0.
package agentspaces.bb;

import ai.badmonkey.agentspaces.api.space.Lease;
import ai.badmonkey.agentspaces.api.space.Template;
import ai.badmonkey.agentspaces.common.time.TimeSource;
import ai.badmonkey.agentspaces.common.time.TtlFloor;
import ai.badmonkey.agentspaces.peering.membership.GroupMembership;
import ai.badmonkey.agentspaces.peering.node.PeerNode;
import ai.badmonkey.agentspaces.test.LinkFilter;
import ai.badmonkey.agentspaces.test.LinkFrame;
import ai.badmonkey.agentspaces.test.Ports;
import ai.badmonkey.agentspaces.test.SimNetwork;
import ai.badmonkey.agentspaces.test.VirtualTime;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArraySet;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

/**
 * The host's event-loop parity checks (bb test-host): the membership defaults, the TTL floor, the watchdog's
 * escalation and a live host on virtual time whose loop runs due work and reports its health on the console. No
 * sleeps: the live host's clock is a {@link VirtualTime} the test advances.
 */
public final class SpaceHostTest {
    private static final List<String> failures = new ArrayList<>();
    private static int checks;

    private static void check(boolean ok, String what) {
        checks++;
        if (!ok) failures.add(what);
    }

    private static Properties props(String... pairs) {
        var p = new Properties();
        for (int i = 0; i < pairs.length; i += 2) p.setProperty(pairs[i], pairs[i + 1]);
        return p;
    }

    private static SpaceHost.Options options(String entry, Duration lease) {
        return new SpaceHost.Options("orders", "bb-host-test-" + ProcessHandle.current().pid(),
                "127.0.0.1:" + Ports.free(), 0, "", entry, lease);
    }

    static void membershipDefaults() {
        var config = SpaceHost.membershipConfig();
        check(config.equals(GroupMembership.Config.defaults()), "the host joins with Config.defaults()");
        check(config.memberTtl().equals(Duration.ofSeconds(45)), "member TTL floor 45 s");
        check(config.keepaliveTtl().equals(Duration.ofSeconds(30)), "own keepalive inside 30 s");
        check(config.cycleFactor() == 1.5, "1.5 quiet probe cycles");
        check(config.pingTimeout().equals(Duration.ofSeconds(2)) && config.indirectPeers() == 2,
                "ping timeout and indirect peers as before");
    }

    static void options() {
        var five = SpaceHost.Options.parse(new String[] {"main", "g", "7701", "8080", ""});
        check(five.entryJson() == null && five.entryLease().equals(Duration.ofHours(1)), "no entry, 1 h default");
        check(five.bind().equals("127.0.0.1:7701"), "loopback bind");
        var seven = SpaceHost.Options.parse(new String[] {"main", "g", "7701", "8080", "h:1", "{}", "PT2M"});
        check(seven.entryLease().equals(Duration.ofMinutes(2)) && seven.seed().equals("h:1"), "lease argument");
        check(seven.seeds().equals(List.of("h:1")) && five.seeds().isEmpty(), "one seed, or none");
        var two = SpaceHost.Options.parse(new String[] {"main", "g", "7701", "8080", "a:1,b:2"});
        check(two.seeds().equals(List.of("a:1", "b:2")), "seeds in the order given: " + two.seeds());
        try {
            SpaceHost.Options.parse(new String[] {"main"});
            check(false, "too few arguments refused");
        } catch (IllegalArgumentException expected) {
            check(true, "too few arguments refused");
        }
    }

    static void ttlFloor() {
        var lenient = SpaceHost.ttlFloor(props());
        SpaceHost.checkTtls(lenient, options("{}", SpaceHost.DEFAULT_ENTRY_LEASE));
        SpaceHost.checkTtls(lenient, options(null, Duration.ofSeconds(5))); // no entry: its lease is not used
        check(lenient.findings().isEmpty() && !lenient.strict(), "defaults pass silently");

        var strictDefaults = SpaceHost.ttlFloor(props(SpaceHost.TTL_STRICT, "true"));
        SpaceHost.checkTtls(strictDefaults, options("{}", Duration.ofMinutes(2)));
        check(strictDefaults.strict() && strictDefaults.findings().isEmpty(), "strict passes defaults and 2 min");

        SpaceHost.checkTtls(lenient, options("{}", Duration.ofSeconds(30)));
        var warned = lenient.findings();
        check(warned.size() == 1 && warned.get(0).key().equals(SpaceHost.ENTRY_LEASE_KEY)
                && warned.get(0).verdict() == TtlFloor.Verdict.WARNED, "a 30 s lease warns");

        try {
            SpaceHost.checkTtls(strictDefaults, options("{}", Duration.ofSeconds(30)));
            check(false, "a 30 s lease is refused when strict");
        } catch (TtlFloor.TtlFloorException e) {
            check(e.getMessage().contains(SpaceHost.ENTRY_LEASE_KEY), "the refusal names the key");
        }

        var overridden = SpaceHost.ttlFloor(props(SpaceHost.TTL_STRICT, "true",
                SpaceHost.TTL_OVERRIDES + SpaceHost.ENTRY_LEASE_KEY, "demo entry"));
        SpaceHost.checkTtls(overridden, options("{}", Duration.ofSeconds(30)));
        var f = overridden.findings();
        check(f.size() == 1 && f.get(0).verdict() == TtlFloor.Verdict.OVERRIDDEN
                && f.get(0).reason().equals("demo entry"), "an expert override passes with its reason");

        try {
            SpaceHost.ttlFloor(props(SpaceHost.TTL_OVERRIDES + SpaceHost.ENTRY_LEASE_KEY, " "));
            check(false, "a blank override reason is refused");
        } catch (IllegalArgumentException expected) {
            check(true, "a blank override reason is refused");
        }
    }

    static void escalation() {
        check(SpaceHost.escalation(props()) == PeerNode.Escalation.REPORT, "report by default");
        check(SpaceHost.escalation(props(SpaceHost.ESCALATION, "exit")) == PeerNode.Escalation.EXIT, "exit");
        try {
            SpaceHost.escalation(props(SpaceHost.ESCALATION, "restart"));
            check(false, "an unknown escalation is refused");
        } catch (IllegalArgumentException expected) {
            check(true, "an unknown escalation is refused");
        }
    }

    @SuppressWarnings("unchecked")
    static void liveHostOnVirtualTime() throws Exception {
        var time = VirtualTime.create();
        try {
            SpaceHost.start(options("{}", Duration.ofSeconds(10)), time.node(), props(SpaceHost.TTL_STRICT, "true"));
            check(false, "strict start with a 10 s lease refused");
        } catch (TtlFloor.TtlFloorException expected) {
            check(true, "strict start with a 10 s lease refused");
        }

        var http = HttpClient.newHttpClient();
        var json = new ObjectMapper();
        try (var host = SpaceHost.start(options("{\"item\":\"kite\"}", SpaceHost.DEFAULT_ENTRY_LEASE), time.node(),
                props(SpaceHost.TTL_STRICT, "true"))) {
            time.runDue();
            var membership = host.runtime.membership();
            check(membership.config().equals(GroupMembership.Config.defaults()), "live host on defaults");
            check(membership.memberTtlMillis() == 45_000, "judges at 45 s with an empty view");
            check(host.node.loopHealth().state().name().equals("OK"), "loop OK after start");

            var start = host.node.loopStats();
            for (int i = 0; i < 600; i++) time.advance(Duration.ofSeconds(1)); // ten idle virtual minutes
            var end = host.node.loopStats();
            long runs = end.runs() - start.runs();
            System.out.printf("idle 10 virtual minutes: %d runs, %d timer wakes, %d backstop runs, due %s%n", runs,
                    end.timerWakes() - start.timerWakes(), end.backstopRuns() - start.backstopRuns(), end.dueRuns());
            // A 250 ms ticker would run 2400 times; due work plus the core's 1 s backstop stays near 600.
            check(runs <= 700, "an idle host runs due work, not a 250 ms tick (" + runs + " runs in 10 min)");
            check(host.node.loopHealth().state().name().equals("OK"), "loop OK after ten idle minutes");

            Map<String, Object> health = get(http, json, host.consolePort, SpaceHost.HEALTH_PANEL);
            check("OK".equals(health.get("state")), "console health panel OK: " + health);
            check(((Number) health.get("memberTtlMillis")).longValue() == 45_000, "panel member TTL");
            check(((Number) health.get("keepaliveTtlMillis")).longValue() == 30_000, "panel keepalive TTL");
            check(((Number) health.get("loopRuns")).longValue() >= runs, "panel loop runs");
            check(health.get("resumes") instanceof Number n && n.longValue() == 0,
                    "panel counts resumes under the harmonized name, none while awake: " + health);
            // Final round (2026-11-23): the core's seed-link counters reach `bb as health` under their own names.
            var seedStats = host.node.seedLinkStats();
            Map<String, Long> expected = Map.of("seedDials", seedStats.seedDials(),
                    "lateSeedChannels", seedStats.lateSeedChannels(), "seedPings", seedStats.seedPings(),
                    "wakePings", seedStats.wakePings(), "linksSilent", seedStats.linksSilent(),
                    "introductionsUnanswered", seedStats.introductionsUnanswered());
            check(expected.entrySet().stream().allMatch(e -> health.get(e.getKey()) instanceof Number n
                            && n.longValue() == e.getValue()),
                    "panel carries the core's seed-link counters " + expected + ": " + health);
            var rows = (List<Object>) (Object) getList(http, json, host.consolePort, "entries");
            check(rows.equals(List.of(Map.of("item", "kite"))), "startup entry readable: " + rows);
            // The discovery cache reads the node's clock: on a virtual wall clock in 2001 the host's own space
            // advertisement is listed. On the system clock it would be judged long expired and the list empty.
            check(ownSpaceAdvertised(http, json, host), "the host lists its own space advertisement on node time");

            // Past the advertisement's 15 min TTL: the core's space participant renews it at two thirds of the TTL
            // (10 min, srad §10.33), so it stays listed. The host defers to the core (drift item 12): exactly one
            // publication per cycle, so 2 in 20 minutes and 4 in 40, where a second renewer of its own would add more.
            for (int i = 0; i < 600; i++) time.advance(Duration.ofSeconds(1));
            check(host.adRefreshes() == 2, "two renewals in 20 idle minutes, the core's alone: " + host.adRefreshes());
            check(ownSpaceAdvertised(http, json, host), "the space advertisement outlives its 15 min TTL");
            for (int i = 0; i < 1200; i++) time.advance(Duration.ofSeconds(1));
            check(host.adRefreshes() == 4, "four renewals in 40 idle minutes, one per 10 min cycle: "
                    + host.adRefreshes());
            check(ownSpaceAdvertised(http, json, host), "the space advertisement is listed after 40 idle minutes");
        }
    }

    /**
     * Feature interactions on the host itself, on virtual time: a laptop sleep longer than the member TTL while the
     * host is backing off on a seed nobody answers, then a wall step back and a wall step forward past the startup
     * entry's lease. The core's resume probe, wall-step rerun and lease lapse must reach the host's space, discovery
     * cache and console, and none of it may turn the loop DOWN (which `--watchdog exit` would turn into a restart
     * after every laptop wake).
     */
    @SuppressWarnings("unchecked")
    static void laptopSleepAndClockStepsOnVirtualTime() throws Exception {
        var time = VirtualTime.create();
        var view = time.unwatchedNode(); // a held (suspended) node view cannot be the shared watchdog's
        var http = HttpClient.newHttpClient();
        var json = new ObjectMapper();
        String deadSeed = "127.0.0.1:" + Ports.free(); // nobody listens: the host keeps backing off on it
        var options = new SpaceHost.Options("orders", "bb-host-sleep-" + ProcessHandle.current().pid(),
                "127.0.0.1:" + Ports.free(), 0, deadSeed, "{\"item\":\"kite\"}", SpaceHost.DEFAULT_ENTRY_LEASE);
        try (var host = SpaceHost.start(options, view, props())) {
            time.runDue();
            for (int i = 0; i < 120; i++) time.advance(Duration.ofSeconds(1)); // two minutes of seed back-off
            check(host.node.wallStepStats().resumeRejoins() == 0, "no resume probe before any sleep");

            // The laptop sleeps for 3 minutes: the node's monotonic clock stops while the wall clock moves on.
            view.suspend();
            time.advance(Duration.ofMinutes(3));
            long before = host.node.loopStats().runs();
            Duration slept = view.resume();
            time.runDue();
            long atWake = host.node.loopStats().runs() - before;
            var steps = host.node.wallStepStats();
            System.out.printf("sleep %s: %d loop runs at the wake, wall steps %d, resume probes %d%n", slept, atWake,
                    steps.steps(), steps.resumeRejoins());
            check(steps.steps() >= 1 && steps.resumeRejoins() == 1,
                    "a sleep longer than the member TTL raises one resume probe: " + steps);
            check(atWake <= 10, "the wake runs the overdue work once, no catch-up (" + atWake + " runs)");
            var resumed = get(http, json, host.consolePort, SpaceHost.HEALTH_PANEL).get("resumes");
            check(resumed instanceof Number n && n.longValue() == 1,
                    "the console reads the wake's resume under the name resumes: " + resumed);
            check(!"DOWN".equals(host.health().get("state")), "a sleep never turns the loop DOWN: " + host.health());
            var rows = (List<Object>) (Object) getList(http, json, host.consolePort, "entries");
            check(rows.equals(List.of(Map.of("item", "kite"))), "the entry outlives a sleep inside its lease: " + rows);

            long idleFrom = host.node.loopStats().runs();
            for (int i = 0; i < 60; i++) time.advance(Duration.ofSeconds(1));
            long idleRuns = host.node.loopStats().runs() - idleFrom;
            check(idleRuns <= 70, "back to due work after the wake (" + idleRuns + " runs in a minute)");

            // NTP steps the wall clock back 5 minutes: no resume probe, the entry stays.
            long beforeBack = host.adRefreshes();
            view.stepWall(Duration.ofMinutes(-5));
            time.runDue();
            check(host.node.wallStepStats().resumeRejoins() == 1, "a back step starts no resume probe");
            check(host.adRefreshes() == beforeBack, "a back step renews nothing (it only moves expiries later)");
            rows = (List<Object>) (Object) getList(http, json, host.consolePort, "entries");
            check(rows.equals(List.of(Map.of("item", "kite"))), "the entry survives a back step: " + rows);

            // The wall clock steps forward 2 hours: past the member TTL (a second resume probe) and past the
            // entry's 1 h lease, which lapses at the step without waiting out a sweep converted before it.
            long renewed = host.adRefreshes();
            view.stepWall(Duration.ofHours(2));
            time.runDue();
            check(host.node.wallStepStats().resumeRejoins() == 2, "a forward step past the TTL probes again");
            check(Long.valueOf(2).equals(host.health().get("resumes")), "resumes counts the forward step too: "
                    + host.health().get("resumes"));
            rows = (List<Object>) (Object) getList(http, json, host.consolePort, "entries");
            check(rows.isEmpty(), "the entry's wall lease lapsed at the step: " + rows);
            // The advertisement issued before the step is 2 h old; the step renews it at once, not a cycle later.
            check(host.adRefreshes() == renewed + 1, "the wall step renewed the space advertisement once, at once: "
                    + (host.adRefreshes() - renewed));
            check(ownSpaceAdvertised(http, json, host), "the space advertisement is listed right after a 2 h step");
            for (int i = 0; i < 120; i++) time.advance(Duration.ofSeconds(1));
            check(!"DOWN".equals(host.health().get("state")), "no step turns the loop DOWN: " + host.health());
        }
    }

    // ---- the seed rules on an in-memory fabric (owner decisions 2026-11-23): no sockets, no sleeps ----

    /**
     * Every frame of the fabric, counted by link and kind, and dropped when its link is silenced: a silenced node
     * neither hears nor answers, and nobody learns of it from a closed connection, as with a frozen process, a lost
     * power supply or a laptop moved to another network.
     */
    static final class Wire implements LinkFilter {
        final Map<String, AtomicLong> counts = new ConcurrentHashMap<>();
        final Map<String, Long> lastAt = new ConcurrentHashMap<>();
        final Map<String, List<Long>> times = new ConcurrentHashMap<>(); // every send instant, by link and kind
        final Set<String> silent = new CopyOnWriteArraySet<>();
        final Set<String> dropped = new CopyOnWriteArraySet<>(); // "from>to:KIND"
        final Set<String> cut = new CopyOnWriteArraySet<>(); // "a|b": every frame between two nodes, either way
        final AtomicLong drops = new AtomicLong();
        final VirtualTime time;

        Wire(VirtualTime time) {
            this.time = time;
        }

        @Override
        public Verdict decide(LinkFrame frame) {
            String key = frame.from() + ">" + frame.to() + ":" + frame.kind();
            counts.computeIfAbsent(key, k -> new AtomicLong()).incrementAndGet();
            lastAt.put(key, time.monoNanos());
            times.computeIfAbsent(key, k -> new java.util.concurrent.CopyOnWriteArrayList<>()).add(time.monoNanos());
            if (silent.contains(frame.from()) || silent.contains(frame.to()) || dropped.contains(key)
                    || cut.contains(frame.from() + "|" + frame.to()) || cut.contains(frame.to() + "|" + frame.from())) {
                drops.incrementAndGet();
                return Verdict.drop();
            }
            return Verdict.pass();
        }

        /** The distinct virtual instants (ms) a kind was sent on a link from {@code fromNanos} on. */
        List<Long> instants(String from, String to, String kind, long fromNanos) {
            return times.getOrDefault(from + ">" + to + ":" + kind, List.of()).stream()
                    .filter(t -> t >= fromNanos).map(t -> Duration.ofNanos(t).toMillis()).distinct().toList();
        }

        long count(String from, String to, String kind) {
            var n = counts.get(from + ">" + to + ":" + kind);
            return n == null ? 0 : n.get();
        }
    }

    private static SpaceHost memHost(SimNetwork net, String name, String group, String seeds, TimeSource time)
            throws Exception {
        var options = new SpaceHost.Options("orders", group, name, 0, seeds, null, SpaceHost.DEFAULT_ENTRY_LEASE);
        return SpaceHost.start(options, time, props(), net.register(name));
    }

    private static boolean sees(SpaceHost host, SpaceHost other) {
        return host.runtime.membership().member(other.node.peerId()).isPresent();
    }

    private static List<Map<String, Object>> rows(SpaceHost host) {
        return host.space.readAll(Template.of(SpaceHost.Document.class), 100).stream()
                .map(SpaceHost.Document::fields).toList();
    }

    /** Advances virtual time a second at a time until the condition holds; the virtual seconds it took, or -1. */
    private static long until(VirtualTime time, Duration limit, BooleanSupplier condition) {
        time.runDue();
        for (long s = 0; s <= limit.toSeconds(); s++) {
            if (condition.getAsBoolean()) return s;
            time.advance(Duration.ofSeconds(1));
        }
        return -1;
    }

    private static long seconds(long nanos) {
        return Duration.ofNanos(nanos).toSeconds();
    }

    /**
     * Decision 1 (the dead-seed rule) and its two sides: a host joined through two seeds keeps both for ten quiet
     * minutes with never 45 s between two of its pings to the first; when the first goes silent the host pings it
     * within 45 s, leaves it soon after the unanswered ping and goes on replicating through the second seed.
     */
    static void deadSeedOnVirtualTime() throws Exception {
        var time = VirtualTime.create();
        var wire = new Wire(time);
        var net = new SimNetwork();
        net.filter(null, null, wire);
        String group = "bb-dead-seed-" + ProcessHandle.current().pid();
        try (var s1 = memHost(net, "s1", group, "", time.node());
             var s2 = memHost(net, "s2", group, "s1", time.node());
             var host = memHost(net, "h", group, "s1,s2", time.node())) {
            long joined = until(time, Duration.ofSeconds(60),
                    () -> sees(host, s1) && sees(host, s2) && sees(s1, host) && sees(s2, host) && sees(s1, s2));
            check(joined >= 0, "the host joins through both seeds (" + joined + " s)");

            // An answering seed is kept: ten quiet minutes, both seeds in view throughout.
            long missing = 0;
            long lastPing = time.monoNanos();
            long longestGap = 0;
            long pings = wire.count("h", "s1", "PING");
            for (int i = 0; i < 600; i++) {
                time.advance(Duration.ofSeconds(1));
                if (!sees(host, s1) || !sees(host, s2)) missing++;
                long now = wire.count("h", "s1", "PING");
                if (now > pings) {
                    longestGap = Math.max(longestGap, time.monoNanos() - lastPing);
                    lastPing = time.monoNanos();
                    pings = now;
                }
            }
            longestGap = Math.max(longestGap, time.monoNanos() - lastPing);
            System.out.printf("answering seeds: %d pings to the first seed in 10 min, longest gap %d s%n",
                    wire.count("h", "s1", "PING"), seconds(longestGap));
            check(missing == 0, "answering seeds stay in view for ten quiet minutes (" + missing + " s missing)");
            check(seconds(longestGap) < 45, "never 45 s without a ping to a quiet seed: " + seconds(longestGap) + " s");

            // The first seed goes silent: no FIN, no answer, to anybody.
            long silentFrom = time.monoNanos();
            long pingsBefore = wire.count("h", "s1", "PING");
            wire.silent.add("s1");
            long firstPing = -1;
            long left = -1;
            for (int i = 0; i < 180 && left < 0; i++) {
                time.advance(Duration.ofSeconds(1));
                if (firstPing < 0 && wire.count("h", "s1", "PING") > pingsBefore) firstPing = time.monoNanos();
                if (!sees(host, s1)) left = time.monoNanos();
            }
            System.out.printf("silent seed: first ping after %d s, left after %d s (%d s after that ping)%n",
                    firstPing < 0 ? -1 : seconds(firstPing - silentFrom), left < 0 ? -1 : seconds(left - silentFrom),
                    firstPing < 0 || left < 0 ? -1 : seconds(left - firstPing));
            check(firstPing >= 0 && seconds(firstPing - silentFrom) <= 45, "a silent seed is pinged within 45 s");
            check(left >= 0, "the host leaves the silent seed");
            check(left >= 0 && firstPing >= 0 && seconds(left - firstPing) <= 10,
                    "the host leaves the silent seed soon after the unanswered ping");
            check(sees(host, s2), "the second seed is kept");

            // Fail-over: the host's new entry reaches the second seed with the first one silent.
            host.space.write(new SpaceHost.Document(Map.of("item", "after-failover")), Lease.of(Duration.ofHours(1)));
            long reached = until(time, Duration.ofSeconds(30),
                    () -> rows(s2).contains(Map.of("item", "after-failover")));
            check(reached >= 0, "the host replicates through the second seed after the first went silent");
            check(!"DOWN".equals(host.health().get("state")), "a lost seed never turns the loop DOWN");
        }
    }

    /**
     * Decision 1's second seed at the start: the first seed in the list is silent (frozen, no FIN) before the host
     * starts, so the only way in is the next seed in {@code --seed s1,s2}. With {@code --seed s1} alone the host would
     * never join: this is what the seed list adds, since a host joined through one answering seed learns the others
     * from it anyway.
     */
    static void firstSeedSilentAtStartOnVirtualTime() throws Exception {
        var time = VirtualTime.create();
        var wire = new Wire(time);
        var net = new SimNetwork();
        net.filter(null, null, wire);
        String group = "bb-first-silent-" + ProcessHandle.current().pid();
        try (var s1 = memHost(net, "s1", group, "", time.node());
             var s2 = memHost(net, "s2", group, "s1", time.node())) {
            check(until(time, Duration.ofSeconds(60), () -> sees(s1, s2) && sees(s2, s1)) >= 0,
                    "the two seeds form the group");
            wire.silent.add("s1");
            try (var host = memHost(net, "h", group, "s1,s2", time.node())) {
                long joined = until(time, Duration.ofSeconds(60), () -> sees(host, s2) && sees(s2, host));
                System.out.printf("first seed silent at start: joined through the second in %d virtual s%n", joined);
                check(joined >= 0 && joined <= 5, "a silent first seed: the host joins through the next (" + joined
                        + " s)");
                host.space.write(new SpaceHost.Document(Map.of("item", "via-second-seed")),
                        Lease.of(Duration.ofHours(1)));
                check(until(time, Duration.ofSeconds(30), () -> rows(s2).contains(Map.of("item", "via-second-seed")))
                        >= 0, "the host replicates through the second seed");
            }
        }
    }

    /**
     * Decision 1's wake rule: the host's seed is gone and the host is re-dialling it on its back-off (30 s by now)
     * when the laptop sleeps. The seed comes back during the sleep, knowing nothing of the host. At the wake the
     * host dials it at once rather than waiting out the rest of its back-off.
     */
    static void wakeDuringReconnectPauseOnVirtualTime() throws Exception {
        var time = VirtualTime.create();
        var net = new SimNetwork();
        var view = time.unwatchedNode(); // a held (suspended) node view cannot be the shared watchdog's
        String group = "bb-wake-" + ProcessHandle.current().pid();
        SpaceHost seed = memHost(net, "s1", group, "", time.node());
        try (var host = memHost(net, "h", group, "s1", view)) {
            check(until(time, Duration.ofSeconds(60), () -> sees(host, seed) && sees(seed, host)) >= 0,
                    "the host joins its seed");
            seed.close();
            long empty = until(time, Duration.ofSeconds(120), () -> host.runtime.membership().allMembers().isEmpty());
            check(empty >= 0, "the host's view empties once its seed is gone (" + empty + " s)");
            for (int i = 0; i < 120; i++) time.advance(Duration.ofSeconds(1)); // re-dialling, now every 30 s

            view.suspend();
            try (var back = memHost(net, "s1", group, "", time.node())) {
                for (int i = 0; i < 180; i++) time.advance(Duration.ofSeconds(1)); // three minutes asleep
                check(!sees(back, host), "the restarted seed does not know the sleeping host");
                long probes = host.node.wallStepStats().resumeRejoins();
                Duration slept = view.resume();
                long rejoined = until(time, Duration.ofSeconds(30), () -> sees(host, back) && sees(back, host));
                System.out.printf("wake after %s in a re-dial pause: rejoined in %d virtual s%n", slept, rejoined);
                check(host.node.wallStepStats().resumeRejoins() == probes + 1, "the wake raised one resume probe");
                check(rejoined >= 0 && rejoined <= 1, "the wake re-dials the seed at once (" + rejoined + " s)");
            }
        }
    }

    /**
     * Decision 2: the host's own rumor is lost on its link to the seed (every RUMOR from the host to the seed is
     * dropped), and the anti-entropy exchange with the seed repairs it: DIGEST, then PULL_RESP from the host.
     */
    static void lostRumorRepairedByDigestOnVirtualTime() throws Exception {
        var time = VirtualTime.create();
        var wire = new Wire(time);
        var net = new SimNetwork();
        net.filter(null, null, wire);
        String group = "bb-digest-" + ProcessHandle.current().pid();
        try (var seed = memHost(net, "s1", group, "", time.node());
             var host = memHost(net, "h", group, "s1", time.node())) {
            check(until(time, Duration.ofSeconds(60), () -> sees(host, seed) && sees(seed, host)) >= 0,
                    "the host joins its seed");
            wire.dropped.add("h>s1:RUMOR");
            long drops = wire.drops.get();
            long digests = wire.count("s1", "h", "DIGEST") + wire.count("h", "s1", "DIGEST");
            long answers = wire.count("h", "s1", "PULL_RESP");
            host.space.write(new SpaceHost.Document(Map.of("item", "lost-rumor")), Lease.of(Duration.ofHours(1)));
            time.runDue();
            check(wire.drops.get() > drops, "the host's rumor was dropped on its only link to the seed");
            check(!rows(seed).contains(Map.of("item", "lost-rumor")), "the seed did not get the dropped rumor");
            long repaired = until(time, Duration.ofSeconds(120),
                    () -> rows(seed).contains(Map.of("item", "lost-rumor")));
            long seedDigests = wire.count("s1", "h", "DIGEST");
            System.out.printf("lost rumor repaired in %d virtual s: DIGEST s1>h %d h>s1 %d, PULL_RESP h>s1 %d%n",
                    repaired, seedDigests, wire.count("h", "s1", "DIGEST"), wire.count("h", "s1", "PULL_RESP"));
            check(repaired >= 0, "the lost rumor is repaired through anti-entropy");
            check(wire.count("s1", "h", "DIGEST") + wire.count("h", "s1", "DIGEST") > digests,
                    "digests were exchanged");
            check(wire.count("h", "s1", "PULL_RESP") > answers, "the host answered with the missing delta");
        }
    }

    /** The gaps (ms) between consecutive instants. */
    private static List<Long> gaps(List<Long> instants) {
        var out = new ArrayList<Long>();
        for (int i = 1; i < instants.size(); i++) out.add(instants.get(i) - instants.get(i - 1));
        return out;
    }


    /**
     * Round 2b decisions 1 and 3 as the host gets them from the core: with an empty view the host re-dials its seeds
     * (each dial carries its self-ad RUMOR, so the wire's RUMOR instants to a seed are its dial instants). Both seeds
     * are silent (registered, dropping every frame) and never members, so no lost-member retry targets them: what
     * reaches them is the seed re-dial alone. The checks hold on today's core (an immediate dial, then waits of 10, 20,
     * 30, 30 s: its 5 s slot is spent in the same instant as the first dial) and on the owner's table (5, 10, 20, 30 s,
     * then 5 s again, +/-10 %): every wait inside the table's bands, growing from the first slot; every seed dialled
     * in the same pass, in list order and at most 250 ms apart (the harmonized stagger of 2026-11-23; today's core
     * dials both in the same instant); the waits restarting
     * from the first slot after a member answered; a wake dialling at once. The table's exact slots, its wrap and the
     * reset on a wake are the core round's to assert: they fail on today's core.
     */
    static void seedRedialCadenceOnVirtualTime() throws Exception {
        var time = VirtualTime.create();
        var wire = new Wire(time);
        var net = new SimNetwork();
        net.filter(null, null, wire);
        var view = time.unwatchedNode();
        String group = "bb-redial-" + ProcessHandle.current().pid();
        wire.silent.add("s1");
        wire.silent.add("s3");
        var open = new java.util.concurrent.atomic.AtomicInteger(); // links the host holds open to s1
        try (var l1 = net.register("s1").listen("s1", connection -> { // answers nothing: frames are dropped
                 open.incrementAndGet();
                 connection.onClose(open::decrementAndGet);
             });
             var l3 = net.register("s3").listen("s3", connection -> { });
             var host = memHost(net, "h", group, "s1,s3", view)) {
            long start = time.monoNanos();
            for (int i = 0; i < 180; i++) time.advance(Duration.ofSeconds(1));
            List<Long> s1 = wire.instants("h", "s1", "RUMOR", start);
            List<Long> s3 = wire.instants("h", "s3", "RUMOR", start);
            List<Long> joining = gaps(s1);
            System.out.printf("seed re-dials while joining, gaps in ms: %s%n", joining);
            // Measured, not asserted (the core round's): today each pass opens a fresh link to a seed that never
            // answers and none is closed before the host is, and the join's first pass dials each seed twice.
            System.out.printf("links held open to silent s1 after %d passes: %d; RUMOR frames to s1: %d%n",
                    s1.size(), open.get(), wire.count("h", "s1", "RUMOR"));
            // Harmonized decision 2 (2026-11-23): seeds in list order, 250 ms apart, the next one at once on a refusal.
            // Silent s1 accepts and never answers, so s3 starts within 250 ms of it in every pass; today's core
            // dials both in the same instant (0 ms), which also holds.
            List<Long> stagger = new ArrayList<>();
            for (int i = 0; i < Math.min(s1.size(), s3.size()); i++) stagger.add(s3.get(i) - s1.get(i));
            System.out.printf("second seed's start after the first, per pass, in ms: %s%n", stagger);
            check(!s1.isEmpty() && Math.abs(s1.size() - s3.size()) <= 1
                    && stagger.stream().allMatch(d -> d >= 0 && d <= 300),
                    "every pass dials the seeds in list order, the second within 250 ms of the first: " + s1 + " / " + s3);
            check(joining.size() >= 4, "the host keeps re-dialling its silent seeds: " + joining);
            // A gap from one pass's first dial to the next is the pass itself and then the table's wait: s1, s3 250 ms
            // later, the pass judged failed 250 ms after that (SPEC v0.1.37 §9.4), so 500 ms of every gap is the
            // pass. The final gate's run (srad/agentspaces-event-loop.md §10.49) read 33,444 ms, a 30 s slot spread
            // +9.8 % plus the pass; the band read the gap as the wait alone and failed whenever the spread came high.
            long pass = 2 * 250;
            check(joining.stream().allMatch(g -> g >= 4_500 + pass && g <= 33_000 + pass + 250),
                    "every re-dial gap is the pass (500 ms) and a table slot's band, 5 s - 10 % to 30 s + 10 %: "
                            + joining);
            check(joining.size() >= 3 && joining.get(1) > joining.get(0) && joining.get(2) > joining.get(1),
                    "the waits grow from the first slot: " + joining);

            try (var s2 = memHost(net, "s2", group, "h", time.node())) {
                check(until(time, Duration.ofSeconds(60), () -> sees(host, s2) && sees(s2, host)) >= 0,
                        "a member arrives and the host admits it");
                long inView = time.monoNanos();
                for (int i = 0; i < 60; i++) time.advance(Duration.ofSeconds(1));
                check(wire.instants("h", "s1", "RUMOR", inView + 1).isEmpty(), "no seed re-dial while a member is in view");
                wire.silent.add("s2");
                long empty = until(time, Duration.ofSeconds(120), () -> host.runtime.membership().allMembers().isEmpty());
                check(empty >= 0, "the host's view empties once the member is silent (" + empty + " s)");
                long emptied = time.monoNanos();
                for (int i = 0; i < 60; i++) time.advance(Duration.ofSeconds(1));
                List<Long> after = wire.instants("h", "s1", "RUMOR", emptied - Duration.ofSeconds(1).toNanos());
                List<Long> restarted = gaps(after);
                System.out.printf("seed re-dials after a member answered and left, gaps in ms: %s%n", restarted);
                check(!after.isEmpty() && after.get(0) - Duration.ofNanos(emptied).toMillis() <= 5_500,
                        "the first re-dial comes within 5 s of the view emptying: " + after);
                // The 10 and 20 s slots +10 %: true whether the emptied view dials at once and then waits the first
                // slot (5, 10) or waits it first (10, 20, today's core); false if the position kept the 30 s slot.
                check(restarted.size() >= 2 && restarted.get(0) <= 11_000 && restarted.get(1) <= 22_000,
                        "after an answer the waits restart from the first slots: " + restarted + " vs " + joining);

                for (int i = 0; i < 120; i++) time.advance(Duration.ofSeconds(1)); // re-dialling on the 30 s slot
                view.suspend();
                for (int i = 0; i < 180; i++) time.advance(Duration.ofSeconds(1));
                view.resume();
                long woke = Duration.ofNanos(time.monoNanos()).toMillis();
                time.runDue();
                for (int i = 0; i < 60; i++) time.advance(Duration.ofSeconds(1));
                List<Long> wake = wire.instants("h", "s1", "RUMOR", Duration.ofMillis(woke).toNanos());
                System.out.printf("seed re-dials from the wake at %d ms: %s (gaps %s)%n", woke, wake, gaps(wake));
                check(!wake.isEmpty() && wake.get(0) - woke <= 1_000, "a wake re-dials the seeds at once: " + wake);
                check(gaps(wake).stream().allMatch(g -> g <= 33_000), "no wait over 33 s after a wake: " + gaps(wake));
            }
        }
    }


    /**
     * Harmonized decision 3 (2026-11-23) as the host gets it from the core: the laptop sleeps while the host is linked
     * to two seeds, and the first seed goes silent during the sleep (no FIN: a moved network or a frozen process). At
     * the wake the host pings that seed, leaves it on silence and keeps the second. The owner's rule for a dial-only
     * client is a PING at the wake and fail-over after the 2 s ping timeout; the host is a listening member, so the
     * core's direct-then-indirect probe decides. The checks hold on today's core; the exact "ping at the wake, out
     * in 2 s" is the core round's to assert.
     */
    static void wakeWhileLinkedOnVirtualTime() throws Exception {
        var time = VirtualTime.create();
        var wire = new Wire(time);
        var net = new SimNetwork();
        net.filter(null, null, wire);
        var view = time.unwatchedNode(); // a held (suspended) node view cannot be the shared watchdog's
        String group = "bb-wake-linked-" + ProcessHandle.current().pid();
        try (var s1 = memHost(net, "s1", group, "", time.node());
             var s2 = memHost(net, "s2", group, "s1", time.node());
             var host = memHost(net, "h", group, "s1,s2", view)) {
            check(until(time, Duration.ofSeconds(60),
                    () -> sees(host, s1) && sees(host, s2) && sees(s1, host) && sees(s2, host)) >= 0,
                    "the host links to both seeds");
            view.suspend();
            wire.silent.add("s1");
            for (int i = 0; i < 180; i++) time.advance(Duration.ofSeconds(1)); // three minutes asleep
            long probes = host.node.wallStepStats().resumeRejoins();
            view.resume();
            long woke = time.monoNanos();
            long left = until(time, Duration.ofSeconds(60), () -> !sees(host, s1));
            List<Long> pings = wire.instants("h", "s1", "PING", woke);
            long firstPing = pings.isEmpty() ? -1 : pings.get(0) - Duration.ofNanos(woke).toMillis();
            long back = until(time, Duration.ofSeconds(30), () -> sees(host, s2) && sees(s2, host));
            System.out.printf("wake while linked: resume probes +%d, first ping to the silent seed %d ms after the"
                    + " wake, left it in %d virtual s, second seed linked after %d more s%n",
                    host.node.wallStepStats().resumeRejoins() - probes, firstPing, left, back);
            check(firstPing >= 0 && firstPing <= 2_000, "the wake pings the silent seed within 2 s: " + pings);
            check(left >= 0 && left <= 5, "the host leaves the seed that stayed silent after the wake (" + left + " s)");
            check(back >= 0, "the host is linked to the second seed after the wake (" + back + " s)");
            check(!"DOWN".equals(host.health().get("state")), "a wake while linked never turns the loop DOWN");
        }
    }

    /**
     * Final-round decision 3 (2026-11-23) as the host gets it from the core: a frozen process (SIGSTOP, a long GC or
     * VM pause). The host's loop wakes 90 s late while its monotonic and wall clocks moved together, so no wall step is
     * raised. Nothing reached it while frozen (its seeds' frames were lost, as a stale buffer is). The late wake is a
     * wake: one resume, the seed PINGed at once, and its two members, whose last-heard is now twice the member TTL old
     * only because the host was frozen, are probed rather than dropped: each keeps its stay in the host's view. A
     * 20 s freeze is under the 30 s bound and is no wake. Fails on a core that knows a wake only by a wall step.
     */
    @SuppressWarnings("unchecked")
    static void frozenProcessOnVirtualTime() throws Exception {
        var time = VirtualTime.create();
        var wire = new Wire(time);
        var net = new SimNetwork();
        net.filter(null, null, wire);
        var view = time.unwatchedNode(); // a held (frozen) node view cannot be the shared watchdog's
        var http = HttpClient.newHttpClient();
        var json = new ObjectMapper();
        String group = "bb-frozen-" + ProcessHandle.current().pid();
        try (var s1 = memHost(net, "s1", group, "", time.node());
             var s2 = memHost(net, "s2", group, "s1", time.node());
             var host = memHost(net, "h", group, "s1,s2", view)) {
            check(until(time, Duration.ofSeconds(60),
                    () -> sees(host, s1) && sees(host, s2) && sees(s1, host) && sees(s2, host)) >= 0,
                    "frozen: the host links to both seeds");
            for (int i = 0; i < 30; i++) time.advance(Duration.ofSeconds(1));

            // A 20 s freeze: under the 30 s bound, no wake.
            long resumes = host.node.seedLinkStats().resumes();
            view.freeze();
            for (int i = 0; i < 20; i++) time.advance(Duration.ofSeconds(1));
            view.resume();
            time.runDue();
            check(host.node.seedLinkStats().resumes() == resumes, "a 20 s freeze is no wake: "
                    + host.node.seedLinkStats());
            for (int i = 0; i < 30; i++) time.advance(Duration.ofSeconds(1));

            // A 90 s freeze, twice the member TTL: nothing reaches the frozen host, and its clocks move together.
            long stay1 = host.runtime.membership().joinedAtMillis(s1.node.peerId());
            long stay2 = host.runtime.membership().joinedAtMillis(s2.node.peerId());
            long steps = host.node.wallStepStats().steps();
            var before = host.node.seedLinkStats();
            view.freeze();
            wire.silent.add("h");
            for (int i = 0; i < 90; i++) time.advance(Duration.ofSeconds(1));
            wire.silent.remove("h");
            view.resume();
            long woke = time.monoNanos();
            time.runDue();
            var atWake = host.node.seedLinkStats();
            boolean keptAtWake = host.runtime.membership().joinedAtMillis(s1.node.peerId()) == stay1
                    && host.runtime.membership().joinedAtMillis(s2.node.peerId()) == stay2;
            long dropped = 0;
            for (int i = 0; i < 10; i++) {
                time.advance(Duration.ofSeconds(1));
                if (host.runtime.membership().joinedAtMillis(s1.node.peerId()) != stay1
                        || host.runtime.membership().joinedAtMillis(s2.node.peerId()) != stay2) dropped++;
            }
            List<Long> pings = wire.instants("h", "s1", "PING", woke);
            long firstPing = pings.isEmpty() ? -1 : pings.get(0) - Duration.ofNanos(woke).toMillis();
            long back = until(time, Duration.ofSeconds(30), () -> sees(s1, host) && sees(s2, host));
            var after = host.node.seedLinkStats();
            System.out.printf("frozen 90 s: wall steps +%d, resumes +%d, wake pings +%d, first PING to s1 %d ms after"
                            + " the wake, members kept at the wake %s, seconds with a member re-admitted %d, seeds"
                            + " hold the host again after %d s%n",
                    host.node.wallStepStats().steps() - steps, atWake.resumes() - before.resumes(),
                    after.wakePings() - before.wakePings(), firstPing, keptAtWake, dropped, back);
            check(host.node.wallStepStats().steps() == steps, "a freeze raises no wall step");
            check(atWake.resumes() == before.resumes() + 1, "a loop wake 90 s late is a wake: one resume: " + atWake);
            // wakePings counts the wake's own PING to the seed link's member; a PING the routine probe happened to
            // aim at s1 (its target is random) would not count.
            check(after.wakePings() == before.wakePings() + 1 && firstPing >= 0 && firstPing <= 2_000,
                    "the frozen wake PINGs the seed within 2 s: " + pings + ", " + after);
            check(keptAtWake && dropped == 0, "members older than the TTL only because the host was frozen are probed,"
                    + " not dropped (" + dropped + " s with a new stay)");
            check(back >= 0, "the seeds that dropped the frozen host hold it again (" + back + " s)");
            Map<String, Object> health = get(http, json, host.consolePort, SpaceHost.HEALTH_PANEL);
            check(health.get("resumes") instanceof Number n && n.longValue() == after.resumes()
                    && after.resumes() > before.resumes(), "bb as health counts the frozen wake: " + health);
            check(!"DOWN".equals(host.health().get("state")), "a freeze never turns the loop DOWN: " + host.health());
        }
    }

    /**
     * Final-round decision 5 (2026-11-23) as the host gets it from the core: the dead-link rule holds every link
     * dialed to a seed, not only on dial-only nodes. The host listens and dials its seeds. Its link to the first seed
     * goes silent both ways (no FIN) while that seed stays alive to everybody else, so the membership's indirect
     * probe keeps it in view and only the dead-link rule notices the link: nothing arrives on it for 45 s, the core
     * PINGs on it, nothing answers in 2 s, and it is closed and counted. The host keeps replicating through the second
     * seed. Over ten quiet minutes before the cut, an answering link is never closed. Fails on a core that applies the
     * rule to dial-only nodes alone.
     */
    @SuppressWarnings("unchecked")
    static void deadLinkOnListeningHostOnVirtualTime() throws Exception {
        var time = VirtualTime.create();
        var wire = new Wire(time);
        var net = new SimNetwork();
        net.filter(null, null, wire);
        var http = HttpClient.newHttpClient();
        var json = new ObjectMapper();
        String group = "bb-dead-link-" + ProcessHandle.current().pid();
        try (var s1 = memHost(net, "s1", group, "", time.node());
             var s2 = memHost(net, "s2", group, "s1", time.node());
             var host = memHost(net, "h", group, "s1,s2", time.node())) {
            check(until(time, Duration.ofSeconds(60),
                    () -> sees(host, s1) && sees(host, s2) && sees(s1, host) && sees(s2, host) && sees(s1, s2)) >= 0,
                    "dead link: the host joins through both seeds");
            for (int i = 0; i < 600; i++) time.advance(Duration.ofSeconds(1)); // ten quiet minutes
            var quiet = host.node.seedLinkStats();
            check(quiet.linksSilent() == 0, "an answering seed link is never closed: " + quiet);

            long cutAt = time.monoNanos();
            wire.cut.add("h|s1");
            long closed = -1;
            for (int i = 0; i < 120 && closed < 0; i++) {
                time.advance(Duration.ofSeconds(1));
                if (host.node.seedLinkStats().linksSilent() > quiet.linksSilent()) closed = time.monoNanos();
            }
            var after = host.node.seedLinkStats();
            System.out.printf("dead link on a listening host: closed %d s after the cut, seed pings +%d, links silent"
                            + " +%d, s1 in the host's view %s%n", closed < 0 ? -1 : seconds(closed - cutAt),
                    after.seedPings() - quiet.seedPings(), after.linksSilent() - quiet.linksSilent(), sees(host, s1));
            check(after.seedPings() > quiet.seedPings(), "the core PINGs the silent seed link: " + after);
            check(closed >= 0 && seconds(closed - cutAt) <= 50,
                    "the silent seed link is closed within 45 s + 2 s (+ a cycle): "
                            + (closed < 0 ? "never" : seconds(closed - cutAt) + " s"));

            host.space.write(new SpaceHost.Document(Map.of("item", "after-dead-link")), Lease.of(Duration.ofHours(1)));
            check(until(time, Duration.ofSeconds(30), () -> rows(s2).contains(Map.of("item", "after-dead-link"))) >= 0,
                    "the host replicates through the second seed after its first seed's link went dead");
            Map<String, Object> health = get(http, json, host.consolePort, SpaceHost.HEALTH_PANEL);
            check(health.get("linksSilent") instanceof Number n && n.longValue() >= 1,
                    "bb as health counts the closed link: " + health);
            check(!"DOWN".equals(host.health().get("state")), "a dead link never turns the loop DOWN");
        }
    }

    @SuppressWarnings("unchecked")
    private static boolean ownSpaceAdvertised(HttpClient http, ObjectMapper json, SpaceHost host) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + host.consolePort + "/api/v1/ads"))
                .timeout(Duration.ofSeconds(5)).build();
        var body = http.send(request, HttpResponse.BodyHandlers.ofString()).body();
        var ads = (List<Map<String, Object>>) json.readValue(body, Map.class).get("ads");
        return ads != null && !ads.isEmpty();
    }

    private static Map<String, Object> get(HttpClient http, ObjectMapper json, int port, String panel)
            throws Exception {
        return json.readValue(fetch(http, port, panel), Map.class);
    }

    private static List<?> getList(HttpClient http, ObjectMapper json, int port, String panel) throws Exception {
        return json.readValue(fetch(http, port, panel), List.class);
    }

    private static String fetch(HttpClient http, int port, String panel) throws Exception {
        var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + "/api/v1/panels/" + panel
                + "/data")).timeout(Duration.ofSeconds(5)).build();
        var response = http.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() != 200) throw new AssertionError("HTTP " + response.statusCode() + " for " + panel);
        return response.body();
    }

    public static void main(String[] args) throws Exception {
        membershipDefaults();
        options();
        ttlFloor();
        escalation();
        liveHostOnVirtualTime();
        laptopSleepAndClockStepsOnVirtualTime();
        deadSeedOnVirtualTime();
        firstSeedSilentAtStartOnVirtualTime();
        wakeDuringReconnectPauseOnVirtualTime();
        lostRumorRepairedByDigestOnVirtualTime();
        seedRedialCadenceOnVirtualTime();
        wakeWhileLinkedOnVirtualTime();
        frozenProcessOnVirtualTime();
        deadLinkOnListeningHostOnVirtualTime();
        failures.forEach(f -> System.err.println("FAIL: " + f));
        System.out.printf("%d checks, %d failures%n", checks, failures.size());
        System.exit(failures.isEmpty() ? 0 : 1);
    }
}
