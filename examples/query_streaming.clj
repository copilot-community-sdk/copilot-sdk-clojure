(ns query-streaming
  "Print the reply as it streams, then print the final text from query-once!!."
  (:require [copilot.sdk.helpers :as h]))

(defn- print-delta [{:keys [type data]}]
  (when (= type :copilot/assistant.message_delta)
    (print (:delta-content data))
    (flush)))

(def config
  {:client {:mode :empty :base-directory "target/copilot-demo"
            :github {:use-logged-in-user? true}}
   :session {:tools {:available-tools []} :events {:streaming? true :on-event print-delta}}})

(defn -main []
  (let [prompt "Explain immutability in two short sentences."]
    (println "You:" prompt)
    (let [answer (h/query-once!! config prompt)]
      (println)
      (println "Final:" answer))))
