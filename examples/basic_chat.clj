(ns basic-chat
  "Ask questions in one conversation so that follow-ups share its history."
  (:require [clojure.string :as str]
            [copilot.sdk :as copilot]
            [copilot.sdk.helpers :as h]))

(def default-prompts
  ["What makes a rainbow? Answer in two sentences."
   "Name one condition from your answer that I could look for outside."])

(defn run [client-options session-options & prompts]
  (copilot/with-client [client client-options]
    (copilot/with-session [session client session-options]
      (loop [[prompt & more] (or (seq prompts) default-prompts)]
        (println "You:" prompt)
        (let [answer (h/query!! session prompt)]
          (when (str/blank? answer)
            (throw (ex-info "The model returned no chat answer" {})))
          (println "Assistant:" answer)
          (if (seq more) (recur more) answer))))))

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
