;; Copyright 2026 Bad Monkey, Inc.
;; Licensed under the Apache License, Version 2.0.
(require '[agentspaces.bb.cli :as cli]
         '[agentspaces.bb.client :as client]
         '[agentspaces.bb.host :as host]
         '[babashka.http-client :as http]
         '[clojure.test :refer [deftest is run-tests]])

(deftest tuple-query
  (with-redefs [http/get (fn [url opts]
                           (is (= "http://fleet/api/v1/panels/order%20list/data" url))
                           (is (false? (:throw opts)))
                           {:status 200 :body "[{\"item\":\"kite\"},{\"item\":null},{}]"})]
    (let [run #(cli/run "http://fleet/" ["entries" "order list" %])]
      (is (= [{"item" "kite"}] (run "{\"item\":\"kite\"}")))
      (is (= [{"item" nil}] (run "{\"item\":null}")))
      (is (= [] (run "{\"item\":\"boat\"}"))))))

(deftest failures
  (with-redefs [http/get (constantly {:status 404})]
    (is (thrown-with-msg? Exception #"HTTP 404" (cli/run "http://fleet" ["space" "missing"]))))
  (is (thrown? Exception (cli/run "unused" ["entries" "orders" "[]"])))
  (is (thrown? Exception (cli/run "unused" ["space" ".."]))))

(deftest serve-options
  (is (= ["main" "agentspaces-bb-v1" "7701" "8080" ""] (host/host-args [])))
  (is (= ["orders" "shop-v1" "7712" "8082" "localhost:7711" "{\"id\":1}"]
         (host/host-args ["orders" "--group" "shop-v1" "--port" "7712"
                          "--console-port" "8082" "--seed" "localhost:7711"
                          "--entry" "{\"id\":1}"])))
  (is (= ["main" "agentspaces-bb-v1" "7701" "8080" "a:7711,b:7712"]
         (host/host-args ["--seed" "a:7711,b:7712"])) "seeds in the order they are tried")
  (doseq [args [["--port" "0"] ["--port" "8080"] ["--port"] ["--seed" "abc"]
                ["--seed" "a:7711,"] ["--seed" "a:7711,,b:1"] ["--seed" "a:7711,b"] ["--seed" "a:7711,b:0"]
                ["--entry" "[]"] ["--foo" "x"] ["--port" "123" "--port" "456"]]]
    (is (thrown? Exception (host/host-args args)))))

(deftest serve-timing-options
  (is (= ["main" "agentspaces-bb-v1" "7701" "8080" "" "{\"id\":1}" "PT1M30S"]
         (host/host-args ["--entry" "{\"id\":1}" "--lease" "PT90S"])))
  (is (= ["-Dagentspaces.ttl.strict=false" "-Dagentspaces.watchdog.escalation=report"] (host/host-props [])))
  (is (= ["-Dagentspaces.ttl.strict=true" "-Dagentspaces.watchdog.escalation=exit"
          "-Dagentspaces.ttl.expert-overrides.agentspaces.bb.entry-lease=demo, short on purpose"]
         (host/host-props ["orders" "--ttl" "strict" "--watchdog" "exit" "--entry" "{}"
                           "--lease" "PT30S" "--lease-reason" "demo, short on purpose"])))
  (doseq [args [["--lease" "PT1H"]                          ; a lease without its entry
                ["--entry" "{}" "--lease" "1h"]              ; not ISO-8601
                ["--entry" "{}" "--lease" "PT0S"]            ; not positive
                ["--entry" "{}" "--lease" "-PT5M"]]]
    (is (thrown? Exception (host/host-args args))))
  (doseq [args [["--ttl" "loose"] ["--watchdog" "restart"]
                ["--entry" "{}" "--lease-reason" "why"]       ; a reason with no lease
                ["--entry" "{}" "--lease" "PT30S" "--lease-reason" " "]]]
    (is (thrown? Exception (host/host-props args)))))

(deftest health-check
  (let [served (atom nil)
        fetch (fn [doc] (with-redefs [http/get (fn [url _] (reset! served url) {:status 200 :body doc})]
                          (cli/run "http://fleet" ["health"])))]
    (let [ok (fetch "{\"state\":\"OK\",\"reasons\":[],\"memberTtlMillis\":45000}")]
      (is (= "http://fleet/api/v1/panels/loop-health/data" @served))
      (is (= 45000 (get ok "memberTtlMillis")))
      (is (zero? (cli/status ["health"] ok))))
    (is (zero? (cli/status ["health"] (fetch "{\"state\":\"DEGRADED\",\"reasons\":[\"stretch 2\"]}"))))
    (let [down (fetch "{\"state\":\"DOWN\",\"reasons\":[\"loop wedged\"]}")]
      (is (client/down? down))
      (is (= 1 (cli/status ["health"] down))))
    (is (zero? (cli/status ["panel" "x"] {"state" "DOWN"})) "only health reads the state")
    (doseq [doc ["[]" "{\"state\":\"FINE\"}" "{}"]]
      (is (thrown? Exception (fetch doc)))))
  (is (thrown? Exception (cli/run "unused" ["health" "extra"]))))

(let [{:keys [fail error]} (run-tests)]
  (System/exit (if (zero? (+ fail error)) 0 1)))
