(ns query-async
  "Consume streamed events and the final turn result on core.async channels."
  (:require [clojure.core.async :as a]
            [clojure.string :as str]
            [copilot.sdk :as copilot]
            [copilot.sdk.helpers :as h]))

(def default-prompt "Tell me a short joke.")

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
             (loop [parts []]
               (let [[value port] (a/alts!! [events reply] :priority true)]
                 (when-let [error (:error value)] (throw error))
                 (when-not value (throw (ex-info "Channel closed before the turn finished" {})))
                 (if (= port reply)
                   (let [answer (get-in value [:ok :data :content])]
                     (when (str/blank? answer) (throw (ex-info "The model returned no final answer" {})))
                     (println)
                     (println "Final:" answer)
                     {:streamed (apply str parts) :final answer})
                   (let [delta (when (= (:type value) :copilot/assistant.message_delta)
                                 (get-in value [:data :delta-content]))]
                     (when delta (print delta) (flush))
                     (recur (cond-> parts delta (conj delta)))))))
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
