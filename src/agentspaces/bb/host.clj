;; Copyright 2026 Bad Monkey, Inc.
;; Licensed under the Apache License, Version 2.0.
(ns agentspaces.bb.host
  (:require [babashka.fs :as fs]
            [babashka.process :as process]
            [cheshire.core :as json]
            [clojure.string :as str]))

(def usage
  "bb as serve [SPACE] [--group FOUNDING-TEXT] [--port PORT] [--console-port PORT]
            [--seed HOST:PORT[,HOST:PORT...]] [--entry JSON-OBJECT] [--lease ISO-8601-DURATION]
            [--lease-reason TEXT] [--ttl lenient|strict] [--watchdog report|exit]
Defaults: main, agentspaces-bb-v1, TCP 7701, console 8080 (both loopback), lease PT1H,
lenient TTL floor, watchdog report. A lease under 60 s warns, or stops a strict host,
unless --lease-reason says why. Several seeds are tried in order; a silent one is left
for the next.")

(def ^:private option-names
  #{"--group" "--seed" "--port" "--console-port" "--entry" "--lease" "--lease-reason" "--ttl" "--watchdog"})

(def ^:private entry-lease-key
  "The TTL floor's key for the startup document's lease (SpaceHost.ENTRY_LEASE_KEY)."
  "agentspaces.bb.entry-lease")

(defn- lease [s]
  (let [d (try (java.time.Duration/parse s) (catch Exception _ nil))]
    (when-not (and d (pos? (.toMillis d)))
      (throw (ex-info (str "Expected --lease as a positive ISO-8601 duration such as PT1H, not " s) {})))
    (str d)))

(defn- port [s]
  (let [n (parse-long s)]
    (when-not (and n (<= 1 n 65535))
      (throw (ex-info (str "Invalid port " s) {})))
    n))

(defn- parse-options [args]
  (let [named? (and (seq args) (not (str/starts-with? (first args) "--")))
        space (if named? (first args) "main")
        options (if named? (rest args) args)]
    (when (or (str/blank? space) (odd? (count options))) (throw (ex-info usage {})))
    (let [pairs (partition 2 options)
          opts (into {} (map vec pairs))]
      (when-not (and (every? option-names (keys opts)) (= (count opts) (count pairs)))
        (throw (ex-info usage {})))
      [space opts])))

(defn host-props
  "The JVM system properties for the host: the core's own names for the TTL floor and the watchdog."
  [args]
  (let [[_ opts] (parse-options args)
        ttl (get opts "--ttl" "lenient")
        watchdog (get opts "--watchdog" "report")
        reason (get opts "--lease-reason")]
    (when-not (#{"lenient" "strict"} ttl) (throw (ex-info "Expected --ttl lenient or strict" {})))
    (when-not (#{"report" "exit"} watchdog) (throw (ex-info "Expected --watchdog report or exit" {})))
    (when (and (contains? opts "--lease-reason") (or (str/blank? reason) (not (contains? opts "--lease"))))
      (throw (ex-info "--lease-reason needs a non-blank reason and --lease" {})))
    (cond-> [(str "-Dagentspaces.ttl.strict=" (= ttl "strict"))
             (str "-Dagentspaces.watchdog.escalation=" watchdog)]
      reason (conj (str "-Dagentspaces.ttl.expert-overrides." entry-lease-key "=" reason)))))

(defn host-args
  "Validate the listener arguments before resolving any JVM dependencies."
  [args]
  (let [[space opts] (parse-options args)
        group (get opts "--group" "agentspaces-bb-v1")
        seed (get opts "--seed" "")
        tcp (port (get opts "--port" "7701"))
        http (port (get opts "--console-port" "8080"))]
    (when (or (str/blank? group) (= tcp http))
      (throw (ex-info usage {})))
    (when (and (contains? opts "--lease") (not (contains? opts "--entry")))
      (throw (ex-info "--lease sets the --entry document's lease and needs --entry" {})))
    (when (contains? opts "--seed")
      (doseq [one (str/split seed #"," -1)]
        (let [[_ p] (re-matches #"[^:/,\s]+:([0-9]+)" one)]
          (when-not p (throw (ex-info "Expected --seed HOST:PORT[,HOST:PORT...]" {})))
          (port p))))
    (cond-> [space group (str tcp) (str http) seed]
      (contains? opts "--entry")
      (conj (let [value (json/parse-string-strict (opts "--entry"))]
              (when-not (map? value) (throw (ex-info "--entry requires a JSON object" {})))
              (json/generate-string value)))
      (contains? opts "--lease") (conj (lease (opts "--lease"))))))

(defn serve!
  "Replace the CLI process with a foreground AgentSpaces peer."
  [args]
  (let [argv (host-args args)
        props (host-props args)
        cp (:out (process/shell {:out :string} "clojure" "-Srepro" "-Spath"))
        java (or (fs/which "java") (throw (ex-info "Hosting requires JDK 21+" {})))]
    (process/exec (-> [(str java)] (into props) (into ["-cp" (str/trim cp) "host/agentspaces/bb/SpaceHost.java"]) (into argv)))))
