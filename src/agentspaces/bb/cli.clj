;; Copyright 2026 Bad Monkey, Inc.
;; Licensed under the Apache License, Version 2.0.
(ns agentspaces.bb.cli
  (:require [agentspaces.bb.client :as client]
            [agentspaces.bb.host :as host]
            [cheshire.core :as json]))

(def usage
  (str host/usage "\n\nbb as overview|peers|ads|spaces|panels|health
bb as space NAME
bb as panel ID
bb as entries PANEL [JSON-FIELD-MAP]
Set AGENTSPACES_URL to the console base URL (default http://127.0.0.1:8080).
health exits 1 when the host's watchdog has escalated its loop (state DOWN)."))

(defn run [url [command & args]]
  (let [op (keyword command)]
    (cond
      (and (#{:overview :peers :ads :spaces :panels} op) (empty? args))
      (client/query url op)

      (and (= :health op) (empty? args))
      (client/health url)

      (and (#{:space :panel} op) (= 1 (count args)))
      (client/query url op (first args))

      (and (= :entries op) (<= 1 (count args) 2))
      (let [fields (json/parse-string-strict (or (second args) "{}"))]
        (when-not (map? fields)
          (throw (ex-info "Expected a JSON object for the field filter" {})))
        (client/entries url (first args) fields))

      :else (throw (ex-info usage {})))))

(defn status
  "The exit status for a command's result: 1 for a health check whose loop is DOWN, else 0."
  [[command] result]
  (if (and (= "health" command) (client/down? result)) 1 0))

(defn -main [& args]
  (if (or (empty? args) (= ["--help"] args))
    (println usage)
    (try
      (if (= "serve" (first args))
        (if (= ["--help"] (rest args)) (println host/usage) (host/serve! (rest args)))
        (let [result (run (or (System/getenv "AGENTSPACES_URL") "http://127.0.0.1:8080") args)
              code (status args result)]
          (println (json/generate-string result))
          (when-not (zero? code)
            (binding [*out* *err*] (println "The host's node loop is DOWN:" (get result "reasons")))
            (System/exit code))))
      (catch Exception e
        (binding [*out* *err*] (println (ex-message e)))
        (System/exit 1)))))
