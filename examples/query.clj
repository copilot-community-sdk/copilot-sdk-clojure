(ns query
  "Ask one question using a helper that owns the client and session."
  (:require [clojure.string :as str]
            [copilot.sdk.helpers :as h]))

(def default-prompt "What is the capital of Japan? Answer in one sentence.")

(defn run
  ([client-options session-options] (run client-options session-options default-prompt))
  ([client-options session-options prompt]
   (println "You:" prompt)
   (let [answer (h/query-once!! {:client client-options :session session-options} prompt)]
     (when (str/blank? answer)
       (throw (ex-info "The model returned no chat answer" {})))
     (println "Assistant:" answer)
     answer)))

(defn -main [state-dir & args]
  (try
    (let [state-dir (.getCanonicalPath (java.io.File. state-dir))
          model (not-empty (System/getenv "COPILOT_DEMO_MODEL"))
          options (cond-> {:working-directory state-dir :tools {:available-tools []}
                           :enable-config-discovery? false :github {:telemetry-enabled? false}}
                    model (assoc :model model))
          client-options {:mode :empty :base-directory state-dir
                          :github {:use-logged-in-user? true}}]
      (apply run client-options options args))
    (finally (shutdown-agents))))
