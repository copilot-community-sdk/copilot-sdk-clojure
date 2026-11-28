(ns session-events
  "Stream and count session events while waiting for the final turn result."
  (:require [clojure.core.async :as a]
            [clojure.string :as str]
            [copilot.sdk :as copilot]
            [copilot.sdk.helpers :as h]))

(def default-prompt "In three short sentences, explain how a compass works.")

(def ^:private turn-event-types
  [:copilot/user.message :copilot/assistant.turn_start :copilot/assistant.message_delta
   :copilot/assistant.message :copilot/assistant.turn_end :copilot/session.idle])

(defn run
  ([client-options session-options] (run client-options session-options default-prompt))
  ([client-options session-options prompt]
   (copilot/with-client [client client-options]
     (copilot/with-session [session client (assoc-in session-options [:events :streaming?] true)]
       (h/with-subscription [events session]
         (println "You:" prompt)
         (print "Live: ") (flush)
         (let [reply (copilot/start-turn! session {:prompt prompt :timeout-ms 60000})]
           (try
             (loop [parts [] counts {}]
               (let [[value port] (a/alts!! [events reply] :priority true)]
                 (when-let [error (:error value)] (throw error))
                 (when-not value (throw (ex-info "Channel closed before the turn finished" {})))
                 (if (= port reply)
                   (let [answer (get-in value [:ok :data :content])]
                     (when (str/blank? answer) (throw (ex-info "The model returned no final answer" {})))
                     (println)
                     (println "Final:" answer)
                     (println "Turn events observed:")
                     (doseq [event-type turn-event-types :when (contains? counts event-type)]
                       (println " " (name event-type) (get counts event-type)))
                     {:streamed (apply str parts) :final answer})
                   (let [delta (when (= (:type value) :copilot/assistant.message_delta)
                                 (get-in value [:data :delta-content]))]
                     (when delta (print delta) (flush))
                     (recur (cond-> parts delta (conj delta)) (update counts (:type value) (fnil inc 0)))))))
             (finally (a/close! reply)))))))))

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
