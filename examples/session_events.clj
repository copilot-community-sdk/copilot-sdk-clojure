(ns session-events
  "List the conversation events behind a turn. A subscription receives every
  session event, including runtime telemetry, so select events by :type. The
  turn's own result carries the final reply."
  (:require [clojure.core.async :as a]
            [copilot.sdk :as copilot]
            [copilot.sdk.helpers :as h]))

(def client-options
  {:mode :empty :base-directory "target/copilot-demo" :github {:use-logged-in-user? true}})

(def conversation-events
  #{:copilot/user.message :copilot/assistant.turn_start :copilot/assistant.message :copilot/assistant.turn_end})

(defn -main []
  (copilot/with-client [client client-options]
    (copilot/with-session [session client {:tools {:available-tools []} :events {:streaming? true}}]
      (h/with-subscription [events session]
        (let [reply (copilot/start-turn! session "In three short sentences, explain how a compass works.")]
          (try
            (loop [deltas 0]
              (let [[value port] (a/alts!! [events reply] :priority true)
                    type (:type value)]
                (when-let [error (:error value)] (throw error))
                (cond
                  (= port reply) (do (println "Text deltas:" deltas)
                                     (println "Final:" (get-in value [:ok :data :content])))
                  (nil? value) (throw (ex-info "The subscription closed before the turn finished" {}))
                  (= type :copilot/assistant.message_delta) (recur (inc deltas))
                  :else (do (when (conversation-events type) (println "Event:" (name type)))
                            (recur deltas)))))
            (finally (a/close! reply))))))))
