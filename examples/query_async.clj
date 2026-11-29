(ns query-async
  "Read streamed events and the turn result from core.async channels. The
  application thread waits with alts!!; no go block blocks."
  (:require [clojure.core.async :as a]
            [copilot.sdk :as copilot]
            [copilot.sdk.helpers :as h]))

(def client-options
  {:mode :empty :base-directory "target/copilot-demo" :github {:use-logged-in-user? true}})

(defn -main []
  (copilot/with-client [client client-options]
    (copilot/with-session [session client {:tools {:available-tools []} :events {:streaming? true}}]
      (h/with-subscription [events session]
        (let [prompt "Tell me a short joke."
              ;; start-turn! returns a channel for the final message without waiting.
              reply (copilot/start-turn! session prompt)]
          (println "You:" prompt)
          (try
            (loop []
              (let [[value port] (a/alts!! [events reply] :priority true)]
                (when-let [error (:error value)] (throw error))
                (cond
                  (= port reply) (do (println)
                                     (println "Final:" (get-in value [:ok :data :content])))
                  (nil? value) (throw (ex-info "The subscription closed before the turn finished" {}))
                  :else (do (when (= :copilot/assistant.message_delta (:type value))
                              (print (get-in value [:data :delta-content]))
                              (flush))
                            (recur)))))
            ;; Closing the result channel abandons the wait if the loop fails.
            (finally (a/close! reply))))))))
