(ns ask-user-failure
  "Simulate a skipped ask_user question by failing the callback."
  (:require [clojure.string :as str]
            [copilot.sdk :as copilot]))

(def default-prompt
  "Use ask_user once to ask me to choose Blue or Green. Report my answer, or say no answer was available. Do not retry.")

(defn run
  ([client-options session-options] (run client-options session-options default-prompt))
  ([client-options session-options prompt]
   (let [handled (atom false)
         handle (fn [{:keys [question]} _]
                  (println "Question:" question)
                  (println "Input: skipped")
                  (reset! handled true)
                  ;; Legacy ask_user has no cancel result.
                  (throw (ex-info "Skipped the demo question" {})))]
     (copilot/with-client [client client-options]
       (copilot/with-session
         [session client (assoc session-options :tools {:available-tools ["builtin:ask_user"]}
                                :interaction {:ask-user-variant :legacy :on-user-input-request handle})]
         (println "You:" prompt)
         (let [reply (copilot/send-and-wait!! session {:prompt prompt :timeout-ms 60000})
               answer (get-in reply [:data :content])]
           (when-not @handled (throw (ex-info "No ask_user request was handled" {})))
           (when (str/blank? answer) (throw (ex-info "The model returned no answer" {})))
           (println "Assistant:" answer)
           answer))))))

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
