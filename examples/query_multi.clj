(ns query-multi
  "Reuse one client for independent questions, each in its own session."
  (:require [clojure.string :as str]
            [copilot.sdk :as copilot]
            [copilot.sdk.helpers :as h]))

(def default-prompts
  ["What is 2+2?" "What is the capital of Japan?" "Who wrote Hamlet?"])

(defn run [client-options session-options & prompts]
  (copilot/with-client [client client-options]
    (mapv (fn [prompt]
            (copilot/with-session [session client session-options]
              (println "You:" prompt)
              (let [answer (h/query!! session prompt)]
                (when (str/blank? answer)
                  (throw (ex-info "The model returned no chat answer" {})))
                (println "Assistant:" answer)
                answer)))
          (or (seq prompts) default-prompts))))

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
