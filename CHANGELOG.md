# Changelog

## 0.1.0 (unreleased)

- Query Fleet Console documents and filter panel entries from the CLI or Babashka scripts.
- Host an advertised, replicated development space and join another peer through a TCP seed.
- Include a loopback replication test and a source distribution.
- Keep the core's event-loop timing in the host (SPEC v0.1.36). The host joins with the membership defaults: a member TTL of 45 s or 1.5 quiet probe cycles, and its own keepalive inside 30 s. It checks its TTLs against the 60 s floor at start (`--lease`, `--lease-reason`, `--ttl strict`) and takes `--watchdog report|exit`.
- The space advertisement is renewed every 10 minutes and after a forward clock step. Before, it was published once at start, so the space left every discovery list 15 minutes later. The host first did this itself; the 0.7.0 core now renews every replicated space's advertisement, so the host defers to it and runs no renewal of its own.
- The `loop-health` panel also reports `resumes`: the core's resume probes after a wake, a forward clock step of more than 30 s, or a loop wake more than 30 s late. The name is the one every AgentSpaces client uses for this counter.
- The `loop-health` panel also reports the core's other seed-link counters: `seedDials`, `lateSeedChannels`, `seedPings`, `wakePings`, `linksSilent` and `introductionsUnanswered`. The host gets two more rules from the 0.7.0 core. A link it dialed to a seed and that goes quiet is PINGed and closed when it stays silent (the dead-link rule, now on listening nodes too). A loop that wakes more than 30 s late, as after a frozen process, is a wake: the seed is PINGed and every member is probed before any is judged.
- `--seed` takes several seeds separated by commas (`HOST:PORT,HOST:PORT`), tried in order. A seed that goes silent is left after an unanswered probe, and the host carries on through the next one.
- `bb as health` reads the host's `loop-health` panel and exits 1 when the loop is DOWN.
- `bb test-host` checks the host on virtual time.
