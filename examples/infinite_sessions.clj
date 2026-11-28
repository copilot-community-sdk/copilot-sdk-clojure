(ns infinite-sessions
  "Keep a conversation open across turns and look for compaction events in its history."
  (:require [clojure.string :as str]
            [copilot.sdk :as copilot]
            [copilot.sdk.helpers :as h]))

(def default-prompts
  ["What is the capital of France?" "What is the capital of Japan?" "What is the capital of Brazil?"])

(defn run [client-options options & prompts]
  (let [policy {:enabled? true :background-compaction-threshold 0.80 :buffer-exhaustion-threshold 0.95}
        config (-> options
                   (assoc :tools {:available-tools []}
                          :system-message {:mode :replace :content "Answer concisely in one sentence."})
                   (assoc-in [:state :infinite-sessions] policy))]
    (println "Compaction settings:" policy)
    (copilot/with-client [client client-options]
      (copilot/with-session [session client config]
        (let [answers (mapv (fn [prompt]
                              (println "You:" prompt)
                              (let [answer (h/query!! session prompt)]
                                (when (str/blank? answer) (throw (ex-info "The model returned no chat answer" {})))
                                (println "Assistant:" answer)
                                answer))
                            (or (seq prompts) default-prompts))
              history (copilot/await!! (copilot/history session))
              events (mapv :type (filter #(#{:copilot/session.compaction_start :copilot/session.compaction_complete}
                                           (:type %)) history))]
          (if (seq events)
            (println "Compaction events in history:" events)
            (println "No compaction events in history after these turns."))
          {:answers answers :compaction-events events})))))

(defn -main [state-dir & args]
  (try
    (let [state-dir (.getCanonicalPath (java.io.File. state-dir))
          model (not-empty (System/getenv "COPILOT_DEMO_MODEL"))
          options (cond-> {:working-directory state-dir :tools {:available-tools []}
                           :enable-config-discovery? false :github {:telemetry-enabled? false}}
                    model (assoc :model model))
          client-options {:mode :empty :base-directory state-dir :github {:use-logged-in-user? true}}]
      (apply run client-options options args))
    (finally (shutdown-agents))))
