(ns multi-agent
  "Run three research turns in parallel, then pass their findings to an
  analyst and the analysis to a writer. Each agent has its own session."
  (:require [clojure.core.async :as a]
            [clojure.string :as str]
            [copilot.sdk :as copilot]
            [copilot.sdk.helpers :as h]))

(def client-options
  {:mode :empty :base-directory "target/copilot-demo" :github {:use-logged-in-user? true}})

(defn- agent-options [name prompt]
  {:tools {:available-tools []}
   :agents {:definitions [{:name name :prompt prompt :tools []}] :selected name}})

(def researcher (agent-options "researcher" "Report one concise finding on the given topic."))
(def analyst (agent-options "analyst" "Identify patterns across the findings in two sentences."))
(def writer (agent-options "writer" "Write a short executive summary of the analysis."))

(defn- research [client topics]
  (copilot/with-session [s1 client researcher]
    (copilot/with-session [s2 client researcher]
      (copilot/with-session [s3 client researcher]
        ;; Start every turn before waiting for any of them.
        (let [replies (mapv #(copilot/start-turn! %1 (str "Research: " %2)) [s1 s2 s3] topics)]
          (try
            (mapv (fn [topic reply]
                    (let [finding (get-in (copilot/await!! reply) [:data :content])]
                      (println "Finding:" topic "-" finding)
                      (str topic ": " finding)))
                  topics replies)
            ;; If one turn fails, stop waiting for the others before the sessions close.
            (finally (run! a/close! replies))))))))

(defn- ask [client options prompt]
  (copilot/with-session [session client options]
    (h/query!! session prompt)))

(defn -main []
  (copilot/with-client [client client-options]
    (let [findings (research client ["functional programming benefits" "immutable data structures"
                                     "concurrent programming challenges"])
          analysis (ask client analyst (str "Analyze these findings:\n" (str/join "\n" findings)))]
      (println "Analysis:" analysis)
      (println "Summary:" (ask client writer (str "Summarize this analysis:\n" analysis))))))
