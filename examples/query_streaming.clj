(ns query-streaming
  "Print the reply while it streams. An :on-event callback receives the text
  deltas; send-and-wait!! still returns the complete final message."
  (:require [copilot.sdk :as copilot]))

(def client-options
  {:mode :empty :base-directory "target/copilot-demo" :github {:use-logged-in-user? true}})

(defn- print-delta [{:keys [type data]}]
  (when (= type :copilot/assistant.message_delta)
    (print (:delta-content data))
    (flush)))

(defn -main []
  (copilot/with-client [client client-options]
    (copilot/with-session [session client {:tools {:available-tools []}
                                           :events {:streaming? true :on-event print-delta}}]
      (let [prompt "Explain immutability in two short sentences."]
        (println "You:" prompt)
        (let [event (copilot/send-and-wait!! session prompt)]
          (println)
          (println "Final:" (get-in event [:data :content])))))))
