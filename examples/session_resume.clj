(ns session-resume
  "Save a session ID and resume the conversation to recall a code word."
  (:require [clojure.string :as str]
            [copilot.sdk :as copilot]
            [copilot.sdk.helpers :as h]))

(def default-prompt "What was the code word? Reply with just the word.")

(defn- ask [session prompt]
  (println "You:" prompt)
  (let [answer (h/query!! session prompt)]
    (when (str/blank? answer)
      (throw (ex-info "The model returned no chat answer" {})))
    (println "Assistant:" answer)
    answer))

(defn run
  ([client-options session-options] (run client-options session-options default-prompt))
  ([client-options session-options prompt]
   (copilot/with-client [client client-options]
     (let [code-word "PINEAPPLE"
           id (copilot/with-session [session client (assoc session-options :name "Code word example")]
                (ask session (str "Remember the code word " code-word ". Repeat it back."))
                (copilot/session-id session))
           answer (copilot/with-resumed-session [session client id (assoc session-options :allow-transcript-recovery? false)]
                    (println "Resumed session:" id)
                    (when (:transcript-recovery (copilot/session-info session))
                      (throw (ex-info "Clean resume unexpectedly required transcript recovery" {})))
                    (ask session prompt))]
       (copilot/delete-session!! client id)
       (when-not (str/includes? (str/upper-case answer) code-word)
         (throw (ex-info "The resumed session did not recall the code word" {})))
       answer))))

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
